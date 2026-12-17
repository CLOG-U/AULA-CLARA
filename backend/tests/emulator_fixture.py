"""Offline Moodle and OpenAI doubles for Android and backend integration tests."""

import os
from datetime import datetime, timedelta, timezone
from io import BytesIO
from html import escape
import json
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
        self.new_task_published = False
        self.quiz_attempts = {}
        self.quiz_grade_visible = True
        self.quiz_browser_only = False
        self.quiz_matching_page = False
        self.quiz_cloze_page = False

    async def identity(self, token):
        return Identity(id=ord(token[0]), name="Estudiante Moodle", username="estudiante",
                        email=f"{token[0]}-estudiante@example.com")

    async def snapshot(self, token, user_id):
        now = datetime.now(timezone.utc)
        new_task = [Assignment(id=7, course_id=7, title="Nueva tarea de Moodle", status="pending")]
        if not self.new_task_published:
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
        if assignment_id not in range(1, 8 if self.new_task_published else 7) or course_id != expected_course:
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
        if function.startswith("mod_quiz_"):
            return self.quiz_request(token, function, fields)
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

    def quiz_request(self, token, function, fields):
        quiz = {"id": 1, "course": 7, "coursemodule": 75, "name": "Cuestionario del agua", "grade": 10,
                "timeclose": int((datetime.now(timezone.utc) + timedelta(hours=18)).timestamp()),
                "intro": "<p>Responde las preguntas sobre el ciclo del agua.</p>",
                "navmethod": "free" if self.quiz_matching_page else "sequential",
                "browsersecurity": "safebrowser" if self.quiz_browser_only else "-"}
        attempt = self.quiz_attempts.get(token)
        if function == "mod_quiz_get_quizzes_by_courses":
            return {"quizzes": [quiz] if 7 in fields.values() else [], "warnings": []}
        if function == "mod_quiz_get_user_attempts":
            return {"attempts": [attempt] if attempt else []}
        if function == "mod_quiz_get_quiz_access_information":
            return {"canattempt": True, "preventaccessreasons": []}
        if function == "mod_quiz_get_attempt_access_information":
            return {"isfinished": bool(attempt and attempt["state"] == "finished"), "ispreflightcheckrequired": False,
                    "preventnewattemptreasons": [], "endtime": 0}
        if function == "mod_quiz_start_attempt":
            assert attempt is None
            new = {"id": 100 + len(self.quiz_attempts), "quiz": 1, "state": "inprogress", "attempt": 1, "currentpage": 0,
                   "answers": {}, "sequence": 1}
            self.quiz_attempts[token] = new
            return {"attempt": new, "warnings": []}
        if function == "mod_quiz_get_user_best_grade":
            visible = self.quiz_grade_visible and attempt and attempt["state"] == "finished"
            return {"hasgrade": bool(visible), **({"grade": 10} if visible else {})}
        assert attempt and fields["attemptid"] == attempt["id"]
        if function == "mod_quiz_get_attempt_summary":
            rows, page = [], 0
            while page >= 0:
                data = self.quiz_request(token, "mod_quiz_get_attempt_data", {**fields, "page": page})
                for question in data["questions"]:
                    row = {**question, "page": page}
                    if quiz["navmethod"] == "sequential" and page > attempt["currentpage"]:
                        row.update(html="", type="")
                    rows.append(row)
                page = data["nextpage"]
            return {"warnings": [], "questions": rows}
        if function == "mod_quiz_get_attempt_data":
            page = fields["page"]
            if page not in range(3 if self.quiz_matching_page else 2):
                raise MoodleError(409, "Moodle no muestra esa página.")
            slot = page + 1
            prefix = f"q20:{slot}_"
            sequence = f'<input type="hidden" name="{prefix}:sequencecheck" value="{attempt["sequence"]}">'
            answer = attempt["answers"].get(prefix + "answer", "")
            if page == 0:
                options = "".join(f'<input type="radio" name="{prefix}answer" id="a{index}" value="{index}" '
                                  f'{"checked" if answer == str(index) else ""}><label for="a{index}">{label}</label>'
                                  for index, label in enumerate(("Precipitación", "Evaporación")))
                contents = f'<div class="qtext">¿Cómo pasa el agua líquida a vapor?</div><div class="answer">{options}</div>'
                kind = "multichoice"
            elif page == 1 and self.quiz_matching_page:
                questions = [matching_question(attempt), {"slot": 4, "questionnumber": "3", "type": "ordering",
                             "html": '<div class="qtext">Ordena las etapas en Moodle.</div>'}]
                return {"attempt": attempt, "nextpage": 2, "warnings": [], "questions": questions}
            elif page == 2 and self.quiz_cloze_page:
                return {"attempt": attempt, "nextpage": -1, "warnings": [], "questions": [cloze_question(attempt)]}
            else:
                contents = (f'<div class="qtext">¿Cómo se llama el cambio de vapor a líquido?</div><div class="answer">'
                            f'<input type="text" name="{prefix}answer" value="{escape(answer)}"></div>')
                kind = "shortanswer"
            return {"attempt": attempt, "nextpage": 1 if page == 0 else -1, "warnings": [], "questions": [
                {"slot": slot, "questionnumber": str(slot), "type": kind, "html": f"<div>{sequence}{contents}</div>"},
            ]}
        if function == "mod_quiz_view_attempt":
            if quiz["navmethod"] == "sequential" and fields["page"] not in {attempt["currentpage"], attempt["currentpage"] + 1}:
                raise MoodleError(409, "Moodle no permite cambiar a esa página.")
            attempt["currentpage"] = fields["page"]
            return {"status": True}
        if function in {"mod_quiz_save_attempt", "mod_quiz_process_attempt"}:
            answers = {name: fields[key.replace("[name]", "[value]")] for key, name in fields.items() if key.endswith("[name]")}
            slots = answers.pop("slots")
            for slot in slots.split(",") if slots else ():
                assert answers.pop(f"q20:{slot}_:sequencecheck") == str(attempt["sequence"])
            attempt["answers"].update(answers)
            if slots:
                attempt["sequence"] += 1
            if function == "mod_quiz_process_attempt":
                if fields["finishattempt"]:
                    attempt["state"] = "finished"
                return {"state": attempt["state"], "warnings": []}
            return {"status": True, "warnings": []}
        raise AssertionError(function)


def matching_question(attempt):
    rows = []
    choices = ("Elegir…", "Primera etapa", "Segunda etapa", "Tercera etapa")
    for index, label in enumerate(("Lluvia", "Vapor", "Nubes", "Escorrentía", "Infiltración", "Acumulación")):
        name = f"q20:2_sub{index}"
        saved = attempt["answers"].get(name, "0")
        options = "".join(f'<option value="{i}" {"selected" if str(i) == saved else ""}>{choice}</option>'
                          for i, choice in enumerate(choices))
        rows.append(f'<tr><td id="{name}_itemtext">{label}</td><td><select name="{name}" '
                    f'aria-describedby="q20:2_qtext {name}_itemtext">{options}</select></td></tr>')
    return {"slot": 2, "questionnumber": "2", "type": "match", "sequencecheck": attempt["sequence"],
            "blockedbyprevious": "0", "html": ('<div class="qtext" id="q20:2_qtext">Relaciona cada elemento con su etapa.</div>'
                f'<div class="ablock"><table class="answer"><tbody>{"".join(rows)}</tbody></table></div>')}


def cloze_question(attempt):
    def field(index):
        name = f"q20:3_sub{index}_answer"
        value = escape(attempt["answers"].get(name, ""))
        return (f'<span class="subquestion"><label class="subq accesshide" for="{name}">Respuesta Pregunta 3</label>'
                f'<input type="text" id="{name}" name="{name}" value="{value}" size="11"></span>')

    return {"slot": 3, "questionnumber": "4", "type": "multianswer", "sequencecheck": attempt["sequence"], "html": (
        '<div class="formulation"><h4 class="accesshide">Texto de la pregunta</h4>'
        f'<p>El vapor vuelve al estado {field(2)} al perder calor y forma gotas de {field(1)}.</p></div>')}


class FixtureTutor(Tutor):
    def __init__(self):
        super().__init__("fixture", "fixture")
        self.requests = []
        self.profiles = []
        self.histories = []

    async def complete_structured(self, instructions, input_data, name, schema, mode, read):
        assert mode == "cuestionario" and name == "respuestas_cuestionario"
        proposals = []
        for question in input_data["preguntas"]:
            if question["selectores"]:
                values = [field["options"][0]["id"] if field["options"] else "Condensación" for field in question["selectores"]]
                if question["tipo"] == "numeric_unit":
                    values.insert(0, "1")
            else:
                values = ["1" if question["opciones"] else "Condensación"]
            proposals.append({"slot": question["slot"], "values": values, "reason": "Propuesta basada en la pregunta visible."})
        return read({"status": "completed", "output": [{"type": "message", "content": [
            {"type": "output_text", "text": json.dumps({"answers": proposals})}
        ]}]})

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
    mobile.quiz_matching_page = True
    mobile.quiz_cloze_page = True
    application = fixture_app(os.environ["DATABASE_URL"], mobile=mobile)

    @application.post("/fixture/publish-task", status_code=204)
    def publish_task():
        mobile.new_task_published = True

    @application.get("/latest-android.json")
    def latest_android():
        return {"versionCode": 2_000_000_000, "versionName": "10.0.0"}

    return application
