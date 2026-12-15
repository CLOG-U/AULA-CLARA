import asyncio
from datetime import datetime, timezone
from hashlib import sha256
from mimetypes import guess_type
from pathlib import PurePosixPath
from urllib.parse import parse_qs, quote, unquote, urlencode, urlsplit, urlunsplit

import httpx
from mcp import Client
from mcp.server import MCPServer
from mcp.types import CallToolResult
from pydantic import BaseModel

from .moodle import MoodleError
from .moodle_documents import (
    MAX_CONTEXT, MAX_DOWNLOAD_BYTES, READABLE_TYPES, archive_contents, document_text, extract_archive_entry, plain_text,
)


def assignment_description(task: dict) -> str:
    sections = (plain_text(task.get(field) or "") for field in ("intro", "activity"))
    return "\n\n".join(dict.fromkeys(filter(None, sections)))


class Identity(BaseModel):
    id: int
    name: str
    username: str
    email: str | None = None


class Course(BaseModel):
    id: int
    name: str


class Assignment(BaseModel):
    id: int
    course_id: int
    title: str
    due_at: datetime | None = None
    status: str = "unknown"


class Snapshot(BaseModel):
    courses: list[Course]
    tasks: list[Assignment]
    incomplete: bool = False


class Instructions(BaseModel):
    title: str
    statement: str


class Attachment(BaseModel):
    id: str
    name: str
    url: str
    size: int | None = None

    def metadata(self) -> dict:
        return self.model_dump(exclude={"url"})


def date_from_moodle(value: int | None) -> datetime | None:
    return datetime.fromtimestamp(value, timezone.utc) if value else None


def indexed(name: str, values: list[int]) -> dict:
    return {f"{name}[{index}]": value for index, value in enumerate(values)}


class MoodleMobile:
    def __init__(self, url: str):
        self.url = url.rstrip("/")
        self.limit = asyncio.Semaphore(8)
        self.document_slots = asyncio.Semaphore(2)

    async def request(self, token: str, function: str, **fields):
        try:
            async with self.limit, httpx.AsyncClient(timeout=12, follow_redirects=False) as client:
                response = await client.post(f"{self.url}/webservice/rest/server.php", data={
                    "wstoken": token, "wsfunction": function, "moodlewsrestformat": "json", **fields,
                })
                response.raise_for_status()
                data = response.json()
        except (httpx.HTTPError, ValueError):
            raise MoodleError(502, "Moodle no respondió a la consulta.") from None
        if isinstance(data, dict) and ("exception" in data or "errorcode" in data):
            if data.get("errorcode") in ("invalidtoken", "accessexception", "requireloginerror"):
                raise MoodleError(403, "Moodle rechazó el acceso. Verifica tu sesión institucional.")
            raise MoodleError(502, "Moodle no pudo completar la consulta solicitada.")
        return data

    async def identity(self, token: str) -> Identity:
        info = await self.request(token, "core_webservice_get_site_info")
        if info["siteurl"].rstrip("/") != self.url:
            raise MoodleError(403, "El acceso corresponde a otra instancia de Moodle.")
        identity = Identity(id=info["userid"], name=info["fullname"], username=info["username"])
        try:
            profile = await self.request(token, "core_user_get_users_by_field", field="id", **{"values[0]": identity.id})
        except MoodleError:
            return identity
        contact = next((row.get("email") for row in profile if row["id"] == identity.id), None)
        if isinstance(contact, str) and "@" in contact and len(contact) <= 254:
            identity.email = contact.strip().casefold()
        return identity

    async def snapshot(self, token: str, user_id: int) -> Snapshot:
        enrolled = await self.request(token, "core_enrol_get_users_courses", userid=user_id, returnusercount=0)
        courses = [Course(id=row["id"], name=row["fullname"]) for row in enrolled if row.get("visible", 1)]
        if not courses:
            return Snapshot(courses=[], tasks=[])
        data = await self.request(token, "mod_assign_get_assignments", **indexed("courseids", [c.id for c in courses]))
        approved = {course.id for course in courses}
        rows = [
            (course["id"], task) for course in data["courses"] if course["id"] in approved
            for task in course["assignments"] if task.get("visible", 1)
        ]
        tasks = [Assignment(id=task["id"], course_id=course_id, title=task["name"],
                            due_at=date_from_moodle(task.get("duedate"))) for course_id, task in rows]

        async def submission(task: Assignment, online: bool):
            if not online:
                task.status = "untracked"
                return
            try:
                result = await self.request(token, "mod_assign_get_submission_status", assignid=task.id)
            except MoodleError:
                return
            attempt = result.get("lastattempt")
            if attempt is None:
                return
            submissions = (attempt.get("submission") or {}, attempt.get("teamsubmission") or {})
            statuses = {item.get("status") for item in submissions}
            extension = date_from_moodle(attempt.get("extensionduedate"))
            if extension is not None:
                task.due_at = extension
            if "submitted" in statuses or attempt.get("graded") or result.get("feedback", {}).get("grade"):
                task.status = "submitted"
            elif "draft" in statuses:
                task.status = "draft"
            else:
                task.status = "pending"

        checks = [asyncio.create_task(submission(task, not raw.get("nosubmissions", 0)))
                  for task, (_, raw) in zip(tasks, rows, strict=True)]
        if checks:
            _, pending = await asyncio.wait(checks, timeout=22)
            for job in pending:
                job.cancel()
            await asyncio.gather(*checks, return_exceptions=True)
        return Snapshot(courses=courses, tasks=tasks,
                        incomplete=bool(data.get("warnings")) or any(task.status == "unknown" for task in tasks))

    async def assignment(self, token: str, course_id: int, assignment_id: int) -> dict:
        data = await self.request(token, "mod_assign_get_assignments", **{"courseids[0]": course_id})
        task = next((task for course in data["courses"] if course["id"] == course_id
                     for task in course["assignments"] if task["id"] == assignment_id and task.get("visible", 1)), None)
        if task is None:
            raise MoodleError(404, "La tarea no está disponible en tu cuenta de Moodle.")
        return task

    def attachment_url(self, raw_url: str) -> str | None:
        site = urlsplit(self.url)
        try:
            source = urlsplit(raw_url)
        except ValueError:
            return None
        if ((source.scheme, source.netloc) != (site.scheme, site.netloc) or source.fragment
                or source.scheme != "https"):
            return None
        for base in (f"{site.path}/webservice/pluginfile.php", f"{site.path}/pluginfile.php"):
            if source.path.startswith(base + "/"):
                file_path = unquote(source.path[len(base):])
            elif source.path == base:
                queries = parse_qs(source.query, max_num_fields=20)
                file_path = queries.get("file", [""])[0]
            else:
                continue
            parts = file_path.split("/")
            if (len(parts) < 5 or parts[0] != "" or not parts[1].isascii() or not parts[1].isdigit()
                    or parts[2] != "mod_assign" or parts[3] not in {"intro", "introattachment", "activityattachment"}
                    or any(not part or part in {".", ".."} or "\\" in part
                           or any(not char.isprintable() for char in part) for part in parts[1:])):
                return None
            path = f"{site.path}/webservice/pluginfile.php"
            if source.path == base:
                return urlunsplit((site.scheme, site.netloc, path, urlencode({"file": file_path}), ""))
            return urlunsplit((site.scheme, site.netloc, path + quote(file_path, safe="/"), "", ""))
        return None

    def attachments(self, task: dict) -> list[Attachment]:
        files = {}
        for area in ("introattachments", "activityattachments", "introfiles"):
            for row in task.get(area) or []:
                raw_url = row.get("fileurl")
                filename = row.get("filename")
                if not isinstance(raw_url, str) or not isinstance(filename, str):
                    continue
                try:
                    url = self.attachment_url(raw_url)
                except ValueError:
                    continue
                name = filename.replace("\\", "/").rsplit("/", 1)[-1]
                if not url or not name or not all(char.isprintable() for char in name):
                    continue
                identifier = sha256(url.encode()).hexdigest()[:32]
                size = row.get("filesize")
                files[identifier] = Attachment(id=identifier, name=name[:240], url=url,
                                               size=size if type(size) is int and size >= 0 else None)
        return list(files.values())

    async def assignment_materials(self, token: str, course_id: int, assignment_id: int) -> dict:
        task = await self.assignment(token, course_id, assignment_id)
        module = task.get("cmid")
        return {"description": assignment_description(task)[:MAX_CONTEXT],
                "attachments": [file.metadata() for file in self.attachments(task)],
                "moodle_url": f"{self.url}/mod/assign/view.php?id={module}" if type(module) is int and module > 0 else None}

    async def download(self, token: str, attachment: Attachment, *, max_bytes: int = MAX_DOWNLOAD_BYTES) -> bytes:
        if attachment.size is not None and attachment.size > max_bytes:
            raise MoodleError(413, f"El archivo supera {max_bytes // (1024 * 1024)} MB. Descárgalo desde Moodle.")
        try:
            async with self.limit, asyncio.timeout(14), httpx.AsyncClient(timeout=10, follow_redirects=False) as client:
                url = httpx.URL(attachment.url).copy_merge_params({"token": token})
                async with client.stream("GET", url) as response:
                    if response.status_code in (401, 403):
                        raise MoodleError(403, "Moodle no autorizó la descarga de este archivo.")
                    response.raise_for_status()
                    data = bytearray()
                    async for chunk in response.aiter_bytes(chunk_size=65_536):
                        if len(data) + len(chunk) > max_bytes:
                            raise MoodleError(413, f"El archivo supera {max_bytes // (1024 * 1024)} MB. Descárgalo desde Moodle.")
                        data.extend(chunk)
                    html = response.headers.get("content-type", "").startswith("text/html")
                    if ((attachment.size is not None and len(data) != attachment.size)
                            or (html and PurePosixPath(attachment.name).suffix.casefold() not in {".htm", ".html"})):
                        raise MoodleError(502, "Moodle no devolvió el archivo esperado.")
                    return bytes(data)
        except (httpx.HTTPError, TimeoutError):
            raise MoodleError(502, "Moodle no entregó el archivo solicitado.") from None

    async def assignment_file(self, token: str, course_id: int, assignment_id: int, identifier: str) -> tuple[Attachment, bytes]:
        task = await self.assignment(token, course_id, assignment_id)
        attachment = next((file for file in self.attachments(task) if file.id == identifier), None)
        if attachment is None:
            raise MoodleError(404, "El archivo no está disponible para esta tarea.")
        return attachment, await self.download(token, attachment)

    async def upload_draft(self, token: str, filename: str, content: bytes) -> int:
        try:
            async with self.limit, httpx.AsyncClient(timeout=18, follow_redirects=False) as client:
                response = await client.post(f"{self.url}/webservice/upload.php", data={"token": token},
                                             files={"file": (filename, content, guess_type(filename)[0] or "application/octet-stream")})
                response.raise_for_status()
                data = response.json()
            if isinstance(data, list) and len(data) == 1 and isinstance(data[0], dict):
                result = data[0]
                if (not result.get("error") and result.get("filename") == filename and result.get("filearea") == "draft"
                        and type(result.get("itemid")) is int and result["itemid"] > 0):
                    return result["itemid"]
        except (httpx.HTTPError, ValueError):
            pass
        raise MoodleError(502, "Moodle no confirmó la carga del archivo.")

    async def archive_preview(self, data: bytes) -> list[dict[str, str]]:
        async with self.document_slots:
            return await asyncio.to_thread(archive_contents, data, preview=True)

    async def archive_entry(self, data: bytes, identifier: str) -> tuple[str, bytes]:
        async with self.document_slots:
            return await asyncio.to_thread(extract_archive_entry, data, identifier)

    async def instructions(self, token: str, course_id: int, assignment_id: int, allow_title_only: bool = False) -> Instructions:
        task = await self.assignment(token, course_id, assignment_id)
        description = assignment_description(task)
        files = self.attachments(task)
        supported = [file for file in files if PurePosixPath(file.name).suffix.casefold() in READABLE_TYPES | {".zip"}]
        excerpts = []
        file_error = None
        budget = MAX_CONTEXT - min(len(description), MAX_CONTEXT // 2 if supported else MAX_CONTEXT)
        for file in supported[:3]:
            if budget <= 0:
                break
            try:
                data = await self.download(token, file)
                async with self.document_slots:
                    if file.name.casefold().endswith(".zip"):
                        contents = await asyncio.to_thread(archive_contents, data)
                    else:
                        text = await asyncio.to_thread(document_text, data, file.name)
                        contents = [{"name": file.name, "excerpt": text}] if text else []
            except MoodleError as error:
                file_error = error
                continue
            for member in contents:
                excerpt = f"Archivo {file.name} · {member['name']}\n{member['excerpt']}"
                excerpts.append(excerpt[:budget])
                budget -= len(excerpt) + 2
                if budget <= 0:
                    break
        if excerpts:
            description = "\n\n".join([description[:MAX_CONTEXT // 2], *excerpts]).strip()[:MAX_CONTEXT]
        if not description and not allow_title_only:
            if file_error is not None:
                raise file_error
            if files:
                raise MoodleError(422, "El tutor no encontró texto legible en los archivos de Moodle. Puedes descargarlos desde la tarea.")
            raise MoodleError(422, "Moodle no mostró una consigna ni archivos para esta tarea.")
        return Instructions(title=task["name"][:300], statement=description[:MAX_CONTEXT])


async def mobile_tool(mobile: MoodleMobile, token: str, name: str, arguments: dict) -> dict:
    """Publish the verified student's Moodle operations to an in-process MCP client."""
    server = MCPServer("aulaclara-moodle")

    @server.tool()
    async def list_course_assignments(user_id: int) -> CallToolResult:
        try:
            data = (await mobile.snapshot(token, user_id)).model_dump(mode="json")
        except MoodleError as error:
            data = {"error": error.message, "status": error.status}
        return CallToolResult(content=[], structured_content=data)

    @server.tool()
    async def get_assignment_instructions(course_id: int, assignment_id: int, allow_title_only: bool = False) -> CallToolResult:
        try:
            data = (await mobile.instructions(token, course_id, assignment_id, allow_title_only)).model_dump()
        except MoodleError as error:
            data = {"error": error.message, "status": error.status}
        return CallToolResult(content=[], structured_content=data)

    @server.tool()
    async def get_assignment_materials(course_id: int, assignment_id: int) -> CallToolResult:
        try:
            data = await mobile.assignment_materials(token, course_id, assignment_id)
        except MoodleError as error:
            data = {"error": error.message, "status": error.status}
        return CallToolResult(content=[], structured_content=data)

    async with Client(server, mode="legacy", read_timeout_seconds=65) as client:
        result = await client.call_tool(name, arguments)
    data = result.structured_content
    if not isinstance(data, dict):
        raise MoodleError(502, "El conector de Moodle no pudo completar la consulta.")
    if "error" in data:
        raise MoodleError(data["status"], data["error"])
    return data
