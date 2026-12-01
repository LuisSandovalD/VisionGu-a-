"""Initial privacy-preserving telemetry schema.

Revision ID: 0001
Revises: None
"""

from alembic import op

revision = "0001"
down_revision = None
branch_labels = None
depends_on = None


def upgrade() -> None:
    sql = """
        CREATE TABLE app_installations (
            id uuid PRIMARY KEY,
            token_hash bytea NOT NULL,
            consent_version varchar(32) NOT NULL,
            consented_at timestamptz NOT NULL,
            app_version varchar(32) NOT NULL,
            os_version varchar(32),
            device_model varchar(80),
            created_at timestamptz NOT NULL DEFAULT now(),
            last_seen_at timestamptz NOT NULL DEFAULT now(),
            revoked_at timestamptz
        );

        CREATE TABLE sync_batches (
            id uuid PRIMARY KEY,
            installation_id uuid NOT NULL REFERENCES app_installations(id) ON DELETE CASCADE,
            event_count integer NOT NULL CONSTRAINT ck_sync_batches_event_count CHECK (event_count BETWEEN 0 AND 500),
            app_version varchar(32) NOT NULL,
            received_at timestamptz NOT NULL DEFAULT now()
        );
        CREATE INDEX ix_sync_batches_installation_received ON sync_batches (installation_id, received_at DESC);

        CREATE TABLE telemetry_events (
            id uuid PRIMARY KEY,
            batch_id uuid NOT NULL REFERENCES sync_batches(id) ON DELETE CASCADE,
            installation_id uuid NOT NULL REFERENCES app_installations(id) ON DELETE CASCADE,
            event_type varchar(32) NOT NULL CONSTRAINT ck_telemetry_events_type CHECK
                (event_type IN ('obstacle_detection','alert','sos','sensor','device_health')),
            severity varchar(16) NOT NULL CONSTRAINT ck_telemetry_events_severity CHECK
                (severity IN ('info','warning','critical')),
            source varchar(40) NOT NULL,
            occurred_at timestamptz NOT NULL,
            received_at timestamptz NOT NULL DEFAULT now(),
            payload jsonb NOT NULL DEFAULT '{}'::jsonb
        );
        CREATE INDEX ix_telemetry_events_occurred ON telemetry_events (occurred_at DESC);
        CREATE INDEX ix_telemetry_events_type_occurred ON telemetry_events (event_type, occurred_at DESC);
        CREATE INDEX ix_telemetry_events_installation_occurred ON telemetry_events (installation_id, occurred_at DESC);
        CREATE INDEX ix_telemetry_events_payload ON telemetry_events USING gin (payload);

        CREATE TABLE obstacle_events (
            event_id uuid PRIMARY KEY REFERENCES telemetry_events(id) ON DELETE CASCADE,
            label varchar(100) NOT NULL,
            confidence double precision NOT NULL CONSTRAINT ck_obstacle_events_confidence CHECK (confidence BETWEEN 0 AND 1),
            direction varchar(16),
            distance_cm double precision CONSTRAINT ck_obstacle_events_distance CHECK (distance_cm IS NULL OR distance_cm >= 0),
            detection_count integer NOT NULL DEFAULT 1 CONSTRAINT ck_obstacle_events_count CHECK (detection_count >= 1)
        );
        CREATE INDEX ix_obstacle_events_label ON obstacle_events (label);

        CREATE TABLE alert_events (
            event_id uuid PRIMARY KEY REFERENCES telemetry_events(id) ON DELETE CASCADE,
            kind varchar(40) NOT NULL,
            level varchar(16) NOT NULL CONSTRAINT ck_alert_events_level CHECK (level IN ('warning','critical')),
            distance_cm double precision CONSTRAINT ck_alert_events_distance CHECK (distance_cm IS NULL OR distance_cm >= 0),
            acknowledged boolean NOT NULL DEFAULT false
        );
        CREATE INDEX ix_alert_events_kind_level ON alert_events (kind, level);

        CREATE TABLE sos_events (
            event_id uuid PRIMARY KEY REFERENCES telemetry_events(id) ON DELETE CASCADE,
            state varchar(16) NOT NULL CONSTRAINT ck_sos_events_state CHECK
                (state IN ('requested','confirmed','countdown','sent','cancelled','failed')),
            failure_code varchar(80)
        );

        CREATE TABLE sensor_events (
            event_id uuid PRIMARY KEY REFERENCES telemetry_events(id) ON DELETE CASCADE,
            sensor_type varchar(32) NOT NULL,
            distance_cm double precision CONSTRAINT ck_sensor_events_distance CHECK (distance_cm IS NULL OR distance_cm >= 0),
            angle_degrees double precision,
            confidence double precision CONSTRAINT ck_sensor_events_confidence CHECK (confidence IS NULL OR confidence BETWEEN 0 AND 1),
            connection_state varchar(40)
        );
        CREATE INDEX ix_sensor_events_type ON sensor_events (sensor_type);

        CREATE TABLE device_health_events (
            event_id uuid PRIMARY KEY REFERENCES telemetry_events(id) ON DELETE CASCADE,
            battery_percent integer CONSTRAINT ck_device_health_battery CHECK (battery_percent IS NULL OR battery_percent BETWEEN 0 AND 100),
            app_state varchar(32) NOT NULL,
            sensor_connected boolean NOT NULL DEFAULT false,
            pending_sync_count integer NOT NULL DEFAULT 0 CONSTRAINT ck_device_health_pending CHECK (pending_sync_count >= 0),
            network_type varchar(24)
        );

        CREATE TABLE api_audit_events (
            id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
            request_id uuid NOT NULL CONSTRAINT uq_api_audit_events_request_id UNIQUE,
            installation_id uuid,
            action varchar(40) NOT NULL,
            status_code integer NOT NULL,
            detail text,
            created_at timestamptz NOT NULL DEFAULT now()
        );
        CREATE INDEX ix_api_audit_events_created ON api_audit_events (created_at DESC);
        """
    for statement in sql.split(";"):
        if statement.strip():
            op.execute(statement)


def downgrade() -> None:
    sql = """
        DROP TABLE api_audit_events;
        DROP TABLE device_health_events;
        DROP TABLE sensor_events;
        DROP TABLE sos_events;
        DROP TABLE alert_events;
        DROP TABLE obstacle_events;
        DROP TABLE telemetry_events;
        DROP TABLE sync_batches;
        DROP TABLE app_installations;
        """
    for statement in sql.split(";"):
        if statement.strip():
            op.execute(statement)

