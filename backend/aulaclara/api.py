import asyncio
import os
import re
from contextlib import asynccontextmanager
from time import monotonic
from typing import Annotated

from fastapi import Depends, FastAPI, HTTPException, Request, Response
from fastapi.concurrency import run_in_threadpool
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from pydantic import BaseModel, EmailStr, Field, SecretStr
from sqlalchemy import text

from .accounts import Accounts, metadata
from .moodle import Moodle, MoodleCredentials, MoodleError, TaskPreview
from .openai_access import DEFAULT_MODEL, check_model_access

TOKEN_PATTERN = re.compile(r"[A-Za-z0-9_-]{43}")


class Login(BaseModel):
    email: Annotated[EmailStr, Field(max_length=254)]
    password: SecretStr = Field(min_length=1, max_length=128)


class Registration(Login):
    password: SecretStr = Field(min_length=12, max_length=128)


class AuthSession(BaseModel):
    token: str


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


def create_app(database_url: str, moodle: Moodle, *, openai_api_key: str = "", openai_model: str = DEFAULT_MODEL) -> FastAPI:
    accounts = Accounts(database_url)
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

    return app


def render_app() -> FastAPI:
    return create_app(
        os.environ["DATABASE_URL"],
        Moodle(os.environ["MOODLE_URL"], os.environ.get("MOODLE_TIMEZONE", "America/Guayaquil")),
        openai_api_key=os.environ.get("AI_API_KEY", "").strip(),
        openai_model=os.environ.get("AI_MODEL", "").strip() or DEFAULT_MODEL,
    )
