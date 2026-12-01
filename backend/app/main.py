import time
import uuid
from collections import defaultdict, deque
from datetime import UTC, datetime

from fastapi import Depends, FastAPI, Header, HTTPException, Request, status
from fastapi.exceptions import RequestValidationError
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import JSONResponse
from sqlalchemy import text, update
from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.ext.asyncio import AsyncSession

from app.config import get_settings
from app.database import get_session
from app.models import (
    AlertEvent,
    AppInstallation,
    DeviceHealthEvent,
    ObstacleEvent,
    SensorEvent,
    SosEvent,
    SyncBatch,
    TelemetryEvent,
)
from app.schemas import (
    HealthResponse,
    InstallationResponse,
    InstallationUpsert,
    TelemetryBatchIn,
    TelemetryBatchResponse,
    TelemetryEventIn,
)
from app.security import hash_installation_token, verify_installation_token

settings = get_settings()
app = FastAPI(
    title="VisionGuia API",
    version="1.0.0",
    docs_url="/docs" if settings.environment != "production" else None,
)
if settings.allowed_origins:
    app.add_middleware(
        CORSMiddleware,
        allow_origins=settings.allowed_origins,
        allow_credentials=False,
        allow_methods=["GET", "POST", "DELETE"],
        allow_headers=["Authorization", "Content-Type", "X-Request-ID"],
    )

registration_attempts: dict[str, deque[float]] = defaultdict(deque)


def bearer_token(authorization: str | None) -> str:
    if not authorization or not authorization.startswith("Bearer "):
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="Bearer token required")
    token = authorization.removeprefix("Bearer ").strip()
    if len(token) < 32 or len(token) > 256:
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="Invalid bearer token")
    return token


async def authenticate_installation(
    installation_id: uuid.UUID,
    token: str,
    session: AsyncSession,
) -> AppInstallation:
    installation = await session.get(AppInstallation, installation_id, with_for_update=True)
    if (
        installation is None
        or installation.revoked_at is not None
        or not verify_installation_token(token, installation.token_hash, settings.app_token_pepper)
    ):
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED, detail="Invalid installation credential"
        )
    return installation


@app.exception_handler(RequestValidationError)
async def invalid_input(request: Request, error: RequestValidationError) -> JSONResponse:
    return JSONResponse(status_code=422, content={"detail": "Invalid telemetry request"})


@app.middleware("http")
async def security_headers(request: Request, call_next):
    request_id = request.headers.get("x-request-id") or str(uuid.uuid4())
    response = await call_next(request)
    response.headers["X-Request-ID"] = request_id
    response.headers["X-Content-Type-Options"] = "nosniff"
    response.headers["Cache-Control"] = "no-store"
    return response


@app.get("/health", response_model=HealthResponse)
async def health(session: AsyncSession = Depends(get_session)) -> HealthResponse:
    await session.execute(text("SELECT 1"))
    return HealthResponse(status="ok", database="ok")


@app.post("/api/v1/installations", response_model=InstallationResponse)
async def register_installation(
    payload: InstallationUpsert,
    request: Request,
    authorization: str | None = Header(default=None),
    session: AsyncSession = Depends(get_session),
) -> InstallationResponse:
    client = request.client.host if request.client else "unknown"
    now_monotonic = time.monotonic()
    attempts = registration_attempts[client]
    while attempts and attempts[0] < now_monotonic - 60:
        attempts.popleft()
    if len(attempts) >= settings.registration_rate_limit_per_minute:
        raise HTTPException(
            status_code=status.HTTP_429_TOO_MANY_REQUESTS, detail="Registration rate limit exceeded"
        )
    attempts.append(now_monotonic)

    token = bearer_token(authorization)
    existing = await session.get(AppInstallation, payload.installation_id, with_for_update=True)
    registered = existing is None
    if existing is not None:
        await authenticate_installation(payload.installation_id, token, session)
        existing.consent_version = payload.consent_version
        existing.consented_at = payload.consented_at
        existing.app_version = payload.app_version
        existing.os_version = payload.os_version
        existing.device_model = payload.device_model
        existing.last_seen_at = datetime.now(UTC)
    else:
        session.add(
            AppInstallation(
                id=payload.installation_id,
                token_hash=hash_installation_token(token, settings.app_token_pepper),
                consent_version=payload.consent_version,
                consented_at=payload.consented_at,
                app_version=payload.app_version,
                os_version=payload.os_version,
                device_model=payload.device_model,
            )
        )
    await session.commit()
    return InstallationResponse(installation_id=payload.installation_id, registered=registered)


def child_values(event: TelemetryEventIn) -> tuple[type, dict]:
    payload = event.payload
    if event.event_type == "obstacle_detection":
        return ObstacleEvent, {
            "label": str(payload["label"])[:100],
            "confidence": float(payload["confidence"]),
            "direction": str(payload["direction"])[:16] if payload.get("direction") is not None else None,
            "distance_cm": float(payload["distance_cm"]) if payload.get("distance_cm") is not None else None,
            "detection_count": int(payload["detection_count"]),
        }
    if event.event_type == "alert":
        return AlertEvent, {
            "kind": str(payload["kind"])[:40],
            "level": str(payload["level"]),
            "distance_cm": float(payload["distance_cm"]) if payload.get("distance_cm") is not None else None,
            "acknowledged": bool(payload.get("acknowledged", False)),
        }
    if event.event_type == "sos":
        return SosEvent, {
            "state": str(payload["state"]),
            "failure_code": str(payload["failure_code"])[:80] if payload.get("failure_code") else None,
        }
    if event.event_type == "sensor":
        return SensorEvent, {
            "sensor_type": str(payload["sensor_type"])[:32],
            "distance_cm": float(payload["distance_cm"]) if payload.get("distance_cm") is not None else None,
            "angle_degrees": float(payload["angle_degrees"])
            if payload.get("angle_degrees") is not None
            else None,
            "confidence": float(payload["confidence"]) if payload.get("confidence") is not None else None,
            "connection_state": str(payload["connection_state"])[:40]
            if payload.get("connection_state")
            else None,
        }
    return DeviceHealthEvent, {
        "battery_percent": int(payload["battery_percent"])
        if payload.get("battery_percent") is not None
        else None,
        "app_state": str(payload["app_state"])[:32],
        "sensor_connected": bool(payload["sensor_connected"]),
        "pending_sync_count": int(payload["pending_sync_count"]),
        "network_type": str(payload["network_type"])[:24] if payload.get("network_type") else None,
    }


@app.post("/api/v1/telemetry/batches", response_model=TelemetryBatchResponse)
async def ingest_batch(
    payload: TelemetryBatchIn,
    authorization: str | None = Header(default=None),
    session: AsyncSession = Depends(get_session),
) -> TelemetryBatchResponse:
    if len(payload.events) > settings.max_events_per_batch:
        raise HTTPException(status_code=status.HTTP_413_REQUEST_ENTITY_TOO_LARGE, detail="Batch is too large")
    token = bearer_token(authorization)
    await authenticate_installation(payload.installation_id, token, session)

    batch_stmt = (
        insert(SyncBatch)
        .values(
            id=payload.batch_id,
            installation_id=payload.installation_id,
            event_count=len(payload.events),
            app_version=payload.app_version,
        )
        .on_conflict_do_nothing(index_elements=[SyncBatch.id])
    )
    await session.execute(batch_stmt)
    batch = await session.get(SyncBatch, payload.batch_id)
    if batch is None or batch.installation_id != payload.installation_id:
        raise HTTPException(status_code=409, detail="Batch identifier already in use")

    accepted = 0
    for event in payload.events:
        event_stmt = (
            insert(TelemetryEvent)
            .values(
                id=event.id,
                batch_id=payload.batch_id,
                installation_id=payload.installation_id,
                event_type=event.event_type,
                severity=event.severity,
                source=event.source,
                occurred_at=event.occurred_at,
                payload=event.payload,
            )
            .on_conflict_do_nothing(index_elements=[TelemetryEvent.id])
            .returning(TelemetryEvent.id)
        )
        inserted_id = (await session.execute(event_stmt)).scalar_one_or_none()
        if inserted_id is None:
            continue
        child_model, values = child_values(event)
        await session.execute(insert(child_model).values(event_id=inserted_id, **values))
        accepted += 1

    await session.execute(
        update(AppInstallation)
        .where(AppInstallation.id == payload.installation_id)
        .values(last_seen_at=datetime.now(UTC), app_version=payload.app_version)
    )
    await session.commit()
    return TelemetryBatchResponse(accepted=accepted, duplicates=len(payload.events) - accepted)


@app.delete("/api/v1/installations/{installation_id}", status_code=status.HTTP_204_NO_CONTENT)
async def delete_installation_data(
    installation_id: uuid.UUID,
    authorization: str | None = Header(default=None),
    session: AsyncSession = Depends(get_session),
) -> None:
    token = bearer_token(authorization)
    if await session.get(AppInstallation, installation_id, with_for_update=True) is None:
        return
    installation = await authenticate_installation(installation_id, token, session)
    await session.delete(installation)
    await session.commit()
