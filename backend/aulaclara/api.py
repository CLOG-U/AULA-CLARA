import asyncio
import os
import re
from contextlib import asynccontextmanager
from time import monotonic
from typing import Annotated, Literal
from urllib.parse import quote

from fastapi import Depends, FastAPI, HTTPException, Path, Request, Response
from fastapi.concurrency import run_in_threadpool
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from pydantic import BaseModel, EmailStr, Field, SecretStr
from sqlalchemy import text

from .accounts import Accounts, metadata
from .institutional import InstitutionalAccounts
from .moodle import Moodle, MoodleCredentials, MoodleError, TaskPreview
from .moodle_mobile import Instructions, MoodleMobile, mobile_tool
from .openai_access import DEFAULT_MODEL, check_model_access
from .tutor import Tutor, TutorUnavailable

TOKEN_PATTERN = re.compile(r"[A-Za-z0-9_-]{43}")


class Login(BaseModel):
    email: Annotated[EmailStr, Field(max_length=254)]
    password: SecretStr = Field(min_length=1, max_length=128)


class Registration(Login):
    password: SecretStr = Field(min_length=12, max_length=128)


class AuthSession(BaseModel):
    token: str


class InstitutionalCallback(BaseModel):
    passport: str = Field(pattern=r"^[A-Za-z0-9_-]{43}$")
    result: SecretStr = Field(min_length=1, max_length=512)


class TutorMessage(BaseModel):
    course_id: int = Field(gt=0)
    mode: Literal["orientar", "borrador"]
    prompt: str = Field(default="", max_length=600)


PositiveId = Annotated[int, Path(gt=0)]
AttachmentId = Annotated[str, Path(pattern=r"^[a-f0-9]{32}$")]


def attachment_response(name: str, data: bytes) -> Response:
    return Response(data, media_type="application/octet-stream", headers={
        "Content-Disposition": "attachment; filename*=UTF-8''" + quote(name, safe=""),
        "X-Content-Type-Options": "nosniff",
    })


class RateLimit:
    def __init__(self):
        self.window = 0
        self.counts: dict[tuple[str, str], int] = {}

    def check(self, action: str, identifier: str, maximum: int):
        window = int(monotonic() / 60)
        if window != self.window:
            self.window = window
            self.counts.clear()
        key = (action, identifier)
        count = self.counts.get(key, 0)
        if count >= maximum or (not count and len(self.counts) >= 4096):
            raise HTTPException(429, "Demasiados intentos. Inténtalo en un minuto.")
        self.counts[key] = count + 1


def create_app(database_url: str, moodle: Moodle, *, openai_api_key: str = "", openai_model: str = DEFAULT_MODEL,
               mobile_api: MoodleMobile | None = None, tutor_api: Tutor | None = None) -> FastAPI:
    accounts = Accounts(database_url)
    institutional = InstitutionalAccounts(accounts, moodle.url)
    mobile = mobile_api or MoodleMobile(moodle.url)
    tutor = tutor_api or Tutor(openai_api_key, openai_model)
    rate_limit = RateLimit()
    password_slots = asyncio.Semaphore(3)

    @asynccontextmanager
    async def lifespan(app):
        await run_in_threadpool(metadata.create_all, accounts.engine)
        try:
            app.state.openai_access = await run_in_threadpool(check_model_access, openai_api_key, openai_model)
            yield
        finally:
            await run_in_threadpool(accounts.engine.dispose)

    app = FastAPI(lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)

    @app.middleware("http")
    async def prevent_caching(request: Request, call_next):
        response = await call_next(request)
        response.headers["Cache-Control"] = "no-store"
        return response

    @app.exception_handler(RequestValidationError)
    async def validation_error(_request, _error):
        # FastAPI's default validation response includes the rejected input.
        return JSONResponse(status_code=422, content={"detail": "Revisa los datos ingresados."})

    async def authenticate(request: Request, body: Login, register: bool) -> AuthSession:
        email = body.email.casefold()
        address = request.client.host if request.client else "unknown"
        rate_limit.check("auth-ip", address, 60)
        rate_limit.check("auth-email", email, 8)
        try:
            await asyncio.wait_for(password_slots.acquire(), timeout=1)
        except TimeoutError:
            raise HTTPException(503, "El servidor está ocupado. Inténtalo en un momento.") from None
        try:
            operation = accounts.register if register else accounts.login
            token = await run_in_threadpool(operation, email, body.password.get_secret_value())
        finally:
            password_slots.release()
        if token is None:
            if register:
                raise HTTPException(409, "Ya existe una cuenta de integración con ese correo.")
            raise HTTPException(401, "Correo o contraseña incorrectos.")
        return AuthSession(token=token)

    def active_session(request: Request) -> tuple[str, str]:
        scheme, _, token = request.headers.get("Authorization", "").partition(" ")
        if scheme.lower() != "bearer" or not TOKEN_PATTERN.fullmatch(token):
            raise HTTPException(401, "Inicia sesión en Aula Clara.")
        owner = accounts.session_owner(token)
        if owner is None:
            raise HTTPException(401, "Tu sesión de integración terminó. Vuelve a iniciar sesión.")
        return owner, token

    def institutional_session(request: Request) -> tuple[str, str, int]:
        owner, session = active_session(request)
        credential = request.headers.get("X-Moodle-Token", "")
        user = institutional.moodle_user(session, credential)
        if user is None:
            raise HTTPException(401, "Inicia sesión con tu cuenta institucional.")
        return owner, credential, user

    def moodle_http_error(error: MoodleError) -> HTTPException:
        return HTTPException(error.status, error.message)

    @app.get("/health")
    def health():
        with accounts.engine.connect() as connection:
            connection.execute(text("SELECT 1"))
        return {"status": "ok"}

    @app.get("/health/ai")
    def ai_health():
        return {"model": openai_model, "status": app.state.openai_access}

    @app.post("/v1/auth/register", status_code=201)
    async def register(body: Registration, request: Request) -> AuthSession:
        return await authenticate(request, body, register=True)

    @app.post("/v1/auth/login")
    async def login(body: Login, request: Request) -> AuthSession:
        return await authenticate(request, body, register=False)

    @app.post("/v1/auth/logout", status_code=204)
    def logout(session: tuple[str, str] = Depends(active_session)):
        accounts.revoke(session[1])
        return Response(status_code=204)

    @app.post("/v1/moodle/tasks")
    async def moodle_tasks(body: MoodleCredentials, session: tuple[str, str] = Depends(active_session)) -> TaskPreview:
        rate_limit.check("moodle-account", session[0], 5)
        try:
            return await moodle.preview(body)
        except MoodleError as error:
            raise HTTPException(error.status, error.message) from None

    @app.post("/v2/auth/moodle/start")
    async def start_institutional(request: Request):
        rate_limit.check("sso-start", request.client.host if request.client else "unknown", 60)
        return await run_in_threadpool(institutional.start)

    @app.post("/v2/auth/moodle/finish")
    async def finish_institutional(body: InstitutionalCallback, request: Request):
        rate_limit.check("sso-finish", request.client.host if request.client else "unknown", 60)
        try:
            credential = await run_in_threadpool(institutional.consume_callback, body.passport,
                                                 body.result.get_secret_value())
            identity = await mobile.identity(credential)
            return await run_in_threadpool(institutional.sign_in, identity, credential)
        except MoodleError as error:
            raise moodle_http_error(error) from None

    @app.get("/v2/moodle/snapshot")
    async def snapshot(session=Depends(institutional_session)):
        owner, credential, user = session
        rate_limit.check("mobile-sync", owner, 5)
        try:
            data = await mobile_tool(mobile, credential, "list_course_assignments", {"user_id": user})
        except MoodleError as error:
            raise moodle_http_error(error) from None
        quota = await run_in_threadpool(institutional.tutor_status, owner)
        return {**data, "remaining": quota["remaining"]}

    @app.get("/v2/tutor/{assignment_id}")
    async def tutor_status(assignment_id: PositiveId, course_id: int | None = None, session=Depends(institutional_session)):
        owner, credential, _ = session
        quota = await run_in_threadpool(institutional.tutor_status, owner, assignment_id)
        if course_id is None:
            return quota
        try:
            data = await mobile_tool(mobile, credential, "get_assignment_materials", {
                "course_id": course_id, "assignment_id": assignment_id,
            })
        except MoodleError as error:
            raise moodle_http_error(error) from None
        return {**quota, **data}

    @app.get("/v2/moodle/courses/{course_id}/assignments/{assignment_id}/attachments/{attachment_id}")
    async def assignment_file(course_id: PositiveId, assignment_id: PositiveId, attachment_id: AttachmentId,
                              session=Depends(institutional_session)):
        try:
            attachment, data = await mobile.assignment_file(session[1], course_id, assignment_id, attachment_id)
        except MoodleError as error:
            raise moodle_http_error(error) from None
        return attachment_response(attachment.name, data)

    @app.get("/v2/moodle/courses/{course_id}/assignments/{assignment_id}/attachments/{attachment_id}/contents")
    async def assignment_archive(course_id: PositiveId, assignment_id: PositiveId, attachment_id: AttachmentId,
                                 session=Depends(institutional_session)):
        try:
            attachment, data = await mobile.assignment_file(session[1], course_id, assignment_id, attachment_id)
            if not attachment.name.casefold().endswith(".zip"):
                raise MoodleError(422, "La vista de contenido está disponible para archivos ZIP.")
            return {"entries": await mobile.archive_preview(data)}
        except MoodleError as error:
            raise moodle_http_error(error) from None

    @app.get("/v2/moodle/courses/{course_id}/assignments/{assignment_id}/attachments/{attachment_id}/contents/{entry_id}")
    async def assignment_archive_entry(course_id: PositiveId, assignment_id: PositiveId, attachment_id: AttachmentId,
                                       entry_id: AttachmentId, session=Depends(institutional_session)):
        try:
            attachment, data = await mobile.assignment_file(session[1], course_id, assignment_id, attachment_id)
            if not attachment.name.casefold().endswith(".zip"):
                raise MoodleError(422, "Solo se pueden extraer archivos de un ZIP de Moodle.")
            name, contents = await mobile.archive_entry(data, entry_id)
        except MoodleError as error:
            raise moodle_http_error(error) from None
        return attachment_response(name, contents)

    @app.post("/v2/tutor/{assignment_id}")
    async def tutor_answer(assignment_id: PositiveId, body: TutorMessage, session=Depends(institutional_session)):
        owner, credential, _ = session
        if not tutor.key or (tutor_api is None and app.state.openai_access in
                             {"missing_key", "invalid_key", "access_denied", "model_unavailable"}):
            raise HTTPException(503, "El tutor todavía no está disponible.")
        try:
            data = await mobile_tool(mobile, credential, "get_assignment_instructions", {
                "course_id": body.course_id, "assignment_id": assignment_id,
            })
            task = Instructions.model_validate(data)
            previous = await run_in_threadpool(institutional.reserve_tutor_task, owner, assignment_id)
            answer = await tutor.answer(task, body.mode, body.prompt.strip(), previous)
        except MoodleError as error:
            raise moodle_http_error(error) from None
        except TutorUnavailable:
            raise HTTPException(502, "El proveedor de IA no pudo completar el mensaje.") from None
        if answer:
            await run_in_threadpool(institutional.save_answer, owner, assignment_id, answer)
        quota = await run_in_threadpool(institutional.tutor_status, owner, assignment_id)
        return {**quota, "accepted": bool(answer),
                "answer": answer or "Puedo ayudarte con la consigna de esta tarea de Moodle."}

    return app


def render_app() -> FastAPI:
    return create_app(
        os.environ["DATABASE_URL"],
        Moodle(os.environ["MOODLE_URL"], os.environ.get("MOODLE_TIMEZONE", "America/Guayaquil")),
        openai_api_key=os.environ.get("AI_API_KEY", "").strip(),
        openai_model=os.environ.get("AI_MODEL", "").strip() or DEFAULT_MODEL,
    )
