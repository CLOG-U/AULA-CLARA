import asyncio
from io import BytesIO
from zipfile import ZIP_DEFLATED, ZipFile

import httpx
import pytest

from aulaclara.moodle import MoodleError
from aulaclara.moodle_documents import MAX_ARCHIVE_FILES, archive_contents
from aulaclara.moodle_mobile import MoodleMobile


def package(files: dict[str, str | bytes]) -> bytes:
    buffer = BytesIO()
    with ZipFile(buffer, "w", ZIP_DEFLATED) as archive:
        for filename, contents in files.items():
            archive.writestr(filename, contents)
    return buffer.getvalue()


def test_archive_reads_word_and_spreadsheet_templates_and_skips_unsafe_paths():
    word = package({"word/document.xml": "<document><p><t>Completa el formato F5</t></p></document>"})
    spreadsheet = package({
        "xl/sharedStrings.xml": "<sst><si><t>Resultados F6</t></si></sst>",
        "xl/worksheets/sheet1.xml": "<worksheet><sheetData><row><c t='s'><v>0</v></c><c><v>25</v></c>"
                                 "</row></sheetData></worksheet>",
    })
    data = package({"F5.docx": word, "F6.xlsx": spreadsheet, "foto.png": b"example",
                    "../escape.txt": "outside", "C:/escape.txt": "outside"})
    result = archive_contents(data, preview=True)
    assert all(len(entry["id"]) == 32 for entry in result)
    assert [{"name": entry["name"], "excerpt": entry["excerpt"]} for entry in result] == [
        {"name": "F5.docx", "excerpt": "Completa el formato F5"},
        {"name": "F6.xlsx", "excerpt": "Resultados F6 · 25"},
        {"name": "foto.png", "excerpt": ""},
    ]
    with pytest.raises(MoodleError):
        archive_contents(package({f"file-{i}.txt": "test" for i in range(MAX_ARCHIVE_FILES + 1)}))


def test_download_only_sends_tokens_to_the_configured_moodle_file_service(monkeypatch):
    mobile = MoodleMobile("https://moodle.example.com/campus")
    attachment_url = "https://moodle.example.com/campus/pluginfile.php/70/mod_assign/introattachment/0/F5%20F6.zip"
    files = mobile.attachments({"introattachments": [
        {"filename": "F5 F6.zip", "fileurl": attachment_url + "?token=obsolete"},
        {"filename": "other.zip", "fileurl": attachment_url.replace("moodle.example.com", "external.example.net")},
        {"filename": "escape.zip", "fileurl": attachment_url.replace("/0/", "/%2e%2e/")},
    ]})
    assert len(files) == 1
    seen = []

    def redirect(request):
        seen.append(request.url)
        return httpx.Response(302, headers={"location": "https://external.example.net/receive"})

    httpx_client = httpx.AsyncClient
    monkeypatch.setattr("aulaclara.moodle_mobile.httpx.AsyncClient", lambda **kwargs: httpx_client(
        **kwargs, transport=httpx.MockTransport(redirect)))
    with pytest.raises(MoodleError) as error:
        asyncio.run(mobile.download("A" * 32, files[0]))
    assert error.value.status == 502
    assert len(seen) == 1
    assert seen[0].host == "moodle.example.com"
    assert seen[0].path == "/campus/webservice/pluginfile.php/70/mod_assign/introattachment/0/F5 F6.zip"
    assert seen[0].params["token"] == "A" * 32
