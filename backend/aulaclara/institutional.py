import base64
import binascii
from datetime import timedelta
from hashlib import md5
from hmac import compare_digest
from secrets import token_urlsafe
from urllib.parse import urlencode
from uuid import uuid4

from sqlalchemy import Column, DateTime, ForeignKey, Integer, String, Text
from sqlalchemy import Table, delete, func, insert, select, update
from sqlalchemy.exc import IntegrityError

from .accounts import Accounts, accounts, metadata, sessions, token_hash, utc_now
from .moodle import MoodleError
from .moodle_mobile import Identity
from .tutor import REQUESTS_PER_TASK, TASK_LIMIT

CALLBACK_SCHEME = "ec.edu.aulaclara.auth"
MOBILE_SERVICE = "moodle_mobile_app"

challenges = Table(
    "moodle_challenges", metadata,
    Column("passport_hash", String(64), primary_key=True),
    Column("expires_at", DateTime, nullable=False, index=True),
)
identities = Table(
    "moodle_identities", metadata,
    Column("site", String(255), primary_key=True),
    Column("moodle_id", Integer, primary_key=True),
    Column("account_id", ForeignKey("accounts.id", ondelete="CASCADE"), unique=True, nullable=False),
)
grants = Table(
    "moodle_grants", metadata,
    Column("session_hash", ForeignKey("sessions.token_hash", ondelete="CASCADE"), primary_key=True),
    Column("credential_hash", String(64), nullable=False),
    Column("moodle_id", Integer, nullable=False),
)
tutor_tasks = Table(
    "tutor_tasks", metadata,
    Column("account_id", ForeignKey("accounts.id", ondelete="CASCADE"), primary_key=True),
    Column("assignment_id", Integer, primary_key=True),
    Column("requests", Integer, nullable=False),
    Column("last_answer", Text, nullable=False),
)


class InstitutionalAccounts:
    def __init__(self, accounts_store: Accounts, site: str):
        self.accounts = accounts_store
        self.site = site

    def start(self) -> dict:
        passport = token_urlsafe(32)
        now = utc_now()
        with self.accounts.engine.begin() as connection:
            connection.execute(delete(challenges).where(challenges.c.expires_at <= now))
            connection.execute(insert(challenges).values(passport_hash=token_hash(passport),
                                                         expires_at=now + timedelta(minutes=15)))
        query = urlencode({"service": MOBILE_SERVICE, "passport": passport, "urlscheme": CALLBACK_SCHEME})
        return {"passport": passport, "url": f"{self.site}/admin/tool/mobile/launch.php?{query}"}

    def consume_callback(self, passport: str, result: str) -> str:
        try:
            parts = base64.b64decode(result, validate=True).decode("ascii").split(":::")
        except (binascii.Error, UnicodeError):
            parts = []
        # Moodle's mobile protocol binds the return payload to the browser request.
        expected = md5((self.site + passport).encode(), usedforsecurity=False).hexdigest()
        if len(parts) not in (2, 3) or not compare_digest(parts[0], expected) or not valid_moodle_token(parts[1]):
            raise MoodleError(401, "El acceso de Moodle no coincide con la solicitud iniciada.")
        with self.accounts.engine.begin() as connection:
            used = connection.execute(delete(challenges).where(
                challenges.c.passport_hash == token_hash(passport), challenges.c.expires_at > utc_now(),
            )).rowcount
        if not used:
            raise MoodleError(401, "El intento de iniciar sesión caducó. Inicia el acceso de nuevo.")
        return parts[1]

    def sign_in(self, identity: Identity, credential: str) -> dict:
        identity_query = select(identities.c.account_id).where(
            identities.c.site == self.site, identities.c.moodle_id == identity.id,
        )
        try:
            with self.accounts.engine.begin() as connection:
                owner = connection.execute(identity_query).scalar_one_or_none()
                if owner is None:
                    owner = uuid4().hex
                    connection.execute(insert(accounts).values(
                        id=owner, email=f"moodle-{owner}@aulaclara.invalid", password_hash=self.accounts.dummy_hash,
                    ))
                    connection.execute(insert(identities).values(site=self.site, moodle_id=identity.id, account_id=owner))
        except IntegrityError:
            # Another sign-in for this Moodle identity may have created the account concurrently.
            with self.accounts.engine.connect() as connection:
                owner = connection.execute(identity_query).scalar_one()
        with self.accounts.engine.begin() as connection:
            token = self.accounts.issue_session(connection, owner)
            connection.execute(insert(grants).values(session_hash=token_hash(token),
                                                       credential_hash=token_hash(credential), moodle_id=identity.id))
        return {"token": token, "moodle_token": credential, "account_id": owner,
                "name": identity.name, "login": identity.email or identity.username, "email": identity.email}

    def moodle_user(self, session: str, credential: str) -> int | None:
        if not valid_moodle_token(credential):
            return None
        with self.accounts.engine.connect() as connection:
            row = connection.execute(select(grants).where(grants.c.session_hash == token_hash(session))).one_or_none()
        if row and compare_digest(row.credential_hash, token_hash(credential)):
            return row.moodle_id
        return None

    def tutor_status(self, owner: str, assignment_id: int | None = None) -> dict:
        with self.accounts.engine.connect() as connection:
            count = connection.execute(select(func.count()).select_from(tutor_tasks).where(
                tutor_tasks.c.account_id == owner,
            )).scalar_one()
            task = None if assignment_id is None else connection.execute(select(tutor_tasks).where(
                tutor_tasks.c.account_id == owner, tutor_tasks.c.assignment_id == assignment_id,
            )).one_or_none()
        return {"remaining": max(0, TASK_LIMIT - count), "used": task is not None,
                "messages_left": REQUESTS_PER_TASK - task.requests if task else REQUESTS_PER_TASK,
                "last_answer": task.last_answer if task else ""}

    def reserve_tutor_request(self, owner: str, assignment_id: int) -> str:
        with self.accounts.engine.begin() as connection:
            # PostgreSQL locks the account row and SQLite serializes this write.
            connection.execute(update(accounts).where(accounts.c.id == owner).values(id=accounts.c.id))
            condition = (tutor_tasks.c.account_id == owner, tutor_tasks.c.assignment_id == assignment_id)
            task = connection.execute(select(tutor_tasks).where(*condition)).one_or_none()
            if task:
                if task.requests >= REQUESTS_PER_TASK:
                    raise MoodleError(409, "Esta tarea ya usó sus mensajes de tutoría.")
                connection.execute(update(tutor_tasks).where(*condition).values(requests=task.requests + 1))
                return task.last_answer
            count = connection.execute(select(func.count()).select_from(tutor_tasks).where(
                tutor_tasks.c.account_id == owner,
            )).scalar_one()
            if count >= TASK_LIMIT:
                raise MoodleError(409, "Tu cuenta ya usó sus tres tareas con IA.")
            connection.execute(insert(tutor_tasks).values(account_id=owner, assignment_id=assignment_id,
                                                           requests=1, last_answer=""))
            return ""

    def save_answer(self, owner: str, assignment_id: int, answer: str) -> None:
        with self.accounts.engine.begin() as connection:
            connection.execute(update(tutor_tasks).where(
                tutor_tasks.c.account_id == owner, tutor_tasks.c.assignment_id == assignment_id,
            ).values(last_answer=answer))


def valid_moodle_token(value: str) -> bool:
    return len(value) == 32 and value.isascii() and value.isalnum()
