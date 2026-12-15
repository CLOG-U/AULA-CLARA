import asyncio
import os
import re
from contextlib import asynccontextmanager
from time import monotonic
from typing import Annotated, Literal
from urllib.parse import quote

from fastapi import Depends, FastAPI, HTTPException, Path, Query, Request, Response
from fastapi.concurrency import run_in_threadpool
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from pydantic import BaseModel, ConfigDict, EmailStr, Field, SecretStr
from sqlalchemy import text

from .accounts import Accounts, metadata
from .institutional import InstitutionalAccounts
from .moodle import Moodle, MoodleCredentials, MoodleError, TaskPreview
from .moodle_delivery import check_file_submission, declaration, deliver_file
from .moodle_mobile import Instructions, MoodleMobile, mobile_tool
from .moodle_quiz import MoodleQuizzes
from .openai_access import DEFAULT_MODEL, check_model_access
from .quiz_routes import quiz_router
from .tutor import Tutor, TutorUnavailable
from .tutor_chat import ChatTask, TutorChat
from .tutor_documents import TutorDocuments, file_type, public_document
from .tutor_references import TutorReferences, reference_name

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


class AcademicProfile(BaseModel):
    model_config = ConfigDict(str_strip_whitespace=True)

    studies: str = Field(min_length=2, max_length=120)
    typical_work: str = Field(min_length=2, max_length=300)


class TutorMessage(BaseModel):
    course_id: int = Field(gt=0)
    mode: Literal["orientar", "borrador", "generar"]
    prompt: str = Field(default="", max_length=4_000)
    academic_profile: AcademicProfile | None = None
    output_format: Literal["pdf", "docx", "pptx", "xlsx", "solicitado"] = "pdf"


class DeliveryConfirmation(BaseModel):
    statement_digest: str | None = Field(default=None, pattern=r"^[a-f0-9]{64}$")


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
    documents = TutorDocuments(accounts)
    chat = TutorChat(accounts, documents)
    references = TutorReferences(accounts)
    mobile = mobile_api or MoodleMobile(moodle.url)
    quizzes = MoodleQuizzes(mobile)
    tutor = tutor_api or Tutor(openai_api_key, openai_model)
    rate_limit = RateLimit()
    password_slots = asyncio.Semaphore(3)
    reference_slots = asyncio.Semaphore(2)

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

    def ai_available() -> bool:
        return bool(tutor.key) and (tutor_api is not None or app.state.openai_access not in {
            "missing_key", "invalid_key", "access_denied", "model_unavailable",
        })

    app.include_router(quiz_router(quizzes, chat, tutor, institutional_session, ai_available))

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
        activities, incomplete_quizzes = await quizzes.list_for(credential, [course["id"] for course in data["courses"]])
        quota = await run_in_threadpool(institutional.tutor_status, owner)
        return {**data, "remaining": quota["remaining"], "quizzes": activities, "incomplete_quizzes": incomplete_quizzes}

    @app.get("/v2/tutor/{assignment_id}")
    async def tutor_status(assignment_id: PositiveId, course_id: int | None = None, flexible: bool = False,
                           session=Depends(institutional_session)):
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
        files = await run_in_threadpool(references.for_task, owner, course_id, assignment_id)
        document = await run_in_threadpool(documents.latest, owner, course_id, assignment_id, not flexible)
        history = await run_in_threadpool(chat.page, ChatTask(owner, course_id, assignment_id)) if flexible else None
        return {**quota, **data, "references": files, "document": document, "history": history}

    @app.get("/v2/tutor/{assignment_id}/history")
    def tutor_history(assignment_id: PositiveId, course_id: Annotated[int, Query(gt=0)],
                      before: Annotated[int | None, Query(gt=0)] = None, session=Depends(institutional_session)):
        return chat.page(ChatTask(session[0], course_id, assignment_id), before)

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
        if not ai_available():
            raise HTTPException(503, "El tutor todavía no está disponible.")
        scope = ChatTask(owner, body.course_id, assignment_id)
        request = None
        try:
            request = await run_in_threadpool(chat.begin, scope)
            data = await mobile_tool(mobile, credential, "get_assignment_instructions", {
                "course_id": body.course_id, "assignment_id": assignment_id, "allow_title_only": body.mode == "generar",
            })
            task = Instructions.model_validate(data)
            examples = await run_in_threadpool(references.context, owner, body.course_id, assignment_id)
            student = (await mobile.identity(credential)).name if body.mode == "generar" else None
            prompt = body.prompt.strip()
            answer = await tutor.answer(task, body.mode, prompt, request.previous, history=request.context,
                                        references=examples, student_name=student, output_format=body.output_format,
                                        academic_profile=body.academic_profile.model_dump() if body.academic_profile else None)
            default_prompt = {"orientar": "Explícame la tarea.", "borrador": "Prepara un borrador.",
                              "generar": "Genera la entrega según la consigna."}[body.mode]
            turns, document = await run_in_threadpool(chat.record, scope, request, prompt or default_prompt,
                                                       body.mode, task.title, answer)
            request = None
        except MoodleError as error:
            raise moodle_http_error(error) from None
        except TutorUnavailable as error:
            raise HTTPException(502, str(error)) from None
        finally:
            if request is not None:
                await run_in_threadpool(chat.release, scope, request)
        quota = await run_in_threadpool(institutional.tutor_status, owner, assignment_id)
        return {**quota, "accepted": bool(answer), "document": document, "turns": turns, "answer": turns[-1]["answer"]}

    @app.post("/v2/moodle/courses/{course_id}/assignments/{assignment_id}/references", status_code=201)
    async def add_reference(course_id: PositiveId, assignment_id: PositiveId, request: Request,
                            session=Depends(institutional_session)):
        owner, credential, _ = session
        try:
            name, limit = reference_name(request.headers.get("X-Reference-Name", ""))
            await mobile.assignment(credential, course_id, assignment_id)
            async with asyncio.timeout(45), reference_slots:
                data = bytearray()
                async for chunk in request.stream():
                    if len(data) + len(chunk) > limit:
                        raise MoodleError(413, f"El archivo supera {limit // (1024 * 1024)} MB.")
                    data.extend(chunk)
                return await run_in_threadpool(references.add, owner, course_id, assignment_id, name, bytes(data))
        except MoodleError as error:
            raise moodle_http_error(error) from None
        except TimeoutError:
            raise HTTPException(408, "La carga tardó demasiado. Puedes volver a intentarla.") from None

    @app.delete("/v2/moodle/courses/{course_id}/assignments/{assignment_id}/references/{reference_id}", status_code=204)
    def remove_reference(course_id: PositiveId, assignment_id: PositiveId, reference_id: AttachmentId,
                         session=Depends(institutional_session)):
        references.remove(session[0], course_id, assignment_id, reference_id)
        return Response(status_code=204)

    document_route = "/v2/moodle/courses/{course_id}/assignments/{assignment_id}/documents/{document_id}"

    @app.get(document_route)
    def document_details(course_id: PositiveId, assignment_id: PositiveId, document_id: AttachmentId,
                         session=Depends(institutional_session)):
        try:
            return public_document(documents.get(session[0], course_id, assignment_id, document_id))
        except MoodleError as error:
            raise moodle_http_error(error) from None

    @app.get(document_route + "/file")
    @app.get(document_route + "/pdf")
    def document_file(course_id: PositiveId, assignment_id: PositiveId, document_id: AttachmentId,
                      request: Request, session=Depends(institutional_session)):
        try:
            document = documents.get(session[0], course_id, assignment_id, document_id)
        except MoodleError as error:
            raise moodle_http_error(error) from None
        media_type = file_type(document["filename"])
        if request.url.path.endswith("/pdf") and media_type != "application/pdf":
            raise HTTPException(415, "Esta entrega está disponible en otro formato.")
        response = attachment_response(document["filename"], document["pdf"])
        response.headers["Content-Type"] = media_type
        return response

    @app.get(document_route + "/requirements")
    async def delivery_requirements(course_id: PositiveId, assignment_id: PositiveId, document_id: AttachmentId,
                                    session=Depends(institutional_session)):
        try:
            document = await run_in_threadpool(documents.get, session[0], course_id, assignment_id, document_id)
            task = await mobile.assignment(session[1], course_id, assignment_id)
            check_file_submission(task, len(document["pdf"]), document["filename"])
            return {"declaration": declaration(task)}
        except MoodleError as error:
            raise moodle_http_error(error) from None

    @app.post(document_route + "/submit")
    async def submit_document(course_id: PositiveId, assignment_id: PositiveId, document_id: AttachmentId,
                              body: DeliveryConfirmation, session=Depends(institutional_session)):
        try:
            document = await run_in_threadpool(documents.claim, session[0], course_id, assignment_id, document_id)
        except MoodleError as error:
            raise moodle_http_error(error) from None
        if document["status"] == "submitted":
            return public_document(document)
        try:
            status, notice = await deliver_file(mobile, session[1], course_id, assignment_id, document, body.statement_digest)
        except MoodleError as error:
            status = "pending" if document["previous_status"] in {"pending", "sending"} else "ready"
            notice = error.message
        return await run_in_threadpool(documents.finish, document_id, document["lease"], status, notice)

    return app


def render_app() -> FastAPI:
    return create_app(
        os.environ["DATABASE_URL"],
        Moodle(os.environ["MOODLE_URL"], os.environ.get("MOODLE_TIMEZONE", "America/Guayaquil")),
        openai_api_key=os.environ.get("AI_API_KEY", "").strip(),
        openai_model=os.environ.get("AI_MODEL", "").strip() or DEFAULT_MODEL,
    )
