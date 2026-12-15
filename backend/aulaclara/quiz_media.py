from dataclasses import dataclass
from hashlib import sha256
from pathlib import PurePosixPath
from urllib.parse import parse_qs, quote, unquote, urlencode, urljoin, urlsplit, urlunsplit

from .moodle import MoodleError
from .moodle_mobile import Attachment, MoodleMobile


IMAGE_SUFFIXES = {".png", ".jpg", ".jpeg", ".gif", ".webp"}


@dataclass(frozen=True)
class QuizImage:
    id: str
    caption: str
    url: str

    def public(self) -> dict:
        return {"id": self.id, "caption": self.caption}


def question_image(site_url: str, source_url: str, caption: str) -> QuizImage | None:
    site = urlsplit(site_url)
    try:
        source = urlsplit(urljoin(site_url.rstrip("/") + "/", source_url))
    except ValueError:
        return None
    if source.scheme != "https" or source.netloc != site.netloc:
        return None
    for path in (f"{site.path}/pluginfile.php", f"{site.path}/webservice/pluginfile.php"):
        if source.path.startswith(path + "/"):
            file_path = unquote(source.path[len(path):])
        elif source.path == path:
            try:
                file_path = parse_qs(source.query, max_num_fields=20).get("file", [""])[0]
            except ValueError:
                return None
        else:
            continue
        parts = file_path.split("/")
        if (len(parts) < 5 or parts[0] or not parts[1].isascii() or not parts[1].isdigit()
                or parts[2] != "question" or parts[3] not in {"questiontext", "answer"}
                or PurePosixPath(file_path).suffix.lower() not in IMAGE_SUFFIXES
                or any(not part or part in {".", ".."} or "\\" in part or not part.isprintable() for part in parts[1:])):
            return None
        service = f"{site.path}/webservice/pluginfile.php"
        if source.path == path:
            url = urlunsplit((site.scheme, site.netloc, service, urlencode({"file": file_path}), ""))
        else:
            url = urlunsplit((site.scheme, site.netloc, service + quote(file_path, safe="/"), "", ""))
        return QuizImage(sha256(url.encode()).hexdigest()[:32], caption.strip()[:300], url)
    return None


async def load_quiz_image(mobile: MoodleMobile, token: str, image: QuizImage) -> tuple[str, bytes]:
    file = Attachment(id=image.id, name="imagen", url=image.url)
    data = await mobile.download(token, file, max_bytes=3 * 1024 * 1024)
    if data.startswith(b"\x89PNG\r\n\x1a\n"):
        return "image/png", data
    if data.startswith(b"\xff\xd8\xff"):
        return "image/jpeg", data
    if data.startswith((b"GIF87a", b"GIF89a")):
        return "image/gif", data
    if data.startswith(b"RIFF") and data[8:12] == b"WEBP":
        return "image/webp", data
    raise MoodleError(422, "Moodle devolvió una imagen con un formato que se abre en el navegador.")
