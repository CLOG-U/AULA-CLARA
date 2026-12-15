"""Offline Moodle and OpenAI doubles for Android and backend integration tests."""

import os
from datetime import datetime, timedelta, timezone
from io import BytesIO
from zipfile import ZipFile

from aulaclara.api import create_app
from aulaclara.moodle import Moodle, MoodleError
from aulaclara.moodle_mobile import Assignment, Course, Identity, MoodleMobile, Snapshot
from aulaclara.tutor import Tutor, TutorOutput, WorkFile
from aulaclara.tutor_office import Formula, Sheet, Slide

SITE = "https://moodle.example.com"


def fixture_archive() -> bytes:
    data = BytesIO()
    with ZipFile(data, "w") as package:
        package.writestr("F5 y F6/consigna.txt", "Explica el ciclo del agua y completa el formato de observaciones.")
    return data.getvalue()


class FixtureMoodleMobile(MoodleMobile):
    def __init__(self, url):
        super().__init__(url)
        self.drafts = {}
        self.submissions = {}
        self.uploads = 0
        self.interrupt_save = False
        self.publish_on_refresh = False
        self.snapshot_counts = {}

    async def identity(self, token):
        return Identity(id=ord(token[0]), name="Estudiante Moodle", username="estudiante",
                        email=f"{token[0]}-estudiante@example.com")

    async def snapshot(self, token, user_id):
        now = datetime.now(timezone.utc)
        self.snapshot_counts[user_id] = self.snapshot_counts.get(user_id, 0) + 1
        new_task = [Assignment(id=7, course_id=7, title="Nueva tarea de Moodle", status="pending")]
        if not self.publish_on_refresh or self.snapshot_counts[user_id] < 2:
            new_task = []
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
            ] + new_task,
        )

    async def assignment(self, token, course_id, assignment_id):
        expected_course = 9 if assignment_id == 5 else 7
        if assignment_id not in range(1, 8 if self.publish_on_refresh else 7) or course_id != expected_course:
            raise MoodleError(404, "La tarea no está disponible en tu cuenta de Moodle.")
        task = {"name": f"Actividad de prueba {assignment_id}", "cmid": 40 + assignment_id,
                "intro": "Explica el ciclo del agua.", "requiresubmissionstatement": 1,
                "submissionstatement": "<p>Confirmo que revisé esta entrega.</p>",
                "configs": [{"plugin": "file", "subtype": "assignsubmission", "name": "enabled", "value": "1"}]}
        if assignment_id == 1:
            task.update(intro="", introattachments=[{
                "filename": "Formatos F5, F6.zip", "filesize": len(fixture_archive()),
                "fileurl": f"{SITE}/pluginfile.php/41/mod_assign/introattachment/0/Formatos%20F5%2C%20F6.zip",
            }])
        return task

    async def download(self, token, attachment):
        return fixture_archive()

    async def upload_draft(self, token, filename, content):
        assert content.startswith(b"%PDF-" if filename.endswith(".pdf") else b"PK")
        self.uploads += 1
        self.drafts[(token, self.uploads)] = {"filename": filename, "filesize": len(content)}
        return self.uploads

    async def request(self, token, function, **fields):
        key = (token, fields.get("assignid", fields.get("assignmentid")))
        if function == "mod_assign_get_submission_status":
            return {"lastattempt": {"canedit": True, "cansubmit": True, "locked": False,
                                    "submissionsenabled": True, "submission": self.submissions.get(key)}}
        if function == "mod_assign_save_submission":
            file = self.drafts[(token, fields["plugindata[files_filemanager]"])]
            self.submissions[key] = {"status": "draft", "plugins": [{"type": "file", "fileareas": [{"files": [file]}]}]}
            if self.interrupt_save:
                self.interrupt_save = False
                raise MoodleError(502, "Se perdió la respuesta del guardado.")
            return []
        if function == "mod_assign_submit_for_grading":
            assert fields["acceptsubmissionstatement"] == 1
            self.submissions[key]["status"] = "submitted"
            return []
        raise AssertionError(function)


class FixtureTutor(Tutor):
    def __init__(self):
        super().__init__("fixture", "fixture")
        self.requests = []
        self.profiles = []
        self.histories = []

    async def answer(self, task, mode, request, previous, *, references=None, student_name=None,
                     academic_profile=None, output_format="pdf", history=None):
        self.profiles.append(academic_profile)
        self.requests.append((task, mode, request, references))
        self.histories.append(history)
        if "ajeno" in request:
            return None
        if mode == "generar":
            if "PSD" in request:
                return TutorOutput("Puedo generar el guion como Word o texto editable.", kind="message")
            if output_format == "solicitado" and "PowerPoint" in request:
                return TutorOutput("Presentación del ciclo del agua", kind="pptx", slides=(
                    Slide("El ciclo del agua", ("Evaporación", "Condensación"), "Usa el dibujo de la consigna."),
                    Slide("Precipitación", ("Retorno del agua a la superficie",)),
                ))
            if output_format == "solicitado" and "Excel" in request:
                return TutorOutput("Registro de observaciones", kind="xlsx", sheets=(
                    Sheet("Observaciones", ("Día", "Medición"), ((1, 4.5), (2, 7), ("Total", Formula("=SUM(B2:B3)")))),
                ))
            if output_format == "docx":
                return TutorOutput("Ciclo del agua", kind="docx")
            if output_format == "solicitado" and "proyecto web" in request:
                return TutorOutput("Material interactivo sobre el ciclo del agua.", kind="files", files=(
                    WorkFile("index.html", "<h1>Ciclo del agua</h1>"),
                    WorkFile("estilos/base.css", "h1 { color: teal; }"),
                ))
            return TutorOutput(f"# Portada de prueba\n{student_name}\nCiclo del agua", cover_only=True)
        return TutorOutput("Borrador de prueba sobre el ciclo del agua.")


def fixture_app(database_url: str, tutor: FixtureTutor | None = None, mobile: FixtureMoodleMobile | None = None):
    return create_app(database_url, Moodle(SITE, "America/Guayaquil"),
                      mobile_api=mobile or FixtureMoodleMobile(SITE), tutor_api=tutor or FixtureTutor())


def app():
    mobile = FixtureMoodleMobile(SITE)
    mobile.publish_on_refresh = True
    application = fixture_app(os.environ["DATABASE_URL"], mobile=mobile)

    @application.get("/latest-android.json")
    def latest_android():
        return {"versionCode": 2_000_000_000, "versionName": "10.0.0"}

    return application
