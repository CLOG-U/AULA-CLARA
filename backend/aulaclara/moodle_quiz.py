import asyncio
import json
import re
from dataclasses import dataclass
from datetime import datetime
from hashlib import sha256

from lxml import etree, html
from pydantic import BaseModel

from .moodle import MoodleError
from .moodle_documents import plain_text
from .moodle_mobile import MoodleMobile, date_from_moodle, indexed

MEDIA = ".//img | .//audio | .//video | .//iframe | .//svg | .//canvas"


class Quiz(BaseModel):
    id: int
    course_id: int
    title: str
    closes_at: datetime | None = None


@dataclass(frozen=True)
class Option:
    key: str
    label: str
    name: str
    value: str
    checked: bool


@dataclass(frozen=True)
class Question:
    slot: int
    number: str
    text: str
    kind: str
    options: tuple[Option, ...] = ()
    current: tuple[str, ...] = ()
    sequence_name: str = ""
    sequence: str = ""
    answer_name: str = ""

    def public(self) -> dict:
        return {"slot": self.slot, "number": self.number, "text": self.text, "kind": self.kind,
                "options": [{"id": option.key, "text": option.label} for option in self.options], "values": self.current}

    def response(self, values: list[str]) -> dict[str, str]:
        def invalid():
            return MoodleError(422, "Revisa las respuestas de esta página antes de guardar.")

        if self.kind == "text":
            if len(values) > 1 or (values and len(values[0]) > 2_000):
                raise invalid()
            fields = {self.answer_name: values[0] if values else ""}
        elif self.kind in {"single", "multiple"}:
            selected = set(values)
            if len(selected) != len(values) or not selected <= {option.key for option in self.options}:
                raise invalid()
            if self.kind == "single":
                if len(selected) > 1:
                    raise invalid()
                fields = {self.options[0].name: next((option.value for option in self.options if option.key in selected), "-1")}
            else:
                fields = {option.name: option.value if option.key in selected else "0" for option in self.options}
        else:
            raise invalid()
        return {self.sequence_name: self.sequence, **fields}


def by_class(element, name):
    return element.xpath(".//*[contains(concat(' ', normalize-space(@class), ' '), $name)]", name=f" {name} ")


def visible_text(element):
    return plain_text(html.tostring(element, encoding="unicode", with_tail=False))


def read_question(raw: dict) -> Question:
    slot = raw["slot"]
    number = str(raw.get("questionnumber", slot))
    fallback = Question(slot, number, "Esta pregunta se puede responder en Moodle.", "external")
    try:
        root = html.fragment_fromstring(raw.get("html", "")[:100_000], create_parent=True)
    except (etree.ParserError, ValueError):
        return fallback
    text_nodes = by_class(root, "qtext")
    if not text_nodes or text_nodes[0].xpath(MEDIA):
        return fallback
    question_text = visible_text(text_nodes[0])
    if raw.get("type") == "description":
        return Question(slot, number, question_text, "description")
    if not question_text or raw.get("blockedbyprevious"):
        return fallback
    prefix = re.compile(rf"q[0-9]+:{slot}_")
    sequence = next((node for node in root.xpath(".//input[@type='hidden'][@name]")
                     if prefix.match(node.get("name")) and node.get("name").endswith(":sequencecheck")), None)
    if sequence is None or not sequence.get("value", "").isdigit():
        return fallback
    sequence_name, sequence_value = sequence.get("name"), sequence.get("value")
    answer_areas = by_class(root, "answer")
    if raw.get("type") in {"multichoice", "truefalse"} and answer_areas:
        options = []
        inputs = answer_areas[0].xpath(".//input[@type='radio' or @type='checkbox'][not(@disabled)]")
        types = {node.get("type") for node in inputs}
        if len(types) != 1 or not 2 <= len(inputs) <= 40:
            return fallback
        for index, node in enumerate(inputs):
            name, value = node.get("name", ""), node.get("value", "")
            labels = root.xpath(".//label[@for=$id]", id=node.get("id", "")) if node.get("id") else []
            if not labels and node.get("aria-labelledby"):
                labels = root.xpath(".//*[@id=$id]", id=node.get("aria-labelledby"))
            label_node = labels[0] if labels else node.getparent()
            label = visible_text(label_node)
            if not name.startswith(sequence_name.removesuffix(":sequencecheck")) or not value or not label or label_node.xpath(MEDIA):
                return fallback
            options.append(Option(str(index), label, name, value, node.get("checked") is not None))
        kind = "single" if types == {"radio"} else "multiple"
        names = {option.name for option in options}
        if len(names) != (1 if kind == "single" else len(options)):
            return fallback
        return Question(slot, number, question_text, kind, tuple(options), tuple(o.key for o in options if o.checked),
                        sequence_name, sequence_value)
    if raw.get("type") in {"shortanswer", "numerical"} and not root.xpath(".//select"):
        fields = root.xpath(".//input[(@type='text' or @type='number') and not(@disabled)][@name]")
        if len(fields) == 1 and fields[0].get("name").startswith(sequence_name.removesuffix(":sequencecheck")):
            return Question(slot, number, question_text, "text", current=(fields[0].get("value", ""),),
                            sequence_name=sequence_name, sequence=sequence_value, answer_name=fields[0].get("name"))
    return fallback


@dataclass(frozen=True)
class QuizPage:
    index: int
    next_page: int | None
    previous: int | None
    questions: tuple[Question, ...]

    @property
    def revision(self) -> str:
        state = [(q.public(), q.sequence_name, q.sequence, q.answer_name,
                  [(o.name, o.value) for o in q.options]) for q in self.questions]
        return sha256(json.dumps(state, ensure_ascii=False).encode()).hexdigest()

    @property
    def editable(self) -> bool:
        return bool(self.questions) and all(q.kind != "external" for q in self.questions)

    def public(self) -> dict:
        return {"page": self.index, "next_page": self.next_page, "previous_page": self.previous,
                "editable": self.editable, "revision": self.revision, "questions": [q.public() for q in self.questions]}

    def fields(self, answers: dict[int, list[str]]) -> dict[str, str]:
        questions = {q.slot: q for q in self.questions if q.kind != "description"}
        if not self.editable or questions.keys() != answers.keys():
            raise MoodleError(422, "Revisa todas las preguntas de esta página antes de continuar.")
        fields = {"slots": ",".join(map(str, questions))}
        for slot, question in questions.items():
            fields.update(question.response(answers[slot]))
        return {f"data[{index}][{part}]": field for index, (name, value) in enumerate(fields.items())
                for part, field in (("name", name), ("value", value))}

    def saved(self, answers: dict[int, list[str]]) -> bool:
        for question in self.questions:
            if question.kind == "description":
                continue
            desired = answers.get(question.slot)
            if desired is None:
                return False
            if question.kind == "text":
                if "".join(desired).strip() != "".join(question.current).strip():
                    return False
            elif set(desired) != set(question.current):
                return False
        return True


class MoodleQuizzes:
    def __init__(self, mobile: MoodleMobile):
        self.mobile = mobile

    async def list_for(self, token: str, courses: list[int]) -> tuple[list[Quiz], bool]:
        if not courses:
            return [], False
        try:
            data = await self.mobile.request(token, "mod_quiz_get_quizzes_by_courses", **indexed("courseids", courses))
        except MoodleError:
            return [], True
        return [Quiz(id=item["id"], course_id=item["course"], title=item["name"],
                     closes_at=date_from_moodle(item.get("timeclose")))
                for item in data.get("quizzes", []) if item.get("course") in courses and item.get("visible", 1)], bool(data.get("warnings"))

    async def lookup(self, token: str, course: int, quiz: int) -> dict:
        data = await self.mobile.request(token, "mod_quiz_get_quizzes_by_courses", **{"courseids[0]": course})
        item = next((row for row in data.get("quizzes", []) if row.get("course") == course and row.get("id") == quiz
                     and row.get("visible", 1)), None)
        if item is None:
            raise MoodleError(404, "Moodle no muestra este cuestionario en tu materia.")
        return item

    async def attempts(self, token: str, quiz: int) -> list[dict]:
        data = await self.mobile.request(token, "mod_quiz_get_user_attempts", quizid=quiz, status="all")
        return [row for row in data.get("attempts", []) if row.get("quiz") == quiz and not row.get("preview")]

    async def visible_grade(self, token: str, quiz: dict) -> dict | None:
        try:
            data = await self.mobile.request(token, "mod_quiz_get_user_best_grade", quizid=quiz["id"])
        except MoodleError:
            return None
        return {"value": data["grade"], "maximum": quiz.get("grade")} if data.get("hasgrade") and data.get("grade") is not None else None

    def url(self, quiz: dict) -> str:
        module = int(quiz.get("coursemodule", 0))
        return f"{self.mobile.url}/mod/quiz/view.php?id={module}" if module else f"{self.mobile.url}/mod/quiz/view.php?q={quiz['id']}"

    async def overview(self, token: str, quiz: dict) -> dict:
        identifier = quiz["id"]
        access, limits, attempts = await asyncio.gather(
            self.mobile.request(token, "mod_quiz_get_quiz_access_information", quizid=identifier),
            self.mobile.request(token, "mod_quiz_get_attempt_access_information", quizid=identifier),
            self.attempts(token, identifier),
        )
        latest = max(attempts, key=lambda row: row["attempt"], default=None)
        active = latest if latest and latest["state"] in {"inprogress", "overdue"} else None
        browser_only = quiz.get("browsersecurity") not in {None, "", "-"} or limits.get("ispreflightcheckrequired")
        reasons = access.get("preventaccessreasons", [])
        can_attempt = bool(access.get("canattempt")) and not browser_only and not reasons
        can_start = can_attempt and active is None and not limits.get("isfinished") and not limits.get("preventnewattemptreasons")
        notice = "Abre este cuestionario en Moodle para cumplir sus condiciones de acceso." if browser_only else ""
        if not notice:
            notice = "\n".join(map(plain_text, reasons or ([] if active else limits.get("preventnewattemptreasons", []))))
        grade = await self.visible_grade(token, quiz) if any(row["state"] == "finished" for row in attempts) else None
        return {"title": quiz["name"], "description": plain_text(quiz.get("intro") or ""), "moodle_url": self.url(quiz),
                "can_start": can_start, "can_resume": can_attempt and active is not None and active["state"] == "inprogress",
                "attempt_id": active["id"] if active else None, "state": latest["state"] if latest else "new",
                "end_time": limits.get("endtime") if active else None, "grade": grade, "notice": notice}

    async def owned_attempt(self, token: str, quiz: dict, attempt_id: int) -> dict:
        attempt = next((row for row in await self.attempts(token, quiz["id"]) if row["id"] == attempt_id), None)
        if attempt is None:
            raise MoodleError(404, "Este intento no está disponible en tu cuenta.")
        return attempt

    async def ensure_access(self, token: str, quiz: dict, attempt: dict) -> int | None:
        access, limits = await asyncio.gather(
            self.mobile.request(token, "mod_quiz_get_quiz_access_information", quizid=quiz["id"]),
            self.mobile.request(token, "mod_quiz_get_attempt_access_information", quizid=quiz["id"], attemptid=attempt["id"]),
        )
        if (attempt.get("state") != "inprogress" or not access.get("canattempt") or access.get("preventaccessreasons")
                or quiz.get("browsersecurity") not in {None, "", "-"} or limits.get("ispreflightcheckrequired")):
            raise MoodleError(409, "Moodle restringe este intento. Consulta el estado o ábrelo en Moodle.")
        return limits.get("endtime")

    async def page(self, token: str, quiz: dict, attempt: dict, number: int) -> QuizPage:
        raw = await self.mobile.request(token, "mod_quiz_get_attempt_data", attemptid=attempt["id"], page=number)
        if raw.get("messages") or raw.get("warnings") or raw.get("attempt", {}).get("state") != "inprogress":
            raise MoodleError(409, "Moodle no confirmó que el intento siga abierto. Actualiza el cuestionario.")
        next_page = raw.get("nextpage", -1)
        return QuizPage(number, next_page if next_page >= 0 else None, number - 1 if number and quiz.get("navmethod") != "sequential" else None,
                        tuple(read_question(question) for question in raw.get("questions", [])))

    async def start(self, token: str, quiz: dict) -> tuple[int, QuizPage, int | None]:
        overview = await self.overview(token, quiz)
        if overview["can_resume"]:
            attempt = await self.owned_attempt(token, quiz, overview["attempt_id"])
        elif overview["can_start"]:
            opened = await self.mobile.request(token, "mod_quiz_start_attempt", quizid=quiz["id"])
            attempt = opened.get("attempt") or {}
            if not isinstance(attempt, dict) or not attempt.get("id") or attempt.get("preview"):
                raise MoodleError(409, "Moodle no abrió el intento. Actualiza el cuestionario para comprobar su estado.")
        else:
            raise MoodleError(409, overview["notice"] or "Moodle no permite abrir un nuevo intento en este momento.")
        end_time = await self.ensure_access(token, quiz, attempt)
        return attempt["id"], await self.page(token, quiz, attempt, attempt.get("currentpage", 0)), end_time
