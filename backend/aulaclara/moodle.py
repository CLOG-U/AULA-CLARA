import asyncio
import os
import sys
from datetime import datetime
from pathlib import Path
from tempfile import TemporaryDirectory
from zoneinfo import ZoneInfo

from mcp import ClientSession, StdioServerParameters
from mcp.client.stdio import stdio_client
from pydantic import BaseModel, Field, SecretStr

TASK_LIMIT = 3


class MoodleCredentials(BaseModel):
    username: str = Field(min_length=1, max_length=254, pattern=r"\S")
    password: SecretStr = Field(min_length=1, max_length=256)


class MoodleTask(BaseModel):
    assignment_id: int = Field(gt=0)
    title: str
    course: str
    due_at: datetime | None


class TaskPreview(BaseModel):
    tasks: list[MoodleTask] = Field(max_length=TASK_LIMIT)
    limit: int = TASK_LIMIT
    incomplete: bool
    has_more: bool


class MoodleError(Exception):
    def __init__(self, status: int, message: str):
        super().__init__(message)
        self.status = status
        self.message = message


class Moodle:
    def __init__(self, url: str, timezone: str):
        self.url = url.rstrip("/")
        self.timezone = ZoneInfo(timezone)
        self.browser_slot = asyncio.Semaphore(1)

    async def preview(self, credentials: MoodleCredentials) -> TaskPreview:
        try:
            await asyncio.wait_for(self.browser_slot.acquire(), timeout=1)
        except TimeoutError:
            raise MoodleError(503, "Hay otra consulta a Moodle en curso. Inténtalo en un momento.") from None
        try:
            async with asyncio.timeout(110):
                payload = await self.list_tasks(credentials)
        except TimeoutError:
            raise MoodleError(504, "Moodle tardó demasiado en responder.") from None
        except Exception:
            raise MoodleError(502, "El conector de Moodle no está disponible en este momento.") from None
        finally:
            self.browser_slot.release()

        if "error_code" in payload:
            if payload["error_code"] == "authentication_failed":
                raise MoodleError(422, "Moodle no aceptó el usuario o la contraseña.")
            message = str(payload.get("message", payload.get("error", "")))
            if "verificación adicional" in message:
                raise MoodleError(422, "Microsoft requiere una verificación adicional para esta cuenta de Moodle.")
            raise MoodleError(502, "No se pudo consultar Moodle. Inténtalo más tarde.")

        tasks = []
        seen = set()
        for row in payload.get("assignments", ()):
            if len(tasks) == TASK_LIMIT:
                break
            identifier = row.get("assignment_id")
            if type(identifier) is not int or identifier <= 0 or identifier in seen:
                continue
            seen.add(identifier)
            deadline = datetime.fromisoformat(row["due_at"]) if row.get("due_at") else None
            if deadline is not None and deadline.tzinfo is None:
                deadline = deadline.replace(tzinfo=self.timezone)
            tasks.append(MoodleTask(assignment_id=identifier, title=row["title"], course=row["course"], due_at=deadline))
        return TaskPreview(tasks=tasks, incomplete=bool(payload.get("incomplete")),
                           has_more=bool(payload.get("has_more")) or len(payload.get("assignments", ())) > TASK_LIMIT)

    async def list_tasks(self, credentials: MoodleCredentials) -> dict:
        with TemporaryDirectory(prefix="aula-clara-moodle-") as folder:
            # Keep the API's database URL out of the child environment.
            env = {key: os.environ[key] for key in ("PLAYWRIGHT_BROWSERS_PATH", "SSL_CERT_FILE") if key in os.environ}
            env.update({
                "XDG_CONFIG_HOME": folder,
                "XDG_CACHE_HOME": folder,
                "MOODLE_URL": self.url,
                "MOODLE_USERNAME": credentials.username.strip(),
                "MOODLE_PASSWORD": credentials.password.get_secret_value(),
                "MOODLE_SESSION_CACHE": "false",
                "SENTRY_DSN": "",
                "TZ": self.timezone.key,
            })
            server = StdioServerParameters(command=sys.executable, cwd=folder, env=env, args=[
                "-m", "moodle_tasks.server", "--env-file", str(Path(folder) / "credentials.env"),
            ])
            with open(os.devnull, "w") as stderr:
                async with stdio_client(server, errlog=stderr) as (reader, writer), ClientSession(reader, writer) as client:
                    await client.initialize()
                    result = await client.call_tool("list_assignments", {
                        "mode": "upcoming", "only_pending": True, "limit": TASK_LIMIT,
                    })
            if not isinstance(getattr(result, "structured_content", None), dict):
                raise ValueError("Missing structured Moodle result")
            return result.structured_content
