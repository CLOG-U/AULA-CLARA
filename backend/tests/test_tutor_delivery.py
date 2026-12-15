from io import BytesIO
from urllib.parse import quote
from zipfile import ZipFile

from docx import Document

from fastapi.testclient import TestClient
from openpyxl import load_workbook
from pptx import Presentation
from pypdf import PdfReader

from emulator_fixture import FixtureMoodleMobile, FixtureTutor, SITE, fixture_app
from test_institutional import finish_login, launch_login

ASSIGNMENT = "/v2/moodle/courses/7/assignments/1"


def test_multiple_references_stay_private_and_do_not_consume_a_tutor_slot(tmp_path):
    database = f"sqlite:///{tmp_path / 'accounts.db'}"
    tutor = FixtureTutor()
    with TestClient(fixture_app(database, tutor)) as client:
        _, headers = finish_login(client, launch_login(client))
        saved = []
        for number in range(1, 4):
            response = client.post(ASSIGNMENT + "/references", content=f"Ejemplo de la tarea {number}.".encode(),
                                   headers={**headers, "X-Reference-Name": quote(f"Plantilla {number}.txt")})
            assert response.status_code == 201, response.text
            saved.append(response.json())
        retry = client.post(ASSIGNMENT + "/references", content=b"Ejemplo de la tarea 1.",
                            headers={**headers, "X-Reference-Name": "Plantilla%201.txt"})
        assert retry.json() == saved[0]
        details = client.get("/v2/tutor/1?course_id=7", headers=headers).json()
        assert details["references"] == saved
        assert details["remaining"] == 3 and not tutor.requests
        assert client.get("/v2/tutor/2?course_id=7", headers=headers).json()["references"] == []
        _, another = finish_login(client, launch_login(client, "B"))
        client.delete(ASSIGNMENT + "/references/" + saved[0]["id"], headers=another)
        assert client.get("/v2/tutor/1?course_id=7", headers=another).json()["references"] == []
        assert client.get("/v2/tutor/1?course_id=7", headers=headers).json()["references"] == saved
        client.delete(ASSIGNMENT + "/references/" + saved[1]["id"], headers=headers)

    with TestClient(fixture_app(database, tutor)) as client:
        _, headers = finish_login(client, launch_login(client))
        assert client.get("/v2/tutor/1?course_id=7", headers=headers).json()["references"] == [saved[0], saved[2]]
        generated = client.post("/v2/tutor/1", json={"course_id": 7, "mode": "generar", "prompt": "Haz una portada PDF con mi nombre"},
                                headers=headers)
        assert generated.status_code == 200, generated.text
        assert generated.json()["remaining"] == 2
        assert [entry["archivo"] for entry in tutor.requests[0][3]] == ["Plantilla 1.txt", "Plantilla 3.txt"]
        assert "Estudiante Moodle" in generated.json()["document"]["body"]


def test_saved_pdf_survives_an_interrupted_submission_and_is_verified_without_a_duplicate(tmp_path):
    database = f"sqlite:///{tmp_path / 'accounts.db'}"
    mobile = FixtureMoodleMobile(SITE)
    mobile.interrupt_save = True
    with TestClient(fixture_app(database, mobile=mobile)) as client:
        _, headers = finish_login(client, launch_login(client))
        generated = client.post("/v2/tutor/1", json={"course_id": 7, "mode": "generar", "prompt": "Portada"}, headers=headers)
        assert generated.status_code == 200, generated.text
        document = generated.json()["document"]
        path = ASSIGNMENT + "/documents/" + document["id"]
        pdf = client.get(path + "/pdf", headers=headers)
        assert pdf.headers["content-type"] == "application/pdf"
        assert "Estudiante Moodle" in PdfReader(BytesIO(pdf.content)).pages[0].extract_text()
        original = pdf.content
        statement = client.get(path + "/requirements", headers=headers).json()["declaration"]
        refused = client.post(path + "/submit", json={}, headers=headers)
        assert refused.json()["status"] == "ready" and mobile.uploads == 0
        payload = {"statement_digest": statement["digest"]}
        interrupted = client.post(path + "/submit", json=payload, headers=headers)
        assert interrupted.json()["status"] == "pending" and mobile.uploads == 1

    with TestClient(fixture_app(database, mobile=mobile)) as client:
        _, headers = finish_login(client, launch_login(client))
        assert client.get(path + "/pdf", headers=headers).content == original
        assert client.get("/v2/tutor/1?course_id=7", headers=headers).json()["document"]["status"] == "pending"
        _, another = finish_login(client, launch_login(client, "B"))
        assert client.get(path + "/pdf", headers=another).status_code == 404
        assert client.post(path + "/submit", json=payload, headers=another).status_code == 404
        confirmed = client.post(path + "/submit", json=payload, headers=headers)
        assert confirmed.json()["status"] == "submitted" and confirmed.json()["confirmed_at"]
        assert client.post(path + "/submit", json=payload, headers=headers).json()["status"] == "submitted"
        assert mobile.uploads == 1


def test_existing_moodle_work_stays_intact_when_a_pdf_is_confirmed(tmp_path):
    mobile = FixtureMoodleMobile(SITE)
    existing = {"status": "draft", "plugins": [{"editorfields": [{"text": "<p>Mi entrega previa</p>"}]}]}
    mobile.submissions[("A" * 32, 1)] = existing
    with TestClient(fixture_app(f"sqlite:///{tmp_path / 'accounts.db'}", mobile=mobile)) as client:
        _, headers = finish_login(client, launch_login(client))
        generated = client.post("/v2/tutor/1", json={"course_id": 7, "mode": "generar"}, headers=headers).json()
        path = ASSIGNMENT + "/documents/" + generated["document"]["id"]
        statement = client.get(path + "/requirements", headers=headers).json()["declaration"]
        result = client.post(path + "/submit", json={"statement_digest": statement["digest"]}, headers=headers).json()
        assert result["status"] == "ready" and "ya tiene contenido" in result["notice"]
        assert mobile.uploads == 0 and mobile.submissions[("A" * 32, 1)] == existing


def test_student_can_choose_different_outputs_on_the_same_task(tmp_path):
    tutor = FixtureTutor()
    profile = {"studies": "Licenciatura en educación", "typical_work": "Informes de aula"}
    with TestClient(fixture_app(f"sqlite:///{tmp_path / 'accounts.db'}", tutor)) as client:
        _, headers = finish_login(client, launch_login(client))
        request = {"course_id": 7, "mode": "generar", "academic_profile": profile}
        editable = client.post("/v2/tutor/1", json={**request, "output_format": "docx"}, headers=headers)
        assert editable.status_code == 200, editable.text
        word = editable.json()["document"]
        assert word["filename"].endswith(".docx")
        response = client.get(f"{ASSIGNMENT}/documents/{word['id']}/file", headers=headers)
        assert "Ciclo del agua" in [p.text for p in Document(BytesIO(response.content)).paragraphs]

        generated = client.post("/v2/tutor/1", json={
            **request, "output_format": "solicitado", "prompt": "Haz un proyecto web sobre el ciclo del agua.",
        }, headers=headers)
        assert generated.status_code == 200, generated.text
        assert generated.json()["remaining"] == 2
        assert tutor.profiles == [profile, profile]
        unsupported = client.post("/v2/tutor/1", json={
            **request, "output_format": "solicitado", "prompt": "Genera un PSD.",
        }, headers=headers)
        assert unsupported.status_code == 200, unsupported.text
        assert unsupported.json()["document"] is None
        assert "Word" in unsupported.json()["answer"]
        archive = generated.json()["document"]
        path = f"{ASSIGNMENT}/documents/{archive['id']}"
        contents = client.get(path + "/file", headers=headers)
        assert contents.headers["content-type"] == "application/zip"
        with ZipFile(BytesIO(contents.content)) as files:
            assert files.namelist() == ["index.html", "estilos/base.css"]
            assert files.read("index.html") == b"<h1>Ciclo del agua</h1>"
        assert client.get("/v2/tutor/1?course_id=7&flexible=true", headers=headers).json()["document"]["id"] == archive["id"]
        assert client.get("/v2/tutor/1?course_id=7", headers=headers).json()["document"] is None
        assert client.get(path + "/pdf", headers=headers).status_code == 415
        _, another = finish_login(client, launch_login(client, "B"))
        assert client.get(path + "/file", headers=another).status_code == 404

        declaration = client.get(path + "/requirements", headers=headers).json()["declaration"]
        result = client.post(path + "/submit", json={"statement_digest": declaration["digest"]}, headers=headers)
        assert result.json()["status"] == "submitted"


def test_powerpoint_and_excel_requests_deliver_native_files_without_using_another_slot(tmp_path):
    with TestClient(fixture_app(f"sqlite:///{tmp_path / 'accounts.db'}")) as client:
        _, headers = finish_login(client, launch_login(client))
        body = {"course_id": 7, "mode": "generar", "output_format": "solicitado"}
        generated = client.post("/v2/tutor/1", json={**body, "prompt": "Quiero un PowerPoint de dos diapositivas."}, headers=headers)
        assert generated.status_code == 200, generated.text
        deck = generated.json()["document"]
        assert deck["filename"].endswith(".pptx") and "Diapositiva 2" in deck["body"]
        response = client.get(f"{ASSIGNMENT}/documents/{deck['id']}/file", headers=headers)
        assert response.headers["content-type"] == "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        slides = Presentation(BytesIO(response.content)).slides
        assert len(slides) == 2
        assert "Evaporación" in slides[0].shapes[1].text
        assert slides[0].notes_slide.notes_text_frame.text == "Usa el dibujo de la consigna."

        generated = client.post("/v2/tutor/1", json={**body, "prompt": "Quiero un Excel de observaciones con el total."}, headers=headers)
        assert generated.status_code == 200, generated.text
        assert generated.json()["remaining"] == 2
        sheet = generated.json()["document"]
        assert sheet["filename"].endswith(".xlsx") and "Observaciones" in sheet["body"]
        route = f"{ASSIGNMENT}/documents/{sheet['id']}"
        response = client.get(route + "/file", headers=headers)
        assert response.headers["content-type"] == "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        with BytesIO(response.content) as file:
            workbook = load_workbook(file)
            assert workbook["Observaciones"]["B2"].value == 4.5
            assert workbook["Observaciones"]["B4"].value == "=SUM(B2:B3)"
        declaration = client.get(route + "/requirements", headers=headers).json()["declaration"]
        submitted = client.post(route + "/submit", json={"statement_digest": declaration["digest"]}, headers=headers)
        assert submitted.json()["status"] == "submitted"
