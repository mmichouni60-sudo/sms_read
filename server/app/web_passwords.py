"""Versioned password hashing and opaque browser session primitives."""
import hashlib
import hmac
import re
import secrets

USERNAME = re.compile(r"[a-z0-9][a-z0-9._-]{2,31}\Z", re.ASCII)
TOKEN = re.compile(r"[A-Za-z0-9_-]{43}\Z", re.ASCII)
DUMMY_SALT = b"\0" * 16


def normalize_login(value: str) -> str:
    candidate = value.strip().lower()
    if not USERNAME.fullmatch(candidate):
        raise ValueError("Login name must contain 3-32 ASCII letters, digits, dot, underscore or hyphen")
    return candidate


def validate_new_password(password: str) -> None:
    if not 12 <= len(password) <= 128 or not password.strip() or "\0" in password:
        raise ValueError("Choose a password of 12-128 characters")


def password_hash(password: str, salt: bytes) -> bytes:
    # scrypt-v1 (32 MiB, three passes), no truncation, unique salts.
    return hashlib.scrypt(password.encode("utf-8"), salt=salt, n=2**15, r=8, p=3,
                          maxmem=64 * 1024 * 1024, dklen=32)


def make_password(password: str) -> tuple[bytes, bytes]:
    validate_new_password(password)
    salt = secrets.token_bytes(16)
    return salt, password_hash(password, salt)


def verify_password(password: str, salt: bytes, expected: bytes) -> bool:
    return hmac.compare_digest(password_hash(password, salt), expected)


def new_session_token() -> str:
    return secrets.token_urlsafe(32)


def token_digest(token: str) -> bytes:
    return hashlib.sha256(token.encode("ascii")).digest()


def csrf_for(token: str) -> str:
    # Domain-separated value derived from the random HttpOnly token; never expose the token.
    return hashlib.sha256(b"sms-read-panel-csrf-v1\0" + token.encode("ascii")).hexdigest()
