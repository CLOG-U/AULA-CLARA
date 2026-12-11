"""Version, verify and publish the APK behind the existing Aula Clara QR."""

import argparse
import hashlib
import json
import re
import shutil
import subprocess
import time
from http.client import HTTPException
from pathlib import Path
from tempfile import TemporaryDirectory
from urllib.request import urlopen


ROOT = Path(__file__).resolve().parents[1]
DOWNLOADS = ROOT / "descargas"
GRADLE = ROOT / "app/build.gradle.kts"
APK = DOWNLOADS / "Aula-Clara-Android.apk"
MANIFEST = DOWNLOADS / "latest-android.json"
ASSEMBLED = ROOT / "app/build/outputs/apk/debug/app-debug.apk"
SITE = "https://aula-clara-descargas.onrender.com"
SIGNER = "91967447d1590fa2c236a07245f79342b099048609f91def8b05cd39f3fb6a2b"
NAME = re.compile(r'(versionName\s*=\s*")(\d+\.\d+\.\d+)(")')
CODE = re.compile(r"(versionCode\s*=\s*)(\d+)")
FLYER_VERSION = re.compile(r"Versión \d+\.\d+\.\d+(?= · Android)")


def version_tuple(name: str) -> tuple[int, int, int]:
    major, minor, patch = (int(part) for part in name.split("."))
    return major, minor, patch


def replace_one(pattern: re.Pattern, replacement, source: str) -> str:
    changed, count = pattern.subn(replacement, source)
    if count != 1:
        raise ValueError(f"Se esperaba una coincidencia para {pattern.pattern}")
    return changed


def apk_version(path: Path, tools: Path) -> tuple[int, str]:
    badging = subprocess.check_output([tools / "aapt", "dump", "badging", path], text=True)
    package = re.search(r"^package: name='ec\.edu\.aulaclara' versionCode='(\d+)' versionName='(\d+\.\d+\.\d+)'", badging)
    if package is None:
        raise ValueError(f"El APK no identifica un lanzamiento válido de Aula Clara: {path.name}")
    signing = subprocess.check_output([tools / "apksigner", "verify", "--print-certs", path], text=True)
    digests = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([a-f0-9]+)$", signing, re.MULTILINE)
    if digests != [SIGNER]:
        raise ValueError("El APK debe conservar el certificado de Aula Clara para instalarse como actualización.")
    return int(package[1]), package[2]


def source_version(source: str) -> tuple[int, str]:
    codes, names = CODE.findall(source), NAME.findall(source)
    if len(codes) != 1 or len(names) != 1:
        raise ValueError("Gradle debe declarar una versión de Aula Clara.")
    return int(codes[0][1]), names[0][1]


def prepare(tools: Path) -> None:
    old_code, old_name = apk_version(APK, tools)
    source = GRADLE.read_text(encoding="utf-8")
    code, name = source_version(source)
    code = max(code, old_code + 1)
    if version_tuple(name) <= version_tuple(old_name):
        major, minor, patch = version_tuple(old_name)
        name = f"{major}.{minor}.{patch + 1}"
    source = replace_one(CODE, lambda match: f"{match[1]}{code}", source)
    source = replace_one(NAME, lambda match: f"{match[1]}{name}{match[3]}", source)
    GRADLE.write_text(source, encoding="utf-8")
    print(f"Compilación pública {name} ({code})")


def update_assets(tools: Path) -> None:
    from pypdf import PdfReader
    from weasyprint import HTML

    old_code, old_name = apk_version(APK, tools)
    new_code, version = apk_version(ASSEMBLED, tools)
    if (new_code, version) != source_version(GRADLE.read_text(encoding="utf-8")):
        raise ValueError("El APK compilado debe tener la versión que declara Gradle.")
    if new_code <= old_code or version_tuple(version) <= version_tuple(old_name):
        raise ValueError("La versión de la descarga pública debe avanzar.")

    index = DOWNLOADS / "index.html"
    html = replace_one(FLYER_VERSION, f"Versión {version}", index.read_text(encoding="utf-8"))
    with TemporaryDirectory(prefix="aula-clara-flyer-") as folder:
        flyer = Path(folder) / "flyer-aula-clara.pdf"
        HTML(string=html, base_url=DOWNLOADS.as_uri() + "/").write_pdf(flyer)
        pages = PdfReader(flyer).pages
        if len(pages) != 1 or f"Versión {version}" not in pages[0].extract_text():
            raise ValueError("El flyer debe mostrar la versión nueva en una sola página.")
        links = [annotation.get_object().get("/A") for annotation in pages[0].get("/Annots", ())]
        if not any(action and action.get("/URI") == f"{SITE}/{APK.name}" for action in links):
            raise ValueError("El enlace de descarga directa debe quedar activo en el flyer.")
        shutil.copyfile(flyer, DOWNLOADS / flyer.name)
    index.write_text(html, encoding="utf-8")
    shutil.copyfile(ASSEMBLED, APK)
    MANIFEST.write_text(json.dumps({"versionCode": new_code, "versionName": version}) + "\n", encoding="utf-8")
    print(f"Descargas actualizadas a {version}")


def verify_public() -> None:
    code, version = source_version(GRADLE.read_text(encoding="utf-8"))
    expected_manifest = {"versionCode": code, "versionName": version}
    expected_apk = hashlib.sha256(APK.read_bytes()).digest()
    expected_flyer = (DOWNLOADS / "flyer-aula-clara.pdf").read_bytes()
    expected_qr = (DOWNLOADS / "qr-aula-clara.png").read_bytes()
    for attempt in range(16):
        try:
            with urlopen(SITE, timeout=12) as response:
                html = response.read().decode()
            if f"Versión {version} · Android" in html:
                with urlopen(f"{SITE}/{APK.name}", timeout=20) as response:
                    attachment = "attachment" in response.headers.get("Content-Disposition", "")
                    digest = hashlib.sha256(response.read()).digest()
                if attachment and digest == expected_apk:
                    with urlopen(f"{SITE}/flyer-aula-clara.pdf", timeout=12) as response:
                        flyer = response.read()
                    with urlopen(f"{SITE}/qr-aula-clara.png", timeout=12) as response:
                        qr = response.read()
                    if flyer == expected_flyer and qr == expected_qr:
                        with urlopen(f"{SITE}/{MANIFEST.name}", timeout=12) as response:
                            manifest = json.load(response)
                        if manifest == expected_manifest:
                            with urlopen(f"{SITE}/{APK.name}?v={code}", timeout=20) as response:
                                update_attachment = "attachment" in response.headers.get("Content-Disposition", "")
                                update_digest = hashlib.sha256(response.read()).digest()
                            if update_attachment and update_digest == expected_apk:
                                print(f"Render entrega Aula Clara {version} desde el QR y el aviso de actualización.")
                                return
        except (OSError, HTTPException, ValueError):
            pass
        if attempt < 15:
            time.sleep(10)
    raise RuntimeError(f"Render todavía no sirve el APK, el flyer y el aviso de Aula Clara {version}.")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=("prepare", "assets", "verify-public"))
    parser.add_argument("--tools", type=Path, help="Directorio de Android Build Tools")
    args = parser.parse_args()
    if args.action == "verify-public":
        verify_public()
    elif args.tools is None:
        parser.error("Se necesita --tools para verificar la firma y la versión del APK.")
    elif args.action == "prepare":
        prepare(args.tools)
    else:
        update_assets(args.tools)


if __name__ == "__main__":
    main()
