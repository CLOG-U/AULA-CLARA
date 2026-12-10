from fastapi.testclient import TestClient

from aulaclara.api import create_app
from aulaclara.moodle import Moodle

PASSWORD = "integracion-pruebas-01"


def register(client, email):
    response = client.post("/v1/auth/register", json={"email": email, "password": PASSWORD})
    assert response.status_code == 201, response.text
    return {"Authorization": f"Bearer {response.json()['token']}"}


def test_accounts_and_moodle_preview_are_isolated(tmp_path, monkeypatch):
    moodle = Moodle("https://moodle.example.com", "America/Guayaquil")

    async def list_tasks(credentials):
        return {
            "assignments": [
                {
                    "assignment_id": number, "title": f"Tarea {number} de {credentials.username}",
                    "course": "Materia", "due_at": "2026-12-21T18:00:00",
                }
                for number in range(1, 6)
            ],
            "incomplete": True,
        }

    monkeypatch.setattr(moodle, "list_tasks", list_tasks)
    app = create_app(f"sqlite:///{tmp_path / 'accounts.db'}", moodle)
    with TestClient(app) as client:
        first = register(client, "alumna@example.com")
        second = register(client, "alumno@example.com")
        assert first != second

        for headers, username in ((first, "Ana"), (second, "Juan")):
            body = {"username": username, "password": "moodle-de-prueba"}
            response = client.post("/v1/moodle/tasks", headers=headers, json=body)
            assert response.status_code == 200, response.text
            preview = response.json()
            assert preview["limit"] == 3
            assert preview["incomplete"] and preview["has_more"]
            assert preview["tasks"][0]["due_at"] == "2026-12-21T18:00:00-05:00"
            assert [task["title"] for task in preview["tasks"]] == [
                f"Tarea {number} de {username}" for number in range(1, 4)
            ]

        assert client.post("/v1/auth/logout", headers=first).status_code == 204
        assert client.post("/v1/moodle/tasks", headers=first, json=body).status_code == 401
        assert client.post("/v1/moodle/tasks", headers=second, json=body).status_code == 200


def test_registration_normalizes_email_and_never_reflects_password(tmp_path):
    app = create_app(f"sqlite:///{tmp_path / 'accounts.db'}", Moodle("https://moodle.example.com", "UTC"))
    with TestClient(app) as client:
        register(client, "Alumna@example.com")
        credentials = {"email": "alumna@example.com", "password": PASSWORD}
        assert client.post("/v1/auth/register", json=credentials).status_code == 409
        assert client.post("/v1/auth/login", json=credentials).status_code == 200

        credentials["password"] = "incorrecta"
        assert client.post("/v1/auth/login", json=credentials).status_code == 401
        response = client.post("/v1/auth/register", json=credentials)
        assert response.status_code == 422
        assert "incorrecta" not in response.text
        assert response.headers["Cache-Control"] == "no-store"


def test_moodle_login_error_reports_only_a_friendly_message(tmp_path, monkeypatch):
    moodle = Moodle("https://moodle.example.com", "UTC")

    async def list_tasks(credentials):
        return {"error_code": "authentication_failed", "message": credentials.password.get_secret_value()}

    monkeypatch.setattr(moodle, "list_tasks", list_tasks)
    app = create_app(f"sqlite:///{tmp_path / 'accounts.db'}", moodle)
    with TestClient(app) as client:
        headers = register(client, "alumna@example.com")
        response = client.post("/v1/moodle/tasks", headers=headers, json={
            "username": "estudiante", "password": "moodle-de-prueba",
        })
        assert response.status_code == 422
        assert response.json() == {"detail": "Moodle no aceptó el usuario o la contraseña."}
