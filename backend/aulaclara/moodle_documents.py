import io
import stat
import xml.etree.ElementTree as ET
from html.parser import HTMLParser
from hashlib import sha256
from pathlib import PurePosixPath
from zipfile import BadZipFile, ZipFile, ZipInfo
from zlib import error as ZlibError

from pypdf import PdfReader
from pypdf.errors import PdfReadError

from .moodle import MoodleError

MAX_DOWNLOAD_BYTES = 12 * 1024 * 1024
MAX_DOCUMENT_BYTES = 3 * 1024 * 1024
MAX_ARCHIVE_BYTES = 24 * 1024 * 1024
MAX_ARCHIVE_FILES = 96
MAX_EXCERPT = 4_000
MAX_CONTEXT = 12_000
TEXT_TYPES = {".txt", ".md", ".csv", ".tsv", ".json", ".xml", ".html", ".htm"}
OFFICE_TYPES = {".docx", ".xlsx", ".pptx"}
READABLE_TYPES = TEXT_TYPES | OFFICE_TYPES | {".pdf"}
UNREADABLE = (BadZipFile, EOFError, OSError, RuntimeError, ValueError, NotImplementedError, ZlibError)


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


def clean_text(raw: str, limit: int = MAX_EXCERPT) -> str:
    return "\n".join(line.strip() for line in raw.splitlines() if line.strip())[:limit]


def plain_text(raw: str) -> str:
    parser = TextContent()
    parser.feed(raw[:100_000])
    return clean_text("".join(parser.parts), MAX_CONTEXT)


def safe_members(archive: ZipFile) -> list[tuple[str, ZipInfo]]:
    entries = archive.infolist()
    if len(entries) > MAX_ARCHIVE_FILES or sum(item.file_size for item in entries) > MAX_ARCHIVE_BYTES:
        raise ValueError("Archive exceeds the extraction budget")
    files = []
    for entry in entries:
        name = entry.filename.replace("\\", "/")
        if (entry.is_dir() or stat.S_ISLNK(entry.external_attr >> 16) or len(name) > 240
                or any(not part or part in {".", ".."} or ":" in part for part in name.split("/"))
                or any(not char.isprintable() for char in name)):
            continue
        files.append((name, entry))
    return files


def open_package(data: bytes) -> ZipFile:
    end = data.rfind(b"PK\x05\x06", max(0, len(data) - 65_557))
    if end < 0 or end + 22 > len(data):
        raise BadZipFile("ZIP directory not found")
    entries = int.from_bytes(data[end + 10:end + 12], "little")
    directory_size = int.from_bytes(data[end + 12:end + 16], "little")
    if entries > MAX_ARCHIVE_FILES or directory_size > 256 * 1024:
        raise ValueError("Archive directory exceeds the extraction budget")
    return ZipFile(io.BytesIO(data))


def read_member(archive: ZipFile, entry: ZipInfo) -> bytes:
    if entry.file_size > MAX_DOCUMENT_BYTES:
        raise ValueError("Document exceeds the extraction budget")
    with archive.open(entry) as handle:
        data = handle.read(MAX_DOCUMENT_BYTES + 1)
    if len(data) > MAX_DOCUMENT_BYTES:
        raise ValueError("Document exceeds the extraction budget")
    return data


def office_text(data: bytes, kind: str) -> str:
    with open_package(data) as archive:
        members = dict(safe_members(archive))
        if kind == ".docx":
            names = ["word/document.xml"]
        elif kind == ".xlsx":
            names = ["xl/workbook.xml", "xl/sharedStrings.xml"] + sorted(
                name for name in members if name.startswith("xl/worksheets/sheet") and name.endswith(".xml"))[:5]
        else:
            names = sorted(name for name in members if name.startswith("ppt/slides/slide") and name.endswith(".xml"))[:10]
        chunks = []
        shared_strings: list[str] = []
        for name in names:
            if name not in members:
                continue
            xml = read_member(archive, members[name])
            if b"\x00" in xml or b"<!DOCTYPE" in xml.upper():
                continue
            root = ET.fromstring(xml)
            if name == "xl/sharedStrings.xml":
                shared_strings = ["".join(node.text or "" for node in item.findall(".//{*}t")) for item in root]
                continue
            if name.startswith("xl/worksheets/"):
                for row in root.iterfind(".//{*}row"):
                    values = []
                    for cell in row.findall("{*}c"):
                        value = cell.findtext("{*}v") or "".join(node.text or "" for node in cell.findall(".//{*}t"))
                        if cell.get("t") == "s" and value.isdigit() and len(value) < 8 and int(value) < len(shared_strings):
                            value = shared_strings[int(value)]
                        if value:
                            values.append(value)
                    chunks.append(" · ".join(values) + "\n")
                continue
            for node in root.iter():
                tag = node.tag.rsplit("}", 1)[-1]
                if tag == "sheet" and node.get("name"):
                    chunks.append(node.attrib["name"] + "\n")
                elif tag == "t" and node.text:
                    chunks.append(node.text)
                elif tag == "p":
                    chunks.append("\n")
        return clean_text("".join(chunks))


def document_text(data: bytes, name: str) -> str:
    if len(data) > MAX_DOCUMENT_BYTES:
        return ""
    suffix = PurePosixPath(name).suffix.casefold()
    try:
        if suffix in OFFICE_TYPES:
            return office_text(data, suffix)
        if suffix == ".pdf":
            pdf = PdfReader(io.BytesIO(data), strict=True)
            if pdf.is_encrypted:
                return ""
            parts = [page.extract_text()[:MAX_EXCERPT] for page in pdf.pages[:8]]
            return clean_text("\n".join(parts))
        if suffix in TEXT_TYPES and b"\x00" not in data:
            try:
                content = data.decode("utf-8-sig")
            except UnicodeDecodeError:
                content = data.decode("cp1252", errors="replace")
            return clean_text(plain_text(content) if suffix in {".html", ".htm"} else content)
    except (*UNREADABLE, ET.ParseError, PdfReadError):
        return ""
    return ""


def archive_contents(data: bytes, *, preview: bool = False) -> list[dict[str, str]]:
    try:
        with open_package(data) as archive:
            files = safe_members(archive)
            contents = []
            remaining = MAX_CONTEXT
            for name, entry in files:
                excerpt = ""
                if remaining > 0 and PurePosixPath(name).suffix.casefold() in READABLE_TYPES:
                    try:
                        excerpt = document_text(read_member(archive, entry), name)[:remaining]
                    except UNREADABLE:
                        pass
                if preview or excerpt:
                    member = {"name": name, "excerpt": excerpt}
                    if preview and entry.file_size <= MAX_DOCUMENT_BYTES and not (entry.flag_bits & 1):
                        member["id"] = archive_entry_id(name, entry)
                    contents.append(member)
                    remaining -= len(excerpt) + len(name) + 8
            return contents
    except UNREADABLE:
        raise MoodleError(422, "No se pudo leer el ZIP en el tutor. Puedes descargarlo desde la tarea.") from None


def archive_entry_id(name: str, entry: ZipInfo) -> str:
    return sha256(f"{entry.header_offset}:{entry.CRC}:{name}".encode()).hexdigest()[:32]


def extract_archive_entry(data: bytes, identifier: str) -> tuple[str, bytes]:
    try:
        with open_package(data) as archive:
            for name, entry in safe_members(archive):
                if archive_entry_id(name, entry) == identifier:
                    return PurePosixPath(name).name, read_member(archive, entry)
    except UNREADABLE:
        raise MoodleError(422, "No se pudo extraer este archivo. Puedes descargar el ZIP original.") from None
    raise MoodleError(404, "El archivo extraído ya no está disponible. Vuelve a abrir el ZIP.")
