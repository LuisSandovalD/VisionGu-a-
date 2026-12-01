"""Complete an ignored .env after `neon env pull` without printing secrets."""

import secrets
import sys
from pathlib import Path
from urllib.parse import urlparse

ROOT = Path(__file__).resolve().parents[1]
ENV_FILE = ROOT / ".env"
NEON_ENV_FILE = ROOT / ".env.local"


def parse_env(text: str) -> dict[str, str]:
    result: dict[str, str] = {}
    for raw in text.splitlines():
        line = raw.strip()
        if line and not line.startswith("#") and "=" in line:
            key, value = line.split("=", 1)
            if len(value) >= 2 and value[0] == value[-1] and value[0] in {"'", '"'}:
                value = value[1:-1]
            result[key] = value
    return result


def main() -> None:
    source_file = ENV_FILE if ENV_FILE.exists() else NEON_ENV_FILE
    values = parse_env(source_file.read_text(encoding="utf-8")) if source_file.exists() else {}
    database_url = values.get("DATABASE_URL") or values.get("DATABASE_URL_UNPOOLED")
    if not database_url:
        raise RuntimeError("DATABASE_URL is missing; run `neon env pull` first")
    parsed = urlparse(database_url)
    configured = {
        "DATABASE_URL": values["DATABASE_URL"],
        **({"DATABASE_URL_UNPOOLED": values["DATABASE_URL_UNPOOLED"]} if "DATABASE_URL_UNPOOLED" in values else {}),
        "APP_TOKEN_PEPPER": values.get("APP_TOKEN_PEPPER") or secrets.token_hex(32),
        "GRAFANA_DB_USER": values.get("GRAFANA_DB_USER") or "visionguia_grafana",
        "GRAFANA_DB_PASSWORD": (
            secrets.token_urlsafe(32) if "--rotate-grafana" in sys.argv
            else values.get("GRAFANA_DB_PASSWORD") or secrets.token_urlsafe(32)
        ),
        "GRAFANA_ADMIN_USER": values.get("GRAFANA_ADMIN_USER") or "admin",
        "GRAFANA_ADMIN_PASSWORD": values.get("GRAFANA_ADMIN_PASSWORD") or secrets.token_urlsafe(24),
        "GRAFANA_DB_HOST": parsed.hostname or "",
        "GRAFANA_DB_PORT": str(parsed.port or 5432),
        "GRAFANA_DB_NAME": parsed.path.lstrip("/").split("?", 1)[0],
        "BACKEND_PORT": values.get("BACKEND_PORT") or "8000",
        "GRAFANA_PORT": next(
            (arg.split("=", 1)[1] for arg in sys.argv[1:] if arg.startswith("--grafana-port=")),
            values.get("GRAFANA_PORT") or "3000",
        ),
    }
    lines = [f"{key}={value}" for key, value in configured.items()]
    ENV_FILE.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print("Configured ignored .env without exposing credentials.")


if __name__ == "__main__":
    main()

