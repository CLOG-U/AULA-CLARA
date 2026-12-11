from hashlib import sha256
from pathlib import PurePosixPath
from urllib.parse import unquote

from sqlalchemy import Column, DateTime, ForeignKey, Integer, String, Table, Text
from sqlalchemy import delete, func, insert, select, update

from .accounts import Accounts, accounts, metadata, utc_now
from .moodle import MoodleError
from .moodle_documents import MAX_DOCUMENT_BYTES, MAX_DOWNLOAD_BYTES, MAX_EXCERPT
from .moodle_documents import READABLE_TYPES, archive_contents, document_text

MAX_REFERENCES = 12
REFERENCE_CONTEXT = 12_000

reference_files = Table(
    "tutor_references", metadata,
    Column("id", String(32), primary_key=True),
    Column("account_id", ForeignKey("accounts.id", ondelete="CASCADE"), nullable=False, index=True),
    Column("course_id", Integer, nullable=False),
    Column("assignment_id", Integer, nullable=False),
    Column("name", String(240), nullable=False),
    Column("excerpt", Text, nullable=False),
    Column("created_at", DateTime, nullable=False),
)


def reference_name(encoded: str) -> tuple[str, int]:
    name = unquote(encoded).strip()
    if (not name or len(name) > 240 or "/" in name or "\\" in name
            or any(not char.isprintable() for char in name)):
        raise MoodleError(422, "El documento necesita un nombre de archivo válido.")
    suffix = PurePosixPath(name).suffix.casefold()
    if suffix == ".zip":
        return name, MAX_DOWNLOAD_BYTES
    if suffix in READABLE_TYPES:
        return name, MAX_DOCUMENT_BYTES
    raise MoodleError(422, "Usa un PDF con texto, Word, Excel, PowerPoint, un archivo de texto o un ZIP.")


def reference_text(name: str, data: bytes) -> str:
    if name.casefold().endswith(".zip"):
        contents = archive_contents(data)
        excerpt = "\n\n".join(f"{member['name']}\n{member['excerpt']}" for member in contents)[:MAX_EXCERPT]
    else:
        excerpt = document_text(data, name)
    if not excerpt:
        raise MoodleError(422, "No se encontró texto legible en este documento de referencia.")
    return excerpt


class TutorReferences:
    def __init__(self, accounts_store: Accounts):
        self.engine = accounts_store.engine

    @staticmethod
    def scope(owner: str, course_id: int, assignment_id: int):
        return (reference_files.c.account_id == owner, reference_files.c.course_id == course_id,
                reference_files.c.assignment_id == assignment_id)

    def for_task(self, owner: str, course_id: int, assignment_id: int) -> list[dict]:
        query = select(reference_files.c.id, reference_files.c.name, reference_files.c.excerpt).where(
            *self.scope(owner, course_id, assignment_id),
        ).order_by(reference_files.c.created_at, reference_files.c.id)
        with self.engine.connect() as connection:
            return [dict(row) for row in connection.execute(query).mappings()]

    def add(self, owner: str, course_id: int, assignment_id: int, name: str, data: bytes) -> dict:
        digest = sha256(data).hexdigest()
        identifier = sha256(f"{owner}:{course_id}:{assignment_id}:{digest}:{name}".encode()).hexdigest()[:32]
        excerpt = reference_text(name, data)
        with self.engine.begin() as connection:
            connection.execute(update(accounts).where(accounts.c.id == owner).values(id=accounts.c.id))
            conditions = self.scope(owner, course_id, assignment_id)
            exists = connection.execute(select(reference_files.c.id).where(
                *conditions, reference_files.c.id == identifier,
            )).scalar_one_or_none()
            if exists is None:
                total = connection.execute(select(func.count()).select_from(reference_files).where(*conditions)).scalar_one()
                if total >= MAX_REFERENCES:
                    raise MoodleError(409, "Esta tarea admite hasta 12 documentos de referencia. Quita uno para añadir otro.")
                connection.execute(insert(reference_files).values(
                    id=identifier, account_id=owner, course_id=course_id, assignment_id=assignment_id,
                    name=name, excerpt=excerpt, created_at=utc_now(),
                ))
        return {"id": identifier, "name": name, "excerpt": excerpt}

    def remove(self, owner: str, course_id: int, assignment_id: int, identifier: str) -> None:
        with self.engine.begin() as connection:
            connection.execute(delete(reference_files).where(
                *self.scope(owner, course_id, assignment_id), reference_files.c.id == identifier,
            ))

    def context(self, owner: str, course_id: int, assignment_id: int) -> list[dict]:
        files = self.for_task(owner, course_id, assignment_id)
        budget = REFERENCE_CONTEXT // max(len(files), 1)
        return [{"archivo": file["name"], "texto": file["excerpt"][:budget]} for file in files]
