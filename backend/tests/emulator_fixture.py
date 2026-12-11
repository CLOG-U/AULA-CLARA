"""Local API fixture for the Android instrumentation test."""

import os

from aulaclara.api import create_app
from aulaclara.moodle import Moodle


class FixtureMoodle(Moodle):
    async def list_tasks(self, credentials):
        if credentials.username != "estudiante" or credentials.password.get_secret_value() != "moodle-prueba":
            return {"error_code": "authentication_failed"}
        return {
            "assignments": [
                {"assignment_id": number, "title": f"Actividad de prueba {number}", "course": "Moodle de prueba"}
                for number in range(1, 5)
            ]
        }


app = create_app(os.environ["DATABASE_URL"], FixtureMoodle("https://moodle.example.com", "America/Guayaquil"))
