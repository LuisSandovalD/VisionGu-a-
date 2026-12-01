import asyncio
import re
import sys

from dotenv import dotenv_values
from sqlalchemy import text
from sqlalchemy.ext.asyncio import create_async_engine

from app.config import get_settings

SAFE_ROLE = re.compile(r"^[a-z_][a-z0-9_]{0,62}$")


async def main() -> None:
    settings = get_settings()
    database_url = settings.async_database_url
    environment = dotenv_values("../.env")
    role = str(environment.get("GRAFANA_DB_USER") or "visionguia_grafana")
    password = environment.get("GRAFANA_DB_PASSWORD")
    if not isinstance(password, str) or not password:
        raise RuntimeError("GRAFANA_DB_PASSWORD is missing")
    if not SAFE_ROLE.fullmatch(role):
        raise ValueError("GRAFANA_DB_USER is not a safe PostgreSQL role name")
    escaped_password = password.replace("'", "''")
    engine = create_async_engine(database_url, hide_parameters=True)
    async with engine.begin() as connection:
        exists = (
            await connection.execute(text("SELECT 1 FROM pg_roles WHERE rolname = :role"), {"role": role})
        ).scalar()
        if exists:
            await connection.execute(
                text(
                    f"ALTER ROLE \"{role}\" WITH LOGIN PASSWORD '{escaped_password}'"
                )
            )
        else:
            await connection.execute(
                text(
                    f"CREATE ROLE \"{role}\" WITH LOGIN PASSWORD '{escaped_password}' "
                    "NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT"
                )
            )
        await connection.execute(text(f'GRANT CONNECT ON DATABASE visionguia TO "{role}"'))
        await connection.execute(text(f'GRANT USAGE ON SCHEMA public TO "{role}"'))
        await connection.execute(
            text(f'ALTER DEFAULT PRIVILEGES IN SCHEMA public REVOKE SELECT ON TABLES FROM "{role}"')
        )
        await connection.execute(text(f'REVOKE ALL ON ALL TABLES IN SCHEMA public FROM "{role}"'))
        dashboard_tables = (
            "sync_batches, telemetry_events, obstacle_events, alert_events, "
            "sos_events, sensor_events, device_health_events"
        )
        await connection.execute(text(f'GRANT SELECT ON {dashboard_tables} TO "{role}"'))
        await connection.execute(text(f'GRANT SELECT (revoked_at) ON app_installations TO "{role}"'))
    await engine.dispose()
    print("Grafana read-only role provisioned.")


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except Exception as error:
        sys.exit(f"Unable to provision Grafana role ({type(error).__name__}).")
