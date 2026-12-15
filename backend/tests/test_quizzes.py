from fastapi.testclient import TestClient

from emulator_fixture import FixtureMoodleMobile, SITE, fixture_app
from test_institutional import finish_login, launch_login


QUIZ = "/v2/moodle/courses/7/quizzes/1"


def page_body(page, **values):
    return {"page": page["page"], "revision": page["revision"], **values}


def test_quiz_suggestions_edits_submission_and_published_grade(tmp_path):
    mobile = FixtureMoodleMobile(SITE)
    with TestClient(fixture_app(f"sqlite:///{tmp_path / 'accounts.db'}", mobile=mobile)) as client:
        _, headers = finish_login(client, launch_login(client))
        snapshot = client.get("/v2/moodle/snapshot", headers=headers).json()
        assert next(q for q in snapshot["quizzes"] if q["course_id"] == 7)["title"] == "Cuestionario del agua"
        assert not mobile.quiz_attempts
        start = client.post(QUIZ + "/start", headers=headers).json()
        attempt, page = start["attempt_id"], start["page"]
        route = f"{QUIZ}/attempts/{attempt}"
        assert [o["text"] for o in page["questions"][0]["options"]] == ["Precipitación", "Evaporación"]
        suggested = client.post(route + "/suggestions", json=page_body(page), headers=headers).json()
        assert suggested["suggestions"][0]["values"] == ["1"]
        token = headers["X-Moodle-Token"]
        assert not mobile.quiz_attempts[token]["answers"]
        assert client.get("/v2/tutor/1", headers=headers).json()["remaining"] == 2
        assert not client.get("/v2/tutor/1", headers=headers).json()["used"]  # Quiz 1 and assignment 1 are separate.
        invalid = client.post(route + "/responses", json=page_body(page, action="next", answers={"1": ["hidden"]}), headers=headers)
        assert invalid.status_code == 422
        next_page = client.post(route + "/responses", json=page_body(page, action="next", answers={"1": ["0"]}), headers=headers)
        assert next_page.status_code == 200, next_page.text
        assert mobile.quiz_attempts[token]["answers"]["q20:1_answer"] == "0"
        page_two = next_page.json()["page"]
        assert page_two["page"] == 1 and page_two["questions"][0]["kind"] == "text"
        assert client.post(QUIZ + "/start", headers=headers).json()["page"]["page"] == 1
        _, another = finish_login(client, launch_login(client, "B"))
        denied = client.post(route + "/responses", json=page_body(page_two, action="finish", answers={"2": ["Condensación"]}), headers=another)
        assert denied.status_code == 404
        mobile.quiz_grade_visible = False
        sent = client.post(route + "/responses", json=page_body(page_two, action="finish", answers={"2": ["Condensación"]}), headers=headers)
        assert sent.status_code == 200, sent.text
        assert sent.json()["overview"]["state"] == "finished" and sent.json()["overview"]["grade"] is None
        mobile.quiz_grade_visible = True
        assert client.get(QUIZ, headers=headers).json()["grade"] == {"value": 10, "maximum": 10}


def test_quiz_with_browser_requirements_does_not_start_an_attempt(tmp_path):
    mobile = FixtureMoodleMobile(SITE)
    mobile.quiz_browser_only = True
    with TestClient(fixture_app(f"sqlite:///{tmp_path / 'accounts.db'}", mobile=mobile)) as client:
        _, headers = finish_login(client, launch_login(client))
        overview = client.get(QUIZ, headers=headers).json()
        assert not overview["can_start"] and overview["moodle_url"].endswith("/mod/quiz/view.php?id=75")
        assert client.post(QUIZ + "/start", headers=headers).status_code == 409
        assert not mobile.quiz_attempts
