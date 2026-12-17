import asyncio
from base64 import b64encode
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from hashlib import md5
from threading import Event

from fastapi.testclient import TestClient

from emulator_fixture import FixtureTutor, SITE, fixture_app, fixture_archive
from aulaclara.moodle_mobile import MoodleMobile
from aulaclara.tutor import TutorUnavailable


def launch_login(client, char="A"):
    start = client.post("/v2/auth/moodle/start").json()
    passport = start["passport"]
    ws_token = char * 32
    digest = md5((SITE + passport).encode(), usedforsecurity=False).hexdigest()
    assert start["callback_digest"] == digest
    return {"passport": passport, "result": b64encode(f"{digest}:::{ws_token}".encode()).decode()}


def finish_login(client, payload):
    response = client.post("/v2/auth/moodle/finish", json=payload)
    assert response.status_code == 200, response.text
    data = response.json()
    return data["account_id"], {"Authorization": f"Bearer {data['token']}", "X-Moodle-Token": data["moodle_token"]}


def test_institutional_callback_is_single_use_and_binds_moodle_credentials(tmp_path):
    with TestClient(fixture_app(f"sqlite:///{tmp_path / 'accounts.db'}")) as client:
        callback = launch_login(client)
        first, headers = finish_login(client, callback)
        assert client.post("/v2/auth/moodle/finish", json=callback).status_code == 401
        assert finish_login(client, launch_login(client))[0] == first
        assert finish_login(client, launch_login(client, "B"))[0] != first
        response = client.get("/v2/moodle/snapshot", headers=headers)
        assert response.status_code == 200, response.text
        assert len(response.json()["tasks"]) == 6
        assert len(response.json()["courses"]) == 3
        assert client.get("/v2/moodle/snapshot", headers={**headers, "X-Moodle-Token": "B" * 32}).status_code == 401


def test_tutor_quota_is_per_account_across_courses_and_restarts(tmp_path):
    database = f"sqlite:///{tmp_path / 'accounts.db'}"
    tutor = FixtureTutor()
    with TestClient(fixture_app(database, tutor)) as client:
        owner, headers = finish_login(client, launch_login(client))
        # A forbidden assignment ID must be rejected before spending model tokens.
        missing = client.post("/v2/tutor/99", json={"course_id": 7, "mode": "borrador"}, headers=headers)
        assert missing.status_code == 404
        assert not tutor.requests
        for index, (identifier, course) in enumerate(((1, 7), (5, 9), (6, 7)), start=1):
            result = client.post(f"/v2/tutor/{identifier}", json={"course_id": course, "mode": "borrador"}, headers=headers)
            assert result.status_code == 200, result.text
            assert result.json()["remaining"] == 3 - index
        assert len(tutor.requests) == 3
        assert "completa el formato de observaciones" in tutor.requests[0][0].statement

    with TestClient(fixture_app(database, tutor)) as client:
        account, headers = finish_login(client, launch_login(client))
        assert account == owner
        fourth = client.post("/v2/tutor/4", json={"course_id": 7, "mode": "borrador"}, headers=headers)
        assert fourth.status_code == 409
        assert len(tutor.requests) == 3
        off_topic = client.post("/v2/tutor/1", json={
            "course_id": 7, "mode": "orientar", "prompt": "pedido ajeno",
        }, headers=headers)
        assert off_topic.status_code == 200
        assert not off_topic.json()["accepted"]
        for _ in range(5):
            continued = client.post("/v2/tutor/1", json={"course_id": 7, "mode": "orientar"}, headers=headers)
            assert continued.status_code == 200, continued.text
            assert continued.json()["remaining"] == 0
        assert "ciclo del agua" in off_topic.json()["last_answer"]
        _, other_headers = finish_login(client, launch_login(client, "B"))
        assert client.get("/v2/tutor/4", headers=other_headers).json()["remaining"] == 3


def test_chat_validates_before_activation_and_keeps_history_private_to_the_task(tmp_path):
    tutor = FixtureTutor()
    database = f"sqlite:///{tmp_path / 'accounts.db'}"
    with TestClient(fixture_app(database, tutor)) as client:
        _, headers = finish_login(client, launch_login(client))
        body = {"course_id": 7, "mode": "orientar"}
        denied = client.post("/v2/tutor/1", json={**body, "prompt": "pedido ajeno"}, headers=headers).json()
        assert denied["remaining"] == 3 and not denied["used"] and not denied["accepted"]
        assert denied["turns"][0]["prompt"] == "pedido ajeno"
        clarified = client.post("/v2/tutor/1", json={**body, "mode": "generar", "prompt": "Genera un PSD."}, headers=headers).json()
        assert clarified["remaining"] == 3 and clarified["document"] is None
        accepted = client.post("/v2/tutor/1", json={**body, "prompt": "Explica la evaporación."}, headers=headers).json()
        assert accepted["used"] and accepted["remaining"] == 2
        response = client.post("/v2/tutor/1", json={**body, "prompt": "Ahora explícame la condensación."}, headers=headers)
        assert response.status_code == 200 and response.json()["remaining"] == 2
        assert [item["peticion"] for item in tutor.histories[-1]] == ["Explica la evaporación."]
        assert client.get("/v2/tutor/2/history?course_id=7", headers=headers).json()["turns"] == []
        assert client.get("/v2/tutor/1/history?course_id=9", headers=headers).json()["turns"] == []
        _, another = finish_login(client, launch_login(client, "B"))
        assert client.get("/v2/tutor/1/history?course_id=7", headers=another).json()["turns"] == []

    with TestClient(fixture_app(database)) as client:
        _, headers = finish_login(client, launch_login(client))
        data = client.get("/v2/tutor/1?course_id=7&flexible=true", headers=headers).json()
        assert [turn["prompt"] for turn in data["history"]["turns"]] == [
            "pedido ajeno", "Genera un PSD.", "Explica la evaporación.", "Ahora explícame la condensación.",
        ]
        assert data["used"] and data["remaining"] == 2


def test_chat_does_not_spend_quota_during_verification_or_after_an_ai_failure(tmp_path):
    entered, release = Event(), Event()

    class PausedTutor(FixtureTutor):
        async def answer(self, *args, **kwargs):
            if not entered.is_set():
                entered.set()
                await asyncio.to_thread(release.wait, 10)
                raise TutorUnavailable("timeout")
            return await super().answer(*args, **kwargs)

    with TestClient(fixture_app(f"sqlite:///{tmp_path / 'accounts.db'}", PausedTutor())) as client:
        _, headers = finish_login(client, launch_login(client))
        body = {"course_id": 7, "mode": "orientar"}
        with ThreadPoolExecutor(max_workers=1) as executor:
            pending = executor.submit(client.post, "/v2/tutor/1", json=body, headers=headers)
            try:
                assert entered.wait(5)
                assert client.get("/v2/tutor/1", headers=headers).json()["remaining"] == 3
                assert client.post("/v2/tutor/2", json=body, headers=headers).status_code == 409
            finally:
                release.set()
            assert pending.result().status_code == 502
        assert client.get("/v2/tutor/1", headers=headers).json()["remaining"] == 3
        assert client.post("/v2/tutor/1", json=body, headers=headers).json()["remaining"] == 2


def test_zip_is_available_only_through_the_authorized_assignment_without_spending_a_slot(tmp_path):
    with TestClient(fixture_app(f"sqlite:///{tmp_path / 'accounts.db'}")) as client:
        _, headers = finish_login(client, launch_login(client))
        response = client.get("/v2/tutor/1?course_id=7", headers=headers)
        assert response.status_code == 200, response.text
        data = response.json()
        assert data["remaining"] == 3
        attachment = data["attachments"][0]
        assert set(attachment) == {"id", "name", "size"}
        assert attachment["name"] == "Formatos F5, F6.zip"
        path = f"/v2/moodle/courses/7/assignments/1/attachments/{attachment['id']}"
        downloaded = client.get(path, headers=headers)
        assert downloaded.content == fixture_archive()
        assert downloaded.headers["cache-control"] == "no-store"
        assert client.get(path, headers={**headers, "X-Moodle-Token": "B" * 32}).status_code == 401
        assert client.get(path.replace("assignments/1/", "assignments/2/"), headers=headers).status_code == 404
        visible = client.get(path + "/contents", headers=headers)
        assert visible.status_code == 200
        entry = visible.json()["entries"][0]
        assert "ciclo del agua" in entry["excerpt"]
        extracted = client.get(path + "/contents/" + entry["id"], headers=headers)
        assert extracted.status_code == 200
        assert extracted.text == entry["excerpt"]
        assert "consigna.txt" in extracted.headers["content-disposition"]
        assert client.get("/v2/tutor/1", headers=headers).json()["remaining"] == 3


def test_moodle_sync_keeps_empty_courses_and_applies_student_extension(monkeypatch):
    extension = 1_900_000_000

    async def request(_mobile, token, function, **fields):
        assert token == "A" * 32
        if function == "core_enrol_get_users_courses":
            assert fields["userid"] == 7
            return [{"id": 1, "fullname": "Programación"}, {"id": 2, "fullname": "Matemáticas"}]
        if function == "mod_assign_get_assignments":
            return {"courses": [{"id": 1, "assignments": [
                {"id": 3, "name": "Proyecto", "duedate": extension - 86400},
                {"id": 4, "name": "Lectura", "duedate": 0},
            ]}]}
        assert function == "mod_assign_get_submission_status"
        if fields["assignid"] == 3:
            return {"lastattempt": {"extensionduedate": extension, "submission": {"status": "draft"}}}
        return {"lastattempt": {"submission": {"status": "submitted"}}}

    monkeypatch.setattr(MoodleMobile, "request", request)
    snapshot = asyncio.run(MoodleMobile(SITE).snapshot("A" * 32, 7))
    assert [course.name for course in snapshot.courses] == ["Programación", "Matemáticas"]
    assert [(task.status, task.due_at) for task in snapshot.tasks] == [
        ("draft", datetime.fromtimestamp(extension, timezone.utc)), ("submitted", None),
    ]
    assert not snapshot.incomplete
