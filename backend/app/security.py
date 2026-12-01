import hashlib
import hmac


def hash_installation_token(token: str, pepper: str) -> bytes:
    return hmac.new(pepper.encode("utf-8"), token.encode("utf-8"), hashlib.sha256).digest()


def verify_installation_token(token: str, expected_hash: bytes, pepper: str) -> bool:
    return hmac.compare_digest(hash_installation_token(token, pepper), expected_hash)
