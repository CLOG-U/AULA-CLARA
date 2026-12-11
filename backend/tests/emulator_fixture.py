"""Offline Moodle and OpenAI doubles for Android and backend integration tests."""

import os
from datetime import datetime, timedelta, timezone
from io import BytesIO
from zipfile import ZipFile

from aulaclara.api import create_app
from aulaclara.moodle import Moodle, MoodleError
from aulaclara.moodle_mobile import Assignment, Course, Identity, MoodleMobile, Snapshot
from aulaclara.tutor import Tutor

SITE = "https://moodle.example.com"


def fixture_archive() -> bytes:
    data = BytesIO()
    with ZipFile(data, "w") as package:
        package.writestr("F5 y F6/consigna.txt", "Explica el ciclo del agua y completa el formato de observaciones.")
    return data.getvalue()


class FixtureMoodleMobile(MoodleMobile):
    async def identity(self, token):
        return Identity(id=ord(token[0]), name="Estudiante Moodle", username="estudiante",
                        email=f"{token[0]}-estudiante@example.com")

    async def snapshot(self, token, user_id):
        now = datetime.now(timezone.utc)
        return Snapshot(
            courses=[Course(id=7, name="Materia de prueba"), Course(id=8, name="Materia sin tareas"),
                     Course(id=9, name="Otra materia")],
            tasks=[Assignment(id=number, course_id=7, title=f"Actividad de prueba {number}",
                              status="pending", due_at=now + timedelta(days=number))
                   for number in range(1, 5)] + [
                Assignment(id=5, course_id=9, title="Vencida de otra materia", status="pending",
                           due_at=now - timedelta(days=2)),
                Assignment(id=6, course_id=7, title="Vencida de materia de prueba", status="pending",
                           due_at=now - timedelta(days=1)),
            ],
        )

    async def assignment(self, token, course_id, assignment_id):
        expected_course = 9 if assignment_id == 5 else 7
        if assignment_id not in range(1, 7) or course_id != expected_course:
            raise MoodleError(404, "La tarea no está disponible en tu cuenta de Moodle.")
        task = {"name": f"Actividad de prueba {assignment_id}", "cmid": 40 + assignment_id,
                "intro": "Explica el ciclo del agua."}
        if assignment_id == 1:
            task.update(intro="", introattachments=[{
                "filename": "Formatos F5, F6.zip", "filesize": len(fixture_archive()),
                "fileurl": f"{SITE}/pluginfile.php/41/mod_assign/introattachment/0/Formatos%20F5%2C%20F6.zip",
            }])
        return task

    async def download(self, token, attachment):
        return fixture_archive()


class FixtureTutor(Tutor):
    def __init__(self):
        super().__init__("fixture", "fixture")
        self.requests = []

    async def answer(self, task, mode, request, previous):
        self.requests.append((task, mode, request))
        return None if "ajeno" in request else "Borrador de prueba sobre el ciclo del agua."


def fixture_app(database_url: str, tutor: FixtureTutor | None = None):
    return create_app(database_url, Moodle(SITE, "America/Guayaquil"),
                      mobile_api=FixtureMoodleMobile(SITE), tutor_api=tutor or FixtureTutor())


def app():
    return fixture_app(os.environ["DATABASE_URL"])
