"""Real Neon/API/read-only-role smoke test. Test rows are removed on completion."""

import asyncio
import json
import re
import secrets
import sys
import uuid
from datetime import UTC, datetime
from pathlib import Path
from urllib.parse import urlsplit

import asyncpg
import httpx
from dotenv import dotenv_values

ROOT = Path(__file__).resolve().parents[2]
ENV = dotenv_values(ROOT / ".env")
TIME_FILTER = re.compile(r"\$__timeFilter\((\w+(?:\.\w+)?)\)")
TIME_GROUP = re.compile(r"\$__timeGroupAlias\((\w+(?:\.\w+)?), \$__interval\)")


def connection_options(url: str) -> dict:
    parsed = urlsplit(url)
    return {
        "host": parsed.hostname,
        "port": parsed.port or 5432,
        "user": parsed.username,
        "password": parsed.password,
        "database": parsed.path.lstrip("/"),
        "ssl": "require",
    }


async def verify_database(installation_id: str) -> None:
    owner_url = str(ENV.get("DATABASE_URL_UNPOOLED") or ENV["DATABASE_URL"])
    owner = await asyncpg.connect(**connection_options(owner_url))
    try:
        event_count = await owner.fetchval(
            "SELECT count(*) FROM telemetry_events WHERE installation_id=$1::uuid", installation_id
        )
        child_count = await owner.fetchval(
            """
            SELECT
              (SELECT count(*) FROM obstacle_events o JOIN telemetry_events e ON e.id=o.event_id
               WHERE e.installation_id=$1::uuid) +
              (SELECT count(*) FROM alert_events a JOIN telemetry_events e ON e.id=a.event_id
               WHERE e.installation_id=$1::uuid) +
              (SELECT count(*) FROM sos_events s JOIN telemetry_events e ON e.id=s.event_id
               WHERE e.installation_id=$1::uuid) +
              (SELECT count(*) FROM sensor_events s JOIN telemetry_events e ON e.id=s.event_id
               WHERE e.installation_id=$1::uuid) +
              (SELECT count(*) FROM device_health_events d JOIN telemetry_events e ON e.id=d.event_id
               WHERE e.installation_id=$1::uuid)
            """,
            installation_id,
        )
        assert event_count == 5
        assert child_count == 5

        readonly = await asyncpg.connect(
            host=str(ENV["GRAFANA_DB_HOST"]),
            port=int(str(ENV["GRAFANA_DB_PORT"])),
            user=str(ENV["GRAFANA_DB_USER"]),
            password=str(ENV["GRAFANA_DB_PASSWORD"]),
            database=str(ENV["GRAFANA_DB_NAME"]),
            ssl="require",
        )
        try:
            assert await readonly.fetchval("SELECT count(*) FROM telemetry_events") >= 5
            assert not await readonly.fetchval(
                "SELECT has_column_privilege(current_user, 'app_installations', 'token_hash', 'SELECT')"
            )
            try:
                await readonly.execute("DELETE FROM telemetry_events WHERE false")
            except asyncpg.InsufficientPrivilegeError:
                pass
            else:
                raise AssertionError("Grafana role unexpectedly has write privileges")
            for dashboard_file in sorted((ROOT / "grafana" / "dashboards").glob("*.json")):
                dashboard = json.loads(dashboard_file.read_text(encoding="utf-8"))
                for panel in dashboard["panels"]:
                    for target in panel["targets"]:
                        sql = TIME_FILTER.sub(
                            r"\1 BETWEEN now() - interval '1 hour' AND now()", target["rawSql"]
                        )
                        sql = TIME_GROUP.sub(r"date_trunc('minute', \1) AS time", sql)
                        assert await readonly.fetch(sql), panel["title"]
                print(f"{dashboard_file.stem}: {len(dashboard['panels'])} PostgreSQL panel queries passed.")
        finally:
            await readonly.close()
    finally:
        await owner.close()


async def assert_deleted(installation_id: str) -> None:
    owner_url = str(ENV.get("DATABASE_URL_UNPOOLED") or ENV["DATABASE_URL"])
    owner = await asyncpg.connect(**connection_options(owner_url))
    try:
        assert (
            await owner.fetchval("SELECT count(*) FROM app_installations WHERE id=$1::uuid", installation_id)
            == 0
        )
    finally:
        await owner.close()


def main() -> None:
    installation_id = str(uuid.uuid4())
    token = secrets.token_urlsafe(32)
    now = datetime.now(UTC).isoformat()
    headers = {"Authorization": f"Bearer {token}"}
    base_url = f"http://127.0.0.1:{ENV.get('BACKEND_PORT') or '8000'}"
    with httpx.Client(base_url=base_url, timeout=30) as client:
        health = client.get("/health")
        health.raise_for_status()
        registration = client.post(
            "/api/v1/installations",
            headers=headers,
            json={
                "installation_id": installation_id,
                "consent_version": "2026-11",
                "consented_at": now,
                "app_version": "smoke-test",
                "os_version": "test",
                "device_model": None,
            },
        )
        registration.raise_for_status()

        events = [
            (
                "obstacle_detection",
                "info",
                "camera_yolo",
                {"label": "persona", "confidence": 0.91, "direction": "front", "detection_count": 1},
            ),
            (
                "alert",
                "critical",
                "proximity_policy",
                {"kind": "proximity", "level": "critical", "distance_cm": 22.0, "acknowledged": False},
            ),
            ("sos", "critical", "emergency_manager", {"state": "confirmed"}),
            (
                "sensor",
                "info",
                "esp32_ble",
                {
                    "sensor_type": "ultrasonic",
                    "distance_cm": 22.0,
                    "angle_degrees": 0.0,
                    "confidence": 1.0,
                    "connection_state": "connected",
                },
            ),
            (
                "device_health",
                "info",
                "android_app",
                {
                    "battery_percent": 81,
                    "app_state": "foreground_home",
                    "sensor_connected": True,
                    "pending_sync_count": 4,
                    "network_type": "wifi",
                },
            ),
        ]
        batch = {
            "batch_id": str(uuid.uuid4()),
            "installation_id": installation_id,
            "app_version": "smoke-test",
            "events": [
                {
                    "id": str(uuid.uuid4()),
                    "event_type": kind,
                    "occurred_at": now,
                    "severity": severity,
                    "source": source,
                    "payload": payload,
                }
                for kind, severity, source, payload in events
            ],
        }
        unauthorized = client.post(
            "/api/v1/telemetry/batches",
            headers={"Authorization": f"Bearer {secrets.token_urlsafe(32)}"},
            json=batch,
        )
        assert unauthorized.status_code == 401
        first = client.post("/api/v1/telemetry/batches", headers=headers, json=batch)
        first.raise_for_status()
        assert first.json() == {"accepted": 5, "duplicates": 0}
        repeated = client.post("/api/v1/telemetry/batches", headers=headers, json=batch)
        repeated.raise_for_status()
        assert repeated.json() == {"accepted": 0, "duplicates": 5}

        try:
            asyncio.run(verify_database(installation_id))
            if "--grafana" in sys.argv:
                verify_grafana()
        finally:
            deleted = client.delete(f"/api/v1/installations/{installation_id}", headers=headers)
            assert deleted.status_code == 204

    asyncio.run(assert_deleted(installation_id))
    print("Smoke test passed: auth, Neon writes, idempotency, relations, read-only role, deletion.")


def verify_grafana() -> None:
    port = ENV.get("GRAFANA_PORT") or "3000"
    auth = (str(ENV["GRAFANA_ADMIN_USER"]), str(ENV["GRAFANA_ADMIN_PASSWORD"]))
    with httpx.Client(base_url=f"http://127.0.0.1:{port}", auth=auth, timeout=30) as grafana:
        for uid in ("visionguia-safety", "visionguia-operations"):
            response = grafana.get(f"/api/dashboards/uid/{uid}")
            response.raise_for_status()
            dashboard = response.json()["dashboard"]
            queries = [
                {
                    **target,
                    "refId": str(panel["id"]),
                    "datasource": panel["datasource"],
                    "intervalMs": 60_000,
                    "maxDataPoints": 500,
                }
                for panel in dashboard["panels"]
                for target in panel["targets"]
            ]
            response = grafana.post("/api/ds/query", json={"from": "now-1h", "to": "now", "queries": queries})
            results = response.json().get("results", {})
            for query in queries:
                result = results.get(query["refId"], {})
                assert not result.get("error"), (uid, query["refId"], result.get("error"))
                assert result.get("frames"), (uid, query["refId"], "missing frames")
                assert any(frame.get("data", {}).get("values", [[]])[0] for frame in result["frames"])
            response.raise_for_status()
            print(f"{dashboard['title']}: {len(queries)} panels returned data.")


if __name__ == "__main__":
    main()
