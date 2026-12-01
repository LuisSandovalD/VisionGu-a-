import uuid
from datetime import UTC, datetime, timedelta
from typing import Literal

from pydantic import BaseModel, ConfigDict, Field, field_validator, model_validator


class StrictPayload(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True, allow_inf_nan=False)


class InstallationUpsert(BaseModel):
    model_config = ConfigDict(extra="forbid")
    installation_id: uuid.UUID
    consent_version: str = Field(pattern=r"^[0-9]{4}-[0-9]{2}$", max_length=32)
    consented_at: datetime
    app_version: str = Field(min_length=1, max_length=32)
    os_version: str | None = Field(default=None, max_length=32)
    device_model: None = None

    @field_validator("consented_at")
    @classmethod
    def consent_not_in_future(cls, value: datetime) -> datetime:
        if value.tzinfo is None:
            raise ValueError("consented_at must include a timezone")
        if value > datetime.now(UTC) + timedelta(minutes=5):
            raise ValueError("consented_at cannot be in the future")
        return value


class InstallationResponse(BaseModel):
    installation_id: uuid.UUID
    registered: bool


EventType = Literal["obstacle_detection", "alert", "sos", "sensor", "device_health"]
Severity = Literal["info", "warning", "critical"]


class ObstaclePayload(StrictPayload):
    label: str = Field(min_length=1, max_length=100, pattern=r"^[^\W\d_][\w -]*$")
    confidence: float = Field(ge=0, le=1)
    direction: Literal["left", "front", "right"] | None = None
    distance_cm: float | None = Field(default=None, ge=0, le=10_000)
    detection_count: int = Field(ge=1, le=10_000)


class AlertPayload(StrictPayload):
    kind: Literal["proximity"]
    level: Literal["warning", "critical"]
    distance_cm: float | None = Field(default=None, ge=0, le=10_000)
    acknowledged: bool = False


class SosPayload(StrictPayload):
    state: Literal["requested", "confirmed", "countdown", "sent", "cancelled", "failed"]
    failure_code: Literal["sos_failed"] | None = None


class SensorPayload(StrictPayload):
    sensor_type: Literal["connection", "ultrasonic", "tof", "imu", "camera_depth"]
    distance_cm: float | None = Field(default=None, ge=0, le=10_000)
    angle_degrees: float | None = Field(default=None, ge=-360, le=360)
    confidence: float | None = Field(default=None, ge=0, le=1)
    connection_state: str | None = Field(default=None, max_length=40, pattern=r"^[a-z_]+$")


class DeviceHealthPayload(StrictPayload):
    battery_percent: int | None = Field(default=None, ge=0, le=100)
    app_state: Literal["consent_enabled", "foreground_home", "foreground_settings", "background"]
    sensor_connected: bool
    pending_sync_count: int = Field(ge=0, le=1_000_000)
    network_type: Literal["none", "wifi", "cellular", "ethernet", "other"] | None = None


PAYLOADS = {
    "obstacle_detection": ("camera_yolo", ObstaclePayload),
    "alert": ("proximity_policy", AlertPayload),
    "sos": ("emergency_manager", SosPayload),
    "sensor": ("esp32_ble", SensorPayload),
    "device_health": ("android_app", DeviceHealthPayload),
}


class TelemetryEventIn(BaseModel):
    model_config = ConfigDict(extra="forbid")
    id: uuid.UUID
    event_type: EventType
    occurred_at: datetime
    severity: Severity = "info"
    source: str = Field(min_length=1, max_length=40)
    payload: dict = Field(default_factory=dict)

    @model_validator(mode="after")
    def validate_payload(self) -> "TelemetryEventIn":
        if self.occurred_at.tzinfo is None:
            raise ValueError("occurred_at must include a timezone")
        now = datetime.now(UTC)
        if self.occurred_at > now + timedelta(minutes=5) or self.occurred_at < now - timedelta(days=30):
            raise ValueError("occurred_at is outside the accepted 30-day window")
        source, payload_model = PAYLOADS[self.event_type]
        if self.source != source:
            raise ValueError("source does not match event type")
        self.payload = payload_model.model_validate(self.payload).model_dump()
        return self


class TelemetryBatchIn(BaseModel):
    model_config = ConfigDict(extra="forbid")
    batch_id: uuid.UUID
    installation_id: uuid.UUID
    app_version: str = Field(min_length=1, max_length=32)
    events: list[TelemetryEventIn] = Field(min_length=1, max_length=100)

    @model_validator(mode="after")
    def unique_event_ids(self) -> "TelemetryBatchIn":
        ids = [event.id for event in self.events]
        if len(ids) != len(set(ids)):
            raise ValueError("event ids must be unique within a batch")
        return self


class TelemetryBatchResponse(BaseModel):
    accepted: int
    duplicates: int


class HealthResponse(BaseModel):
    status: Literal["ok"]
    database: Literal["ok"]
