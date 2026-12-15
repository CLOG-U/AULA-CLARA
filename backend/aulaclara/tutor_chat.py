from dataclasses import dataclass
from datetime import timedelta
from uuid import uuid4

from sqlalchemy import Boolean, Column, Connection, DateTime, ForeignKey, Index, Integer, String, Table, Text
from sqlalchemy import delete, func, insert, select, update

from .accounts import Accounts, accounts, metadata, utc_now
from .institutional import tutor_tasks
from .moodle import MoodleError
from .tutor import TASK_LIMIT, TutorOutput
from .tutor_documents import TutorDocuments, documents


TURN_PAGE_SIZE = 24
OUT_OF_SCOPE = "Puedo ayudarte a preparar la entrega de esta tarea de Moodle."

turns = Table(
    "tutor_chat_turns", metadata,
    Column("id", Integer, primary_key=True),
    Column("account_id", ForeignKey("accounts.id", ondelete="CASCADE"), nullable=False),
    Column("course_id", Integer, nullable=False),
    Column("assignment_id", Integer, nullable=False),
    Column("prompt", Text, nullable=False),
    Column("answer", Text, nullable=False),
    Column("accepted", Boolean, nullable=False),
    Column("document_id", ForeignKey("tutor_documents.id", ondelete="SET NULL")),
    Index("ix_tutor_chat_scope", "account_id", "course_id", "assignment_id", "id"),
)

leases = Table(
    "tutor_chat_leases", metadata,
    Column("account_id", ForeignKey("accounts.id", ondelete="CASCADE"), primary_key=True),
    Column("token", String(32), nullable=False),
    Column("expires_at", DateTime, nullable=False),
)


@dataclass(frozen=True)
class ChatTask:
    owner: str
    course: int
    assignment: int

    @property
    def history_scope(self):
        return (turns.c.account_id == self.owner, turns.c.course_id == self.course, turns.c.assignment_id == self.assignment)

    @property
    def quota_scope(self):
        return (tutor_tasks.c.account_id == self.owner, tutor_tasks.c.assignment_id == self.assignment)


@dataclass(frozen=True)
class ChatRequest:
    token: str
    previous: str
    context: list[dict]


def lock_account(connection: Connection, task: ChatTask) -> None:
    # PostgreSQL locks the account row and SQLite serializes this write.
    connection.execute(update(accounts).where(accounts.c.id == task.owner).values(id=accounts.c.id))


def published_turn(identifier: int, prompt: str, answer: str, document_id: str | None, filename: str | None) -> dict:
    return {"id": identifier, "prompt": prompt, "answer": answer,
            "file": {"id": document_id, "filename": filename} if filename else None}


class TutorChat:
    def __init__(self, accounts_store: Accounts, files: TutorDocuments):
        self.engine = accounts_store.engine
        self.files = files

    def begin(self, task: ChatTask) -> ChatRequest:
        with self.engine.begin() as connection:
            lock_account(connection, task)
            previous = connection.execute(select(tutor_tasks.c.last_answer).where(*task.quota_scope)).scalar_one_or_none()
            if not previous:
                active = connection.execute(select(func.count()).select_from(tutor_tasks).where(
                    tutor_tasks.c.account_id == task.owner, tutor_tasks.c.last_answer != "",
                )).scalar_one()
                if active >= TASK_LIMIT:
                    raise MoodleError(409, "Tu cuenta ya usó sus tres tareas con IA.")
            now = utc_now()
            connection.execute(delete(leases).where(leases.c.account_id == task.owner, leases.c.expires_at <= now))
            lease = connection.execute(select(leases.c.token).where(leases.c.account_id == task.owner)).scalar_one_or_none()
            if lease:
                raise MoodleError(409, "Ya hay un mensaje en curso. Espera su respuesta para enviar otro.")
            token = uuid4().hex
            connection.execute(insert(leases).values(account_id=task.owner, token=token, expires_at=now + timedelta(minutes=5)))
            recent = connection.execute(select(turns.c.prompt, turns.c.answer).where(
                *task.history_scope, turns.c.accepted.is_(True),
            ).order_by(turns.c.id.desc()).limit(6)).all()
            context = [{"peticion": row.prompt[:1000], "respuesta": row.answer[:1000]} for row in reversed(recent)]
            return ChatRequest(token, previous or "", context)

    def release(self, task: ChatTask, request: ChatRequest) -> None:
        with self.engine.begin() as connection:
            connection.execute(delete(leases).where(leases.c.account_id == task.owner, leases.c.token == request.token))

    def record(self, task: ChatTask, request: ChatRequest, prompt: str, mode: str, title: str,
               answer: TutorOutput | None) -> tuple[list[dict], dict | None]:
        with self.engine.begin() as connection:
            lock_account(connection, task)
            owned = connection.execute(select(leases.c.token).where(
                leases.c.account_id == task.owner, leases.c.token == request.token, leases.c.expires_at > utc_now(),
            )).scalar_one_or_none()
            if not owned:
                raise MoodleError(409, "La solicitud expiró. Vuelve a enviarla desde el chat de la tarea.")
            result = []
            if request.previous and connection.execute(select(turns.c.id).where(*task.history_scope).limit(1)).first() is None:
                result.append(self.add_turn(connection, task, "", request.previous, True, None))
            activated = answer is not None and answer.kind != "message"
            file = self.files.store(connection, task.owner, task.course, task.assignment, title, answer) if activated and mode == "generar" else None
            response = answer.text if answer else OUT_OF_SCOPE
            if activated:
                previous = file["body"] if file else response
                count = connection.execute(update(tutor_tasks).where(*task.quota_scope).values(last_answer=previous)).rowcount
                if count == 0:
                    connection.execute(insert(tutor_tasks).values(account_id=task.owner, assignment_id=task.assignment,
                                                                 requests=1, last_answer=previous))
            result.append(self.add_turn(connection, task, prompt, response, activated, file))
            connection.execute(delete(leases).where(leases.c.account_id == task.owner, leases.c.token == request.token))
            return result, file

    def add_turn(self, connection: Connection, task: ChatTask, prompt: str, answer: str, accepted: bool, file: dict | None) -> dict:
        document_id = file["id"] if file else None
        identifier = connection.execute(insert(turns).values(
            account_id=task.owner, course_id=task.course, assignment_id=task.assignment, prompt=prompt, answer=answer,
            accepted=accepted, document_id=document_id,
        )).inserted_primary_key[0]
        return published_turn(identifier, prompt, answer, document_id, file["filename"] if file else None)

    def page(self, task: ChatTask, before: int | None = None) -> dict:
        query = select(turns.c.id, turns.c.prompt, turns.c.answer, turns.c.document_id, documents.c.filename).outerjoin(
            documents, turns.c.document_id == documents.c.id,
        ).where(*task.history_scope)
        if before is not None:
            query = query.where(turns.c.id < before)
        with self.engine.connect() as connection:
            rows = connection.execute(query.order_by(turns.c.id.desc()).limit(TURN_PAGE_SIZE + 1)).all()
        page = [published_turn(*row) for row in reversed(rows[:TURN_PAGE_SIZE])]
        return {"turns": page, "before": page[0]["id"] if len(rows) > TURN_PAGE_SIZE else None}
