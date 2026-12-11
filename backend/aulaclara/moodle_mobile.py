import asyncio
from datetime import datetime, timezone
from html.parser import HTMLParser

import httpx
from mcp import Client
from mcp.server import MCPServer
from mcp.types import CallToolResult
from pydantic import BaseModel

from .moodle import MoodleError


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


class TextContent(HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.parts: list[str] = []
        self.hidden = False

    def handle_starttag(self, tag, _attrs):
        if tag in ("script", "style"):
            self.hidden = True
        if tag in ("br", "p", "li", "div", "tr"):
            self.parts.append("\n")

    def handle_endtag(self, tag):
        if tag in ("script", "style"):
            self.hidden = False
        if tag in ("p", "li", "div", "tr"):
            self.parts.append("\n")

    def handle_data(self, content):
        if not self.hidden:
            self.parts.append(content)


def plain_text(raw: str) -> str:
    parser = TextContent()
    parser.feed(raw[:100_000])
    return "\n".join(line.strip() for line in "".join(parser.parts).splitlines() if line.strip())[:9_000]


def date_from_moodle(value: int | None) -> datetime | None:
    return datetime.fromtimestamp(value, timezone.utc) if value else None


def indexed(name: str, values: list[int]) -> dict:
    return {f"{name}[{index}]": value for index, value in enumerate(values)}


class MoodleMobile:
    def __init__(self, url: str):
        self.url = url.rstrip("/")
        self.limit = asyncio.Semaphore(8)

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

    async def instructions(self, token: str, course_id: int, assignment_id: int) -> Instructions:
        data = await self.request(token, "mod_assign_get_assignments", **{"courseids[0]": course_id})
        task = next((task for course in data["courses"] if course["id"] == course_id
                     for task in course["assignments"] if task["id"] == assignment_id and task.get("visible", 1)), None)
        if task is None:
            raise MoodleError(404, "La tarea no está disponible en tu cuenta de Moodle.")
        statement = plain_text(task.get("intro", ""))
        if not statement:
            raise MoodleError(422, "Moodle no mostró una consigna de texto para esta tarea.")
        return Instructions(title=task["name"][:300], statement=statement)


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
    async def get_assignment_instructions(course_id: int, assignment_id: int) -> CallToolResult:
        try:
            data = (await mobile.instructions(token, course_id, assignment_id)).model_dump()
        except MoodleError as error:
            data = {"error": error.message, "status": error.status}
        return CallToolResult(content=[], structured_content=data)

    async with Client(server, mode="legacy", read_timeout_seconds=55) as client:
        result = await client.call_tool(name, arguments)
    data = result.structured_content
    if not isinstance(data, dict):
        raise MoodleError(502, "El conector de Moodle no pudo completar la consulta.")
    if "error" in data:
        raise MoodleError(data["status"], data["error"])
    return data
