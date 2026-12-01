import uuid
from datetime import datetime

from sqlalchemy import (
    BigInteger,
    Boolean,
    CheckConstraint,
    DateTime,
    Float,
    ForeignKey,
    Index,
    Integer,
    LargeBinary,
    String,
    Text,
    UniqueConstraint,
    func,
    text,
)
from sqlalchemy.dialects.postgresql import JSONB, UUID
from sqlalchemy.orm import DeclarativeBase, Mapped, mapped_column


class Base(DeclarativeBase):
    pass


class AppInstallation(Base):
    __tablename__ = "app_installations"

    id: Mapped[uuid.UUID] = mapped_column(UUID(as_uuid=True), primary_key=True)
    token_hash: Mapped[bytes] = mapped_column(LargeBinary, nullable=False)
    consent_version: Mapped[str] = mapped_column(String(32), nullable=False)
    consented_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
    app_version: Mapped[str] = mapped_column(String(32), nullable=False)
    os_version: Mapped[str | None] = mapped_column(String(32))
    device_model: Mapped[str | None] = mapped_column(String(80))
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), server_default=func.now())
    last_seen_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), server_default=func.now())
    revoked_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True))


class SyncBatch(Base):
    __tablename__ = "sync_batches"
    __table_args__ = (
        CheckConstraint("event_count BETWEEN 0 AND 500", name="ck_sync_batches_event_count"),
        Index("ix_sync_batches_installation_received", "installation_id", text("received_at DESC")),
    )

    id: Mapped[uuid.UUID] = mapped_column(UUID(as_uuid=True), primary_key=True)
    installation_id: Mapped[uuid.UUID] = mapped_column(
        UUID(as_uuid=True), ForeignKey("app_installations.id", ondelete="CASCADE"), nullable=False
    )
    event_count: Mapped[int] = mapped_column(Integer, nullable=False)
    app_version: Mapped[str] = mapped_column(String(32), nullable=False)
    received_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), server_default=func.now())


class TelemetryEvent(Base):
    __tablename__ = "telemetry_events"
    __table_args__ = (
        CheckConstraint(
            "event_type IN ('obstacle_detection','alert','sos','sensor','device_health')",
            name="ck_telemetry_events_type",
        ),
        CheckConstraint("severity IN ('info','warning','critical')", name="ck_telemetry_events_severity"),
        Index("ix_telemetry_events_occurred", text("occurred_at DESC")),
        Index("ix_telemetry_events_type_occurred", "event_type", text("occurred_at DESC")),
        Index(
            "ix_telemetry_events_installation_occurred",
            "installation_id",
            text("occurred_at DESC"),
        ),
        Index("ix_telemetry_events_payload", "payload", postgresql_using="gin"),
    )

    id: Mapped[uuid.UUID] = mapped_column(UUID(as_uuid=True), primary_key=True)
    batch_id: Mapped[uuid.UUID] = mapped_column(
        UUID(as_uuid=True), ForeignKey("sync_batches.id", ondelete="CASCADE"), nullable=False
    )
    installation_id: Mapped[uuid.UUID] = mapped_column(
        UUID(as_uuid=True), ForeignKey("app_installations.id", ondelete="CASCADE"), nullable=False
    )
    event_type: Mapped[str] = mapped_column(String(32), nullable=False)
    severity: Mapped[str] = mapped_column(String(16), nullable=False)
    source: Mapped[str] = mapped_column(String(40), nullable=False)
    occurred_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
    received_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), server_default=func.now())
    payload: Mapped[dict] = mapped_column(JSONB, nullable=False, default=dict)


class ObstacleEvent(Base):
    __tablename__ = "obstacle_events"
    __table_args__ = (
        CheckConstraint("confidence BETWEEN 0 AND 1", name="ck_obstacle_events_confidence"),
        CheckConstraint("distance_cm IS NULL OR distance_cm >= 0", name="ck_obstacle_events_distance"),
        CheckConstraint("detection_count >= 1", name="ck_obstacle_events_count"),
        Index("ix_obstacle_events_label", "label"),
    )

    event_id: Mapped[uuid.UUID] = mapped_column(
        UUID(as_uuid=True), ForeignKey("telemetry_events.id", ondelete="CASCADE"), primary_key=True
    )
    label: Mapped[str] = mapped_column(String(100), nullable=False)
    confidence: Mapped[float] = mapped_column(Float, nullable=False)
    direction: Mapped[str | None] = mapped_column(String(16))
    distance_cm: Mapped[float | None] = mapped_column(Float)
    detection_count: Mapped[int] = mapped_column(Integer, nullable=False, default=1)


class AlertEvent(Base):
    __tablename__ = "alert_events"
    __table_args__ = (
        CheckConstraint("level IN ('warning','critical')", name="ck_alert_events_level"),
        CheckConstraint("distance_cm IS NULL OR distance_cm >= 0", name="ck_alert_events_distance"),
        Index("ix_alert_events_kind_level", "kind", "level"),
    )

    event_id: Mapped[uuid.UUID] = mapped_column(
        UUID(as_uuid=True), ForeignKey("telemetry_events.id", ondelete="CASCADE"), primary_key=True
    )
    kind: Mapped[str] = mapped_column(String(40), nullable=False)
    level: Mapped[str] = mapped_column(String(16), nullable=False)
    distance_cm: Mapped[float | None] = mapped_column(Float)
    acknowledged: Mapped[bool] = mapped_column(Boolean, nullable=False, default=False)


class SosEvent(Base):
    __tablename__ = "sos_events"
    __table_args__ = (
        CheckConstraint(
            "state IN ('requested','confirmed','countdown','sent','cancelled','failed')",
            name="ck_sos_events_state",
        ),
    )

    event_id: Mapped[uuid.UUID] = mapped_column(
        UUID(as_uuid=True), ForeignKey("telemetry_events.id", ondelete="CASCADE"), primary_key=True
    )
    state: Mapped[str] = mapped_column(String(16), nullable=False)
    failure_code: Mapped[str | None] = mapped_column(String(80))


class SensorEvent(Base):
    __tablename__ = "sensor_events"
    __table_args__ = (
        CheckConstraint("distance_cm IS NULL OR distance_cm >= 0", name="ck_sensor_events_distance"),
        CheckConstraint(
            "confidence IS NULL OR confidence BETWEEN 0 AND 1", name="ck_sensor_events_confidence"
        ),
        Index("ix_sensor_events_type", "sensor_type"),
    )

    event_id: Mapped[uuid.UUID] = mapped_column(
        UUID(as_uuid=True), ForeignKey("telemetry_events.id", ondelete="CASCADE"), primary_key=True
    )
    sensor_type: Mapped[str] = mapped_column(String(32), nullable=False)
    distance_cm: Mapped[float | None] = mapped_column(Float)
    angle_degrees: Mapped[float | None] = mapped_column(Float)
    confidence: Mapped[float | None] = mapped_column(Float)
    connection_state: Mapped[str | None] = mapped_column(String(40))


class DeviceHealthEvent(Base):
    __tablename__ = "device_health_events"
    __table_args__ = (
        CheckConstraint(
            "battery_percent IS NULL OR battery_percent BETWEEN 0 AND 100", name="ck_device_health_battery"
        ),
        CheckConstraint("pending_sync_count >= 0", name="ck_device_health_pending"),
    )

    event_id: Mapped[uuid.UUID] = mapped_column(
        UUID(as_uuid=True), ForeignKey("telemetry_events.id", ondelete="CASCADE"), primary_key=True
    )
    battery_percent: Mapped[int | None] = mapped_column(Integer)
    app_state: Mapped[str] = mapped_column(String(32), nullable=False)
    sensor_connected: Mapped[bool] = mapped_column(Boolean, nullable=False, default=False)
    pending_sync_count: Mapped[int] = mapped_column(Integer, nullable=False, default=0)
    network_type: Mapped[str | None] = mapped_column(String(24))


class ApiAuditEvent(Base):
    __tablename__ = "api_audit_events"
    __table_args__ = (
        Index("ix_api_audit_events_created", text("created_at DESC")),
        UniqueConstraint("request_id", name="uq_api_audit_events_request_id"),
    )

    id: Mapped[int] = mapped_column(BigInteger, primary_key=True, autoincrement=True)
    request_id: Mapped[uuid.UUID] = mapped_column(UUID(as_uuid=True), nullable=False)
    installation_id: Mapped[uuid.UUID | None] = mapped_column(UUID(as_uuid=True))
    action: Mapped[str] = mapped_column(String(40), nullable=False)
    status_code: Mapped[int] = mapped_column(Integer, nullable=False)
    detail: Mapped[str | None] = mapped_column(Text)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), server_default=func.now())
