"""Download and verify the supported Windows build that includes PostgreSQL in-process."""

import hashlib
import shutil
import subprocess
import tarfile
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

VERSION = "12.4.16"
SIZE = 281_295_346
SHA256 = "da02d3a94c98ef8b934fa08932125c60f32914b1df5b2c0f36698aad7700b796"
URL = (
    "https://dl.grafana.com/grafana/release/12.4.16/"
    "grafana_12.4.16_45404061325_windows_amd64.tar.gz"
)
RUNTIME = Path(__file__).resolve().parents[1] / "grafana" / "data" / "runtime"
ARCHIVE = RUNTIME / f"grafana-{VERSION}.tar.gz"
INSTALLATION = RUNTIME / f"grafana-{VERSION}"
MARKER = INSTALLATION / ".visionguia-install-complete"
CHUNK_SIZE = 8 * 1024 * 1024


def fetch_part(start: int, parts: Path) -> Path:
    end = min(start + CHUNK_SIZE, SIZE)
    path = parts / f"{start:09d}.part"
    for _ in range(8):
        length = path.stat().st_size if path.exists() else 0
        if length == end - start:
            return path
        if length > end - start:
            path.unlink()
            length = 0
        with path.open("ab") as output:
            subprocess.run(
                [
                    "curl.exe", "-fsSL", "--connect-timeout", "12", "--max-time", "45",
                    "--range", f"{start + length}-{end - 1}", URL,
                ],
                stdout=output,
                stderr=subprocess.DEVNULL,
                check=False,
            )
    raise RuntimeError(f"Grafana archive download stalled at byte {start}")


def archive_valid() -> bool:
    if not ARCHIVE.exists() or ARCHIVE.stat().st_size != SIZE:
        return False
    with ARCHIVE.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest() == SHA256


def main() -> None:
    if MARKER.exists() and (INSTALLATION / "bin" / "grafana.exe").exists():
        return
    RUNTIME.mkdir(parents=True, exist_ok=True)
    if not archive_valid():
        parts = RUNTIME / f"grafana-{VERSION}-parts"
        parts.mkdir(exist_ok=True)
        with ThreadPoolExecutor(max_workers=20) as workers:
            paths = list(workers.map(lambda start: fetch_part(start, parts), range(0, SIZE, CHUNK_SIZE)))
        with ARCHIVE.open("wb") as dest:
            for path in paths:
                with path.open("rb") as source:
                    shutil.copyfileobj(source, dest)
        if not archive_valid():
            raise RuntimeError("Grafana archive failed its official SHA-256 check")
        for path in paths:
            path.unlink()
        parts.rmdir()
    with tarfile.open(ARCHIVE, "r:gz") as archive:
        archive.extractall(RUNTIME, filter="data")
    if not (INSTALLATION / "bin" / "grafana.exe").is_file():
        raise RuntimeError("Grafana executable missing from the verified archive")
    MARKER.touch()
    print(f"Grafana OSS {VERSION} installed for VisionGuía.")


if __name__ == "__main__":
    main()
