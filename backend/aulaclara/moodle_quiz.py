import asyncio
from copy import deepcopy
import json
import re
from dataclasses import dataclass
from datetime import datetime
from hashlib import sha256
from html import escape
from typing import Literal
from urllib.parse import urlencode

from lxml import etree, html
from pydantic import BaseModel

from .moodle import MoodleError
from .moodle_documents import plain_text
from .moodle_mobile import MoodleMobile, date_from_moodle, indexed
from .quiz_media import QuizImage, question_image

MEDIA = ".//img | .//audio | .//video | .//iframe | .//svg | .//canvas | .//object | .//embed"
MAX_PAGE_IMAGES = 12
MAX_DRAFT_QUESTIONS = 500
MATCH_TYPES = {"match", "randomsamatch"}
BLANK_MARKER = "\ue000"


class Quiz(BaseModel):
    id: int
    course_id: int
    title: str
    closes_at: datetime | None = None
    status: Literal["pending", "inprogress", "submitted", "unknown"] = "unknown"


@dataclass(frozen=True)
class Option:
    key: str
    label: str
    name: str
    value: str
    checked: bool
    images: tuple[QuizImage, ...] = ()

    def public(self):
        return {"id": self.key, "text": self.label, "images": [image.public() for image in self.images]}


@dataclass(frozen=True)
class Selector:
    name: str
    label: str
    options: tuple[Option, ...]
    empty: str

    def value(self, key: str) -> str:
        if not self.options:
            if len(key) > 2_000 or "\n" in key or "\r" in key:
                raise MoodleError(422, "Escribe cada respuesta en una sola línea.")
            return key
        if not key:
            return self.empty
        option = next((option for option in self.options if option.key == key), None)
        if option is None:
            raise MoodleError(422, "Elige una de las opciones que muestra Moodle.")
        return option.value

    def public(self):
        return {"label": self.label, "options": [option.public() for option in self.options]}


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
    selectors: tuple[Selector, ...] = ()
    images: tuple[QuizImage, ...] = ()
    answer_format: str | None = None
    source_answer: str = ""
    notice: str = ""
    fragments: tuple[str, ...] = ()

    @property
    def media(self) -> tuple[QuizImage, ...]:
        return self.images + tuple(image for option in self.options for image in option.images)

    @property
    def answerable(self) -> bool:
        return self.kind not in {"external", "blocked", "description"}

    @property
    def can_suggest(self) -> bool:
        return self.answerable and not self.media

    @property
    def has_blanks(self) -> bool:
        return not self.current or any(not value.strip() for value in self.current)

    def public(self) -> dict:
        data = {"slot": self.slot, "number": self.number, "text": self.text, "kind": self.kind,
                "options": [option.public() for option in self.options], "values": self.current,
                "selectors": [selector.public() for selector in self.selectors], "images": [image.public() for image in self.images],
                "notice": self.notice}
        if self.fragments:
            data["fragments"] = self.fragments
        return data

    def response(self, values: list[str]) -> dict[str, str]:
        def invalid():
            return MoodleError(422, "Revisa las respuestas de esta página antes de guardar.")

        if self.kind in {"text", "essay"}:
            if len(values) > 1 or (values and len(values[0]) > 2_000):
                raise invalid()
            value = values[0] if values else ""
            if self.answer_format == "1":
                value = self.source_answer if (value,) == self.current else escape(value).replace("\n", "<br>")
            fields = {self.answer_name: value}
            if self.answer_format is not None:
                fields[f"{self.answer_name}format"] = self.answer_format
        elif self.kind in {"matching", "numeric_unit", "fill_blanks"}:
            count = len(self.selectors) + (1 if self.answer_name else 0)
            if len(values) != count or (self.answer_name and len(values[0]) > 2_000):
                raise invalid()
            fields = {self.answer_name: values[0]} if self.answer_name else {}
            chosen = values[1:] if self.answer_name else values
            fields.update({selector.name: selector.value(key) for selector, key in zip(self.selectors, chosen, strict=True)})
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


def visible_text(element, *, label_gaps: bool = False) -> str:
    copy = deepcopy(element)
    if label_gaps:
        for index, node in enumerate(copy.xpath(".//select[@name]"), start=1):
            node.tail = f" [Respuesta {index}] {node.tail or ''}"
    for node in copy.xpath(".//select | .//textarea | .//button"):
        node.drop_tree()
    for name in ("accesshide", "sr-only", "visually-hidden"):
        for label in by_class(copy, name):
            label.drop_tree()
    for node in copy.xpath(".//img[@alt]"):
        node.tail = f" {node.get('alt')} {node.tail or ''}"
    return plain_text(html.tostring(copy, encoding="unicode", with_tail=False))


def collect_graphics(element, site_url: str, expanded: bool) -> tuple[tuple[QuizImage, ...], bool]:
    images = []
    nodes = element.xpath(MEDIA)
    for node in nodes:
        image = question_image(site_url, node.get("src", ""), node.get("alt", "")) if expanded and node.tag == "img" else None
        if image is not None and len(images) < 4:
            images.append(image)
    return tuple(images), len(images) == len(nodes)


def matching_fields(root, prefix: str):
    return [node for node in root.xpath(".//select[@name]")
            if re.fullmatch(rf"{prefix}sub[0-9]+", node.get("name"))]


def selector_options(node, *, zero_is_empty: bool = False) -> tuple[tuple[Option, ...], str]:
    options = []
    empty = ""
    name = node.get("name")
    for option in node.xpath(".//option[@value]"):
        value = option.get("value")
        if value == "" or (zero_is_empty and value == "0"):
            empty = value
        elif option.get("disabled") is None:
            options.append(Option(str(len(options)), visible_text(option), name, value, option.get("selected") is not None))
    if not 1 <= len(options) <= 40 or any(not option.label for option in options):
        return (), empty
    return tuple(options), empty


def read_selectors(root, field_prefix: str, question_type: str):
    selectors, current = [], []
    matching = question_type in MATCH_TYPES
    nodes = matching_fields(root, re.escape(field_prefix)) if matching else root.xpath(".//select[@name]")
    for index, node in enumerate(nodes, start=1):
        name = node.get("name", "")
        suffix = name.removeprefix(field_prefix)
        if not name.startswith(field_prefix) or node.get("multiple") is not None or node.get("disabled") is not None:
            return (), ()
        if ((question_type == "gapselect" and not re.fullmatch(r"p\d+", suffix))
                or (question_type == "numerical" and suffix != "unit")):
            return (), ()
        descriptions = node.get("aria-describedby", "").split()
        stems = node.xpath("ancestor::tr[1]/*[self::td or self::th][1]") if matching else []
        if not stems and descriptions:
            stems = root.xpath(".//*[@id=$id]", id=descriptions[-1])
        if stems and stems[0].xpath(MEDIA):
            return (), ()
        label = visible_text(stems[0]) if stems else ""
        if not label:
            label = "Unidad" if question_type == "numerical" else f"Respuesta {index}"
        options, empty = selector_options(node, zero_is_empty=matching)
        if not options:
            return (), ()
        selectors.append(Selector(name, label, options, empty))
        current.append(next((option.key for option in options if option.checked), ""))
    if not 1 <= len(selectors) <= 39 or len({selector.name for selector in selectors}) != len(selectors):
        return (), ()
    return tuple(selectors), tuple(current)


def question_sequence(root, raw: dict, slot: int, *, render_fields: str | None = None) -> tuple[str, str] | None:
    prefix = rf"q[0-9]+:{slot}_"
    names = [node for node in root.xpath(".//input[@type='hidden'][@name]")
             if re.fullmatch(prefix + ":sequencecheck", node.get("name"))]
    if names:
        node = names[0]
        value = node.get("value", "")
        return (node.get("name"), value) if len(names) == 1 and re.fullmatch(r"[0-9]+", value) else None
    counter = raw.get("sequencecheck")
    if render_fields and type(counter) is int and counter >= 0:
        pattern = re.compile(rf"({prefix}){render_fields}")
        prefixes = {match[1] for node in root.xpath(".//input[@name] | .//select[@name]")
                    if (match := pattern.fullmatch(node.get("name")))}
        if len(prefixes) == 1:
            return f"{prefixes.pop()}:sequencecheck", str(counter)
    return None


def read_inline_blanks(root, container, raw: dict, site_url: str, slot: int, number: str) -> Question | None:
    cloze = raw.get("type") == "multianswer"
    suffix = r"sub[0-9]+_answer" if cloze else "answer"
    sequence = question_sequence(root, raw, slot, render_fields=suffix)
    if sequence is None:
        return None
    sequence_name, counter = sequence
    prefix = sequence_name.removesuffix(":sequencecheck")
    content = deepcopy(container)
    for name in ("outcome", "im-controls", "validationerror"):
        for node in by_class(content, name):
            node.drop_tree()
    images, supported_media = collect_graphics(content, site_url, True)
    if not supported_media or BLANK_MARKER in visible_text(content):
        return None
    controls = [node for node in content.xpath(".//input[@name] | .//select[@name] | .//textarea[@name]")
                if node.get("name").startswith(prefix + ("sub" if cloze else "answer"))]
    if not 1 <= len(controls) <= (40 if cloze else 1):
        return None
    fields, values = [], []
    for index, node in enumerate(controls, 1):
        name = node.get("name")
        if not re.fullmatch(suffix, name.removeprefix(prefix)) or any(attr in node.attrib for attr in ("readonly", "disabled", "multiple")):
            return None
        if node.tag == "select" and cloze:
            options, empty = selector_options(node)
            if not options:
                return None
            value = next((option.key for option in options if option.checked), "")
        elif node.tag == "input" and node.get("type", "text") in {"text", "number"}:
            options, empty, value = (), "", node.get("value", "")
        else:
            return None
        fields.append(Selector(name, f"Espacio {index}", options, empty))
        values.append(value)
        node.tail = f" {BLANK_MARKER} {node.tail or ''}"
        node.drop_tree()
    if len({field.name for field in fields}) != len(fields):
        return None
    fragments = tuple(part.strip() for part in visible_text(content).split(BLANK_MARKER))
    if len(fragments) != len(fields) + 1:
        return None
    text = fragments[0] + "".join(f" [Espacio {i}] {part}" for i, part in enumerate(fragments[1:], 1))
    return Question(slot, number, text.strip(), "fill_blanks", current=tuple(values), sequence_name=sequence_name,
                    sequence=counter, selectors=tuple(fields), fragments=fragments, images=images)


def read_question(raw: dict, site_url: str = "", expanded: bool = False, *, inline_blanks: bool = False) -> Question:
    slot = raw["slot"]
    number = str(raw.get("questionnumber", slot))
    question_type = raw.get("type")
    fallback = Question(slot, number, "Esta pregunta se puede responder en Moodle.", "external")
    if raw.get("blockedbyprevious") in (True, "1", "true"):
        return Question(slot, number, "Moodle requiere completar la pregunta anterior antes de responder esta.", "blocked")
    try:
        root = html.fragment_fromstring(raw.get("html", "")[:100_000], create_parent=True)
    except (etree.ParserError, ValueError):
        return fallback
    text_nodes = by_class(root, "qtext")
    if expanded and inline_blanks and question_type in {"multianswer", "shortanswer"}:
        if question_type == "multianswer":
            prompt = (by_class(root, "formulation") or [root])[0]
        else:
            prompt = text_nodes[0] if text_nodes else None
        if prompt is not None:
            inline = read_inline_blanks(root, prompt, raw, site_url, slot, number)
            if inline is not None:
                return inline
    matching = expanded and question_type in MATCH_TYPES
    if not text_nodes and not matching:
        return fallback
    question_text = visible_text(text_nodes[0], label_gaps=question_type == "gapselect") if text_nodes else ""
    images, supported_media = collect_graphics(text_nodes[0], site_url, expanded) if text_nodes else ((), True)
    fallback = Question(slot, number, question_text or "Enunciado de Moodle", "external", images=images,
                        notice="Para responder esta pregunta, abre la misma página en Moodle.")
    if not supported_media or (not question_text and not images and not matching):
        return fallback
    if question_type == "description":
        return Question(slot, number, question_text, "description", images=images)
    sequence = question_sequence(root, raw, slot, render_fields=r"sub[0-9]+" if matching else None)
    if sequence is None:
        return fallback
    sequence_name, sequence_value = sequence
    field_prefix = sequence_name.removesuffix(":sequencecheck")
    base = dict(slot=slot, number=number, text=question_text, sequence_name=sequence_name, sequence=sequence_value, images=images)
    answer_areas = by_class(root, "answer")
    if question_type in {"multichoice", "truefalse"} and answer_areas:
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
            graphics, readable = collect_graphics(label_node, site_url, expanded)
            if not name.startswith(field_prefix) or not value or (not label and not graphics) or not readable:
                return fallback
            options.append(Option(str(index), label or f"Opción {index + 1}", name, value, node.get("checked") is not None, graphics))
        kind = "single" if types == {"radio"} else "multiple"
        names = {option.name for option in options}
        if len(names) != (1 if kind == "single" else len(options)):
            return fallback
        return Question(**base, kind=kind, options=tuple(options), current=tuple(o.key for o in options if o.checked))
    if question_type in {"shortanswer", "numerical", "calculated", "calculatedsimple"}:
        fields = root.xpath(".//input[(@type='text' or @type='number') and not(@disabled)][@name]")
        if len(fields) != 1 or fields[0].get("name") != f"{field_prefix}answer":
            return fallback
        number_radio = root.xpath(".//input[@type='radio' or @type='checkbox'][not(@disabled)]")
        if number_radio:
            return fallback
        value = fields[0].get("value", "")
        if not root.xpath(".//select"):
            return Question(**base, kind="text", current=(value,), answer_name=fields[0].get("name"))
        if expanded and question_type == "numerical":
            selectors, selected = read_selectors(root, field_prefix, question_type)
            if len(selectors) == 1:
                return Question(**base, kind="numeric_unit", current=(value, *selected), answer_name=fields[0].get("name"),
                                selectors=selectors)
    if matching or (expanded and question_type == "gapselect"):
        selectors, selected = read_selectors(root, field_prefix, question_type)
        if selectors:
            return Question(**base, kind="matching", selectors=selectors, current=selected)
    if expanded and question_type == "essay":
        textareas = root.xpath(".//textarea[@name=$name][not(@disabled or @readonly)]", name=f"{field_prefix}answer")
        extras = root.xpath(".//input[@name=$attachments or @name=$draft]", attachments=f"{field_prefix}attachments",
                            draft=f"{field_prefix}answer:itemid")
        formats = root.xpath(".//input[@name=$name]/@value | .//select[@name=$name]/option[@selected]/@value",
                             name=f"{field_prefix}answerformat")
        if len(textareas) == 1 and not extras and len(formats) == 1 and formats[0] in {"0", "1", "2", "4"}:
            source = textareas[0].text_content()
            text = plain_text(source) if formats[0] == "1" else source
            return Question(**base, kind="essay", current=(text,), answer_name=f"{field_prefix}answer",
                            answer_format=formats[0], source_answer=source)
    return fallback


@dataclass(frozen=True)
class QuizPage:
    index: int
    next_page: int | None
    previous: int | None
    questions: tuple[Question, ...]
    attempt_url: str = ""
    sequential: bool = False

    @property
    def revision(self) -> str:
        state = [(q.public(), q.sequence_name, q.sequence, q.answer_name, q.answer_format, q.source_answer,
                  [(o.name, o.value) for o in q.options],
                  [(s.name, s.empty, [(o.key, o.value) for o in s.options]) for s in q.selectors]) for q in self.questions]
        return sha256(json.dumps((self.index, self.next_page, self.previous, self.sequential, state), ensure_ascii=False).encode()).hexdigest()

    @property
    def editable(self) -> bool:
        return bool(self.questions) and all(q.kind not in {"external", "blocked"} for q in self.questions)

    def public(self) -> dict:
        return {"page": self.index, "next_page": self.next_page, "previous_page": self.previous,
                "editable": self.editable, "revision": self.revision, "attempt_url": self.attempt_url, "sequential": self.sequential,
                "questions": [q.public() for q in self.questions]}

    def saved(self, answers: dict[int, list[str]]) -> bool:
        questions = {q.slot: q for q in self.questions if q.answerable}
        if not answers.keys() <= questions.keys():
            return False
        for slot, desired in answers.items():
            question = questions[slot]
            if question.kind in {"text", "essay"}:
                expected = "".join(desired).replace("\r\n", "\n")
                if question.answer_format == "1":
                    expected = plain_text(escape(expected).replace("\n", "<br>"))
                if expected.strip() != "".join(question.current).replace("\r\n", "\n").strip():
                    return False
            elif question.kind in {"matching", "numeric_unit", "fill_blanks"}:
                if tuple(value.strip() for value in desired) != tuple(value.strip() for value in question.current):
                    return False
            elif set(desired) != set(question.current):
                return False
        return True


def answer_fields(questions: tuple[Question, ...], answers: dict[int, list[str]]) -> dict[str, str]:
    by_slot = {question.slot: question for question in questions if question.answerable}
    if not answers.keys() <= by_slot.keys():
        raise MoodleError(422, "Moodle no permite guardar una de las respuestas seleccionadas.")
    fields = {"slots": ",".join(map(str, answers))}
    for slot, values in answers.items():
        fields.update(by_slot[slot].response(values))
    return {f"data[{index}][{part}]": field for index, (name, value) in enumerate(fields.items())
            for part, field in (("name", name), ("value", value))}


@dataclass(frozen=True)
class QuizDraft:
    pages: tuple[QuizPage, ...]

    @property
    def revision(self) -> str:
        return sha256("".join(page.revision for page in self.pages).encode()).hexdigest()

    @property
    def questions(self) -> tuple[Question, ...]:
        return tuple(question for page in self.pages for question in page.questions)

    def public(self) -> dict:
        return {"pages": [page.public() for page in self.pages], "revision": self.revision}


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
        visible = [Quiz(id=item["id"], course_id=item["course"], title=item["name"],
                        closes_at=date_from_moodle(item.get("timeclose")))
                   for item in data.get("quizzes", []) if item.get("course") in courses and item.get("visible", 1)]

        async def refresh_status(quiz: Quiz) -> None:
            try:
                attempts = await self.attempts(token, quiz.id, require_complete=True)
            except MoodleError:
                return
            latest = max(attempts, key=lambda row: row["attempt"], default=None)
            if latest and latest["state"] in {"inprogress", "overdue"}:
                quiz.status = "inprogress"
            elif any(row["state"] == "finished" for row in attempts):
                quiz.status = "submitted"
            else:
                quiz.status = "pending"

        try:
            async with asyncio.timeout(15):
                await asyncio.gather(*(refresh_status(quiz) for quiz in visible))
        except TimeoutError:
            pass
        return visible, bool(data.get("warnings"))

    async def lookup(self, token: str, course: int, quiz: int) -> dict:
        data = await self.mobile.request(token, "mod_quiz_get_quizzes_by_courses", **{"courseids[0]": course})
        item = next((row for row in data.get("quizzes", []) if row.get("course") == course and row.get("id") == quiz
                     and row.get("visible", 1)), None)
        if item is None:
            raise MoodleError(404, "Moodle no muestra este cuestionario en tu materia.")
        return item

    async def attempts(self, token: str, quiz: int, *, require_complete: bool = False) -> list[dict]:
        data = await self.mobile.request(token, "mod_quiz_get_user_attempts", quizid=quiz, status="all")
        if require_complete and data.get("warnings"):
            raise MoodleError(502, "Moodle no confirmó los intentos de este cuestionario.")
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

    async def page(self, token: str, quiz: dict, attempt: dict, number: int, *, expanded: bool = False,
                   inline_blanks: bool = False) -> QuizPage:
        raw = await self.mobile.request(token, "mod_quiz_get_attempt_data", attemptid=attempt["id"], page=number)
        if raw.get("messages") or raw.get("warnings") or raw.get("attempt", {}).get("state") != "inprogress":
            raise MoodleError(409, "Moodle no confirmó que el intento siga abierto. Actualiza el cuestionario.")
        next_page = raw.get("nextpage", -1)
        return self.render_page(quiz, attempt, number, next_page if next_page >= 0 else None, raw.get("questions", []),
                                expanded=expanded, inline_blanks=inline_blanks)

    def render_page(self, quiz: dict, attempt: dict, number: int, next_page: int | None, raw_questions: list[dict], *,
                    expanded: bool, inline_blanks: bool) -> QuizPage:
        params = {"attempt": attempt["id"], "page": number}
        if quiz.get("coursemodule"):
            params["cmid"] = quiz["coursemodule"]
        attempt_url = f"{self.mobile.url}/mod/quiz/attempt.php?{urlencode(params)}"
        questions = []
        images_left = MAX_PAGE_IMAGES
        for raw_question in raw_questions:
            question = read_question(raw_question, self.mobile.url, expanded, inline_blanks=inline_blanks)
            if len(question.media) > images_left:
                question = read_question(raw_question)
            questions.append(question)
            images_left -= len(question.media)
        sequential = quiz.get("navmethod") == "sequential"
        return QuizPage(number, next_page, number - 1 if number and not sequential else None,
                        tuple(questions), attempt_url, sequential)

    async def summary(self, token: str, attempt: dict) -> list[dict]:
        result = await self.mobile.request(token, "mod_quiz_get_attempt_summary", attemptid=attempt["id"])
        rows = result.get("questions")
        if result.get("warnings") or not isinstance(rows, list) or not rows or any(
            not isinstance(row, dict) or type(row.get("slot")) is not int or type(row.get("page")) is not int
            or row["page"] < 0 for row in rows
        ):
            raise MoodleError(502, "Moodle no entregó el índice del intento.")
        return rows

    async def draft(self, token: str, quiz: dict, attempt: dict) -> QuizDraft:
        if quiz.get("navmethod") != "free":
            raise MoodleError(409, "El borrador completo requiere que Moodle permita la navegación libre.")
        rows = await self.summary(token, attempt)
        if len(rows) > MAX_DRAFT_QUESTIONS:
            raise MoodleError(422, "Este cuestionario es demasiado extenso para un solo borrador. Puedes trabajarlo por páginas.")
        if any(not row.get("html") or not row.get("type") for row in rows) or len({row["slot"] for row in rows}) != len(rows):
            raise MoodleError(409, "Moodle todavía restringe el acceso a parte de este cuestionario.")
        by_page: dict[int, list[dict]] = {}
        for row in rows:
            by_page.setdefault(row["page"], []).append(row)
        numbers = sorted(by_page)
        if numbers != list(range(len(numbers))):
            raise MoodleError(502, "Moodle entregó un listado incompleto de páginas.")
        return QuizDraft(tuple(self.render_page(quiz, attempt, number, number + 1 if number < numbers[-1] else None,
                                                by_page[number], expanded=True, inline_blanks=True) for number in numbers))

    async def resume(self, token: str, quiz: dict, attempt: dict, *, expanded: bool = False,
                     inline_blanks: bool = False) -> tuple[int, QuizPage, int | None]:
        end_time = await self.ensure_access(token, quiz, attempt)
        page = await self.page(token, quiz, attempt, attempt.get("currentpage", 0), expanded=expanded, inline_blanks=inline_blanks)
        return attempt["id"], page, end_time

    async def start(self, token: str, quiz: dict, *, expanded: bool = False,
                    inline_blanks: bool = False) -> tuple[int, QuizPage, int | None]:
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
        return await self.resume(token, quiz, attempt, expanded=expanded, inline_blanks=inline_blanks)
