from datetime import timedelta
from io import BytesIO
from mimetypes import guess_type
from uuid import uuid4
from zipfile import ZIP_DEFLATED, ZipFile

from docx import Document
from fpdf import FPDF
from sqlalchemy import Column, DateTime, ForeignKey, Integer, LargeBinary, String, Table, Text
from sqlalchemy import insert, select, update

from .accounts import Accounts, accounts, metadata, utc_now
from .moodle import MoodleError
from .tutor import TutorOutput
from .tutor_office import file_pptx, file_xlsx

documents = Table(
    "tutor_documents", metadata,
    Column("id", String(32), primary_key=True),
    Column("account_id", ForeignKey("accounts.id", ondelete="CASCADE"), nullable=False, index=True),
    Column("course_id", Integer, nullable=False),
    Column("assignment_id", Integer, nullable=False),
    Column("filename", String(64), nullable=False),
    Column("body", Text, nullable=False),
    Column("pdf", LargeBinary, nullable=False),  # Stores generated file bytes for every format.
    Column("created_at", DateTime, nullable=False),
    Column("status", String(24), nullable=False),
    Column("notice", Text, nullable=False),
    Column("confirmed_at", DateTime),
    Column("lease", String(32)),
    Column("leased_at", DateTime),
)


def document_pdf(title: str, body: str, cover_only: bool) -> bytes:
    pdf = FPDF(format="A4")
    pdf.set_margins(22, 22, 22)
    pdf.set_auto_page_break(True, margin=20)
    pdf.add_font("DejaVu", fname="/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf")
    pdf.add_font("DejaVu", style="B", fname="/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf")
    pdf.set_title(title)
    pdf.add_page()
    pdf.set_text_color(16, 45, 49)
    if cover_only:
        pdf.set_y(54)
    else:
        pdf.set_font("DejaVu", "B", 19)
        pdf.multi_cell(0, 9, title, new_x="LMARGIN", new_y="NEXT")
        pdf.ln(5)
    pdf.set_font("DejaVu", size=14 if cover_only else 11)
    for line in body.splitlines():
        pretty = "".join(char for char in line if char.isprintable() or char == "\t").expandtabs(4)
        if not pretty.strip():
            pdf.ln(5)
            continue
        if pretty.startswith("#"):
            pdf.set_font("DejaVu", "B", 17 if cover_only else 13)
            pretty = pretty.lstrip("# ")
        pdf.multi_cell(0, 8 if cover_only else 6, pretty, align="C" if cover_only else "L", new_x="LMARGIN", new_y="NEXT")
        pdf.set_font("DejaVu", size=14 if cover_only else 11)
    return bytes(pdf.output())


def document_docx(title: str, body: str, cover_only: bool) -> bytes:
    document = Document()
    if not cover_only:
        document.add_heading(title, 0)
    for line in body.splitlines():
        clean = "".join(char for char in line if char.isprintable() or char == "\t")
        if clean.startswith("#"):
            document.add_heading(clean.lstrip("# "), level=1)
        elif clean.startswith(("- ", "* ")):
            document.add_paragraph(clean[2:], style="List Bullet")
        else:
            document.add_paragraph(clean)
    output = BytesIO()
    document.save(output)
    return output.getvalue()


def file_type(filename: str) -> str:
    return guess_type(filename)[0] or "application/octet-stream"


def generated_file(identifier: str, title: str, result: TutorOutput) -> tuple[str, bytes, str]:
    name = f"Aula-Clara-{identifier[:16]}"
    if result.kind == "docx":
        return f"{name}.docx", document_docx(title, result.text, result.cover_only), result.text
    if result.kind == "pptx":
        content, preview = file_pptx(title, result.slides)
        return f"{name}.pptx", content, result.text + "\n\n" + preview
    if result.kind == "xlsx":
        content, preview = file_xlsx(title, result.sheets)
        return f"{name}.xlsx", content, result.text + "\n\n" + preview
    if result.kind == "files":
        preview = "\n\n".join([result.text, *(f"{file.path}\n{file.content}" for file in result.files)])
        if len(result.files) == 1 and "/" not in result.files[0].path:
            file = result.files[0]
            return file.path, file.content.encode("utf-8-sig" if file.path.lower().endswith(".csv") else "utf-8"), preview
        output = BytesIO()
        with ZipFile(output, "w", compression=ZIP_DEFLATED) as archive:
            for file in result.files:
                archive.writestr(file.path, file.content.encode())
        return f"{name}.zip", output.getvalue(), preview
    return f"{name}.pdf", document_pdf(title, result.text, result.cover_only), result.text


def public_document(row: dict) -> dict:
    return {"id": row["id"], "filename": row["filename"], "body": row["body"], "mime_type": file_type(row["filename"]),
            "status": row["status"], "notice": row["notice"],
            "confirmed_at": row["confirmed_at"].isoformat() + "Z" if row["confirmed_at"] else None}


class TutorDocuments:
    def __init__(self, accounts_store: Accounts):
        self.engine = accounts_store.engine

    @staticmethod
    def scope(owner: str, course_id: int, assignment_id: int):
        return (documents.c.account_id == owner, documents.c.course_id == course_id, documents.c.assignment_id == assignment_id)

    def latest(self, owner: str, course_id: int, assignment_id: int, pdf_only: bool = False) -> dict | None:
        query = select(documents.c.id, documents.c.filename, documents.c.body, documents.c.status,
                       documents.c.notice, documents.c.confirmed_at).where(*self.scope(owner, course_id, assignment_id))
        if pdf_only:
            query = query.where(documents.c.filename.endswith(".pdf"))
        # Keep the current file and its receipt visible while a delivery may be in progress in Moodle.
        query = query.order_by(documents.c.status.in_(("sending", "pending")).desc(),
                               documents.c.created_at.desc()).limit(1)
        with self.engine.connect() as connection:
            row = connection.execute(query).mappings().one_or_none()
        return public_document(row) if row else None

    def store(self, owner: str, course_id: int, assignment_id: int, title: str, result: TutorOutput) -> dict:
        identifier = uuid4().hex
        filename, contents, body = generated_file(identifier, title, result)
        data = dict(id=identifier, account_id=owner, course_id=course_id, assignment_id=assignment_id,
                    filename=filename, body=body, pdf=contents,
                    created_at=utc_now(), status="ready", notice="", confirmed_at=None)
        with self.engine.begin() as connection:
            connection.execute(insert(documents).values(**data))
        return public_document(data)

    def get(self, owner: str, course_id: int, assignment_id: int, identifier: str) -> dict:
        with self.engine.connect() as connection:
            row = connection.execute(select(documents).where(
                *self.scope(owner, course_id, assignment_id), documents.c.id == identifier,
            )).mappings().one_or_none()
        if row is None:
            raise MoodleError(404, "El archivo no está disponible para esta tarea.")
        return dict(row)

    def claim(self, owner: str, course_id: int, assignment_id: int, identifier: str) -> dict:
        scope = self.scope(owner, course_id, assignment_id)
        now = utc_now()
        with self.engine.begin() as connection:
            connection.execute(update(accounts).where(accounts.c.id == owner).values(id=accounts.c.id))
            row = connection.execute(select(documents).where(*scope, documents.c.id == identifier)).mappings().one_or_none()
            if row is None:
                raise MoodleError(404, "El archivo no está disponible para esta tarea.")
            if row["status"] == "submitted":
                return dict(row)
            active = connection.execute(select(documents.c.id).where(
                *scope, documents.c.status == "sending", documents.c.leased_at > now - timedelta(minutes=3),
            ).limit(1)).scalar_one_or_none()
            if active:
                raise MoodleError(409, "Ya hay un envío en curso. Espera antes de volver a comprobarlo.")
            lease = uuid4().hex
            connection.execute(update(documents).where(documents.c.id == identifier).values(
                status="sending", notice="", lease=lease, leased_at=now,
            ))
            return {**row, "previous_status": row["status"], "status": "sending", "lease": lease}

    def finish(self, identifier: str, lease: str, status: str, notice: str) -> dict:
        with self.engine.begin() as connection:
            changes = {"status": status, "notice": notice, "lease": None, "leased_at": None}
            if status == "submitted":
                changes["confirmed_at"] = utc_now()
            connection.execute(update(documents).where(documents.c.id == identifier, documents.c.lease == lease).values(**changes))
            row = connection.execute(select(documents).where(documents.c.id == identifier)).mappings().one()
        return public_document(row)
