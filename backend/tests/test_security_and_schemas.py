import secrets
import uuid
from datetime import UTC, datetime

import pytest
from pydantic import ValidationError

from app.schemas import TelemetryBatchIn
from app.security import hash_installation_token, verify_installation_token


def test_installation_tokens_are_hmac_hashed_and_verified() -> None:
    token = secrets.token_urlsafe(32)
    pepper = secrets.token_hex(32)
    digest = hash_installation_token(token, pepper)
    assert token.encode() not in digest
    assert verify_installation_token(token, digest, pepper)
    assert not verify_installation_token(token + "x", digest, pepper)


def test_valid_privacy_safe_batch() -> None:
    batch = TelemetryBatchIn.model_validate(
        {
            "batch_id": str(uuid.uuid4()),
            "installation_id": str(uuid.uuid4()),
            "app_version": "0.1.0",
            "events": [
                {
                    "id": str(uuid.uuid4()),
                    "event_type": "alert",
                    "occurred_at": datetime.now(UTC).isoformat(),
                    "severity": "critical",
                    "source": "proximity_policy",
                    "payload": {"kind": "proximity", "level": "critical", "distance_cm": 19.0},
                }
            ],
        }
    )
    assert batch.events[0].payload["distance_cm"] == 19.0


def test_rejects_missing_type_specific_fields() -> None:
    with pytest.raises(ValidationError):
        TelemetryBatchIn.model_validate(
            {
                "batch_id": str(uuid.uuid4()),
                "installation_id": str(uuid.uuid4()),
                "app_version": "0.1.0",
                "events": [
                    {
                        "id": str(uuid.uuid4()),
                        "event_type": "sos",
                        "occurred_at": datetime.now(UTC).isoformat(),
                        "source": "emergency_manager",
                        "payload": {},
                    }
                ],
            }
        )
