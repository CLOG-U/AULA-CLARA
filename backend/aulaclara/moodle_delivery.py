from hashlib import sha256
from pathlib import PurePosixPath
import re

from .moodle import MoodleError
from .moodle_documents import plain_text
from .moodle_mobile import MoodleMobile


def declaration(task: dict) -> dict | None:
    if not task.get("requiresubmissionstatement"):
        return None
    raw = task.get("submissionstatement") or ""
    text = plain_text(raw)
    if not text:
        raise MoodleError(422, "Moodle exige una declaración que no está disponible en Aula Clara. Descarga el archivo y entrégalo en Moodle.")
    return {"text": text, "digest": sha256(raw.encode()).hexdigest()}


def file_settings(task: dict) -> dict:
    return {item["name"]: item["value"] for item in task.get("configs", ())
            if item.get("plugin") == "file" and item.get("subtype") == "assignsubmission"}


def check_file_submission(task: dict, size: int, filename: str) -> None:
    if task.get("teamsubmission"):
        raise MoodleError(422, "Esta tarea es grupal. Descarga el archivo y entrégalo en Moodle con tu equipo.")
    settings = file_settings(task)
    if task.get("nosubmissions") or not settings or str(settings.get("enabled", "1")) == "0":
        raise MoodleError(422, "Esta tarea no admite adjuntar archivos desde Aula Clara. Puedes guardarlo y abrir la tarea en Moodle.")
    accepted = re.split(r"[\s,;]+", str(settings.get("filetypeslist") or "").strip().lower())
    if accepted and all(file_type.startswith(".") for file_type in accepted):
        extension = PurePosixPath(filename).suffix.lower()
        if extension not in accepted:
            raise MoodleError(422, f"Moodle admite {', '.join(accepted)}. Guarda el archivo o genera la entrega en un formato admitido.")
    byte_limit = str(settings.get("maxsubmissionsizebytes", "0"))
    if byte_limit.isdigit() and 0 < int(byte_limit) < size:
        raise MoodleError(422, "El archivo supera el tamaño permitido en Moodle. El archivo sigue guardado en Aula Clara.")


async def last_attempt(mobile: MoodleMobile, token: str, assignment_id: int) -> dict:
    response = await mobile.request(token, "mod_assign_get_submission_status", assignid=assignment_id)
    attempt = response.get("lastattempt")
    if not isinstance(attempt, dict):
        raise MoodleError(502, "Moodle no informó si la entrega está disponible.")
    return attempt


def submitted_files(submission: dict) -> list[dict]:
    return [file for plugin in submission.get("plugins", ()) for area in plugin.get("fileareas", ())
            for file in area.get("files", ())]


def includes_file(submission: dict, document: dict) -> bool:
    return any(file.get("filename") == document["filename"] and file.get("filesize") == len(document["pdf"])
               for file in submitted_files(submission))


def has_existing_work(submission: dict) -> bool:
    return bool(submitted_files(submission) or submission.get("status") in {"submitted", "reopened"}
                or any(plain_text(field.get("text") or "") or field.get("files")
                       for plugin in submission.get("plugins", ()) for field in plugin.get("editorfields", ())))


async def deliver_file(mobile: MoodleMobile, token: str, course_id: int, assignment_id: int,
                      document: dict, declaration_digest: str | None) -> tuple[str, str]:
    task = await mobile.assignment(token, course_id, assignment_id)
    attempt = await last_attempt(mobile, token, assignment_id)
    submission = attempt.get("submission") or {}
    known_file = document["previous_status"] in {"pending", "sending"} and includes_file(submission, document)
    confirmed = "Moodle confirmó que el archivo quedó entregado."
    pending = "Moodle todavía no confirmó la entrega. El archivo sigue guardado. Puedes volver a comprobar el envío."
    if known_file and submission.get("status") == "submitted":
        return "submitted", confirmed
    check_file_submission(task, len(document["pdf"]), document["filename"])
    statement = declaration(task)
    if statement and statement["digest"] != declaration_digest:
        raise MoodleError(409, "Vuelve a revisar y confirmar la declaración de Moodle antes de enviar.")
    if not known_file and has_existing_work(submission):
        raise MoodleError(409, "La tarea ya tiene contenido en Moodle. Guarda el archivo y usa Moodle si quieres modificar esa entrega.")
    if not known_file and (not attempt.get("canedit") or not attempt.get("submissionsenabled") or attempt.get("locked")):
        raise MoodleError(422, "Moodle no permite adjuntar archivos en este momento. Tu archivo sigue guardado.")
    try:
        if not known_file:
            draft_id = await mobile.upload_draft(token, document["filename"], document["pdf"])
            current = await last_attempt(mobile, token, assignment_id)
            if has_existing_work(current.get("submission") or {}):
                return "ready", "Moodle cambió mientras preparábamos el envío. Tu archivo sigue guardado y no se sustituyó la entrega."
            await mobile.request(token, "mod_assign_save_submission", assignmentid=assignment_id,
                                 **{"plugindata[files_filemanager]": draft_id})
            attempt = await last_attempt(mobile, token, assignment_id)
            submission = attempt.get("submission") or {}
        if includes_file(submission, document):
            if submission.get("status") == "submitted":
                return "submitted", confirmed
            if submission.get("status") == "draft" and attempt.get("cansubmit"):
                await mobile.request(token, "mod_assign_submit_for_grading", assignmentid=assignment_id,
                                     acceptsubmissionstatement=int(statement is not None))
                receipt = (await last_attempt(mobile, token, assignment_id)).get("submission") or {}
                if includes_file(receipt, document) and receipt.get("status") == "submitted":
                    return "submitted", confirmed
            return "pending", pending
    except MoodleError:
        return "pending", pending
    return "pending", pending
