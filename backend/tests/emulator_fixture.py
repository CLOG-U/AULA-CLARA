"""Offline Moodle and OpenAI doubles for Android and backend integration tests."""

import os
from datetime import datetime, timedelta, timezone

from aulaclara.api import create_app
from aulaclara.moodle import Moodle, MoodleError
from aulaclara.moodle_mobile import Assignment, Course, Identity, Instructions, MoodleMobile, Snapshot
from aulaclara.tutor import Tutor

SITE = "https://moodle.example.com"


class FixtureMoodleMobile(MoodleMobile):
    async def identity(self, token):
        return Identity(id=ord(token[0]), name="Estudiante Moodle", username="estudiante",
                        email=f"{token[0]}-estudiante@example.com")

    async def snapshot(self, token, user_id):
        now = datetime.now(timezone.utc)
        return Snapshot(
            courses=[Course(id=7, name="Materia de prueba"), Course(id=8, name="Materia sin tareas")],
            tasks=[Assignment(id=number, course_id=7, title=f"Actividad de prueba {number}",
                              status="pending", due_at=now + timedelta(days=number))
                   for number in range(1, 5)],
        )

    async def instructions(self, token, course_id, assignment_id):
        if assignment_id not in range(1, 5) or course_id not in (7, 8, 9, 10):
            raise MoodleError(404, "La tarea no está disponible en tu cuenta de Moodle.")
        return Instructions(title=f"Actividad de prueba {assignment_id}", statement="Explica el ciclo del agua.")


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
