from datetime import datetime, timedelta, timezone
from hashlib import sha256
from secrets import token_urlsafe
from uuid import uuid4

from argon2 import PasswordHasher
from argon2.exceptions import VerificationError
from sqlalchemy import Column, DateTime, ForeignKey, MetaData, String, Table, create_engine
from sqlalchemy import delete, insert, select
from sqlalchemy.exc import IntegrityError

SESSION_LIFETIME = timedelta(hours=12)
passwords = PasswordHasher()
metadata = MetaData()
accounts = Table(
    "accounts", metadata,
    Column("id", String(32), primary_key=True),
    Column("email", String(254), nullable=False, unique=True),
    Column("password_hash", String(255), nullable=False),
)
sessions = Table(
    "sessions", metadata,
    Column("token_hash", String(64), primary_key=True),
    Column("account_id", ForeignKey("accounts.id", ondelete="CASCADE"), nullable=False, index=True),
    Column("expires_at", DateTime(), nullable=False, index=True),
)


def utc_now():
    return datetime.now(timezone.utc).replace(tzinfo=None)


def token_hash(token: str) -> str:
    return sha256(token.encode()).hexdigest()


class Accounts:
    def __init__(self, database_url: str):
        for prefix in ("postgresql://", "postgres://"):
            if database_url.startswith(prefix):
                database_url = "postgresql+psycopg://" + database_url.removeprefix(prefix)
                break
        self.engine = create_engine(database_url, pool_pre_ping=True)
        self.dummy_hash = passwords.hash(token_urlsafe(32))

    def register(self, email: str, password: str) -> str | None:
        account_id = uuid4().hex
        password_hash = passwords.hash(password)
        try:
            with self.engine.begin() as connection:
                connection.execute(insert(accounts).values(id=account_id, email=email, password_hash=password_hash))
                return self.issue_session(connection, account_id)
        except IntegrityError:
            return None

    def login(self, email: str, password: str) -> str | None:
        with self.engine.connect() as connection:
            account = connection.execute(select(accounts).where(accounts.c.email == email)).one_or_none()
        try:
            passwords.verify(account.password_hash if account else self.dummy_hash, password)
        except VerificationError:
            return None
        if account is None:
            return None
        with self.engine.begin() as connection:
            return self.issue_session(connection, account.id)

    @staticmethod
    def issue_session(connection, account_id: str) -> str:
        token = token_urlsafe(32)
        now = utc_now()
        connection.execute(delete(sessions).where(sessions.c.expires_at <= now))
        connection.execute(insert(sessions).values(
            token_hash=token_hash(token), account_id=account_id, expires_at=now + SESSION_LIFETIME,
        ))
        return token

    def session_owner(self, token: str) -> str | None:
        with self.engine.connect() as connection:
            return connection.execute(select(sessions.c.account_id).where(
                sessions.c.token_hash == token_hash(token), sessions.c.expires_at > utc_now(),
            )).scalar_one_or_none()

    def revoke(self, token: str) -> None:
        with self.engine.begin() as connection:
            connection.execute(delete(sessions).where(sessions.c.token_hash == token_hash(token)))
