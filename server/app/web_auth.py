"""Browser-only user sessions, independent of mobile device credentials."""
import hmac
import logging
import os
from contextlib import closing, contextmanager
from urllib.parse import urlsplit

from fastapi import HTTPException, Request
from .db import connect
from .web_passwords import (
    DUMMY_SALT, TOKEN, csrf_for, new_session_token, normalize_login, password_hash,
    token_digest, verify_password,
)

logger = logging.getLogger(__name__)
COOKIE = "__Host-sms-read-panel"
SESSION_HOURS = 8
MAX_ATTEMPTS = 5


def panel_origin() -> str:
    origin = os.environ.get("PANEL_ORIGIN", "").rstrip("/")
    try:
        parsed = urlsplit(origin)
        if parsed.scheme != "https" or not parsed.hostname or parsed.username or parsed.password or parsed.path or parsed.query or parsed.fragment:
            raise ValueError()
        _ = parsed.port
    except ValueError:
        raise HTTPException(503, "HTTPS panel origin is not configured") from None
    return origin


def require_origin(request: Request):
    if request.headers.get("origin") != panel_origin() or request.headers.get("x-sms-panel") != "1":
        raise HTTPException(403, "Invalid panel origin")


@contextmanager
def web_transaction():
    try:
        with closing(connect()) as connection:
            try:
                cursor = connection.cursor()
                cursor.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
                yield cursor
                connection.commit()
            except Exception:
                connection.rollback()
                raise
    except HTTPException:
        raise
    except Exception:
        logger.error("Web panel transaction failed")
        raise HTTPException(503, "Temporary database failure") from None


def login_user(username: str, password: str):
    try:
        name = normalize_login(username)
    except ValueError:
        password_hash(password, DUMMY_SALT)
        return None
    with web_transaction() as cursor:
        # Credential lock serializes login failures, password resets, session creation and logout.
        cursor.execute(
            "SELECT UserId,PasswordSalt,PasswordHash,IsActive,FailedAttempts,LockedUntilUtc,SYSUTCDATETIME() "
            "FROM finance.WebCredential WITH (UPDLOCK,HOLDLOCK) WHERE LoginName=?", name
        )
        row = cursor.fetchone()
        if row is None or not row[3] or (row[5] is not None and row[5] > row[6]):
            password_hash(password, DUMMY_SALT)
            return None
        user_id = str(row[0]).lower()
        if not verify_password(password, bytes(row[1]), bytes(row[2])):
            attempts = 1 if row[5] is not None else min(MAX_ATTEMPTS, int(row[4]) + 1)
            cursor.execute(
                "UPDATE finance.WebCredential SET FailedAttempts=?,LockedUntilUtc="
                "CASE WHEN ? >= 5 THEN DATEADD(minute,15,SYSUTCDATETIME()) ELSE NULL END WHERE UserId=?",
                attempts, attempts, user_id
            )
            return None  # commit failure counters before the route returns a generic 401
        cursor.execute("UPDATE finance.WebCredential SET FailedAttempts=0,LockedUntilUtc=NULL WHERE UserId=?", user_id)
        cursor.execute("DELETE FROM finance.WebSession WHERE UserId=? AND ExpiresAtUtc<=SYSUTCDATETIME()", user_id)
        token = new_session_token()
        cursor.execute(
            "INSERT INTO finance.WebSession(TokenHash,UserId,ExpiresAtUtc) VALUES (?,?,DATEADD(hour,?,SYSUTCDATETIME()))",
            token_digest(token), user_id, SESSION_HOURS
        )
        return token, name


@contextmanager
def authenticated_web(request: Request, *, mutate=False):
    panel_origin()  # never activate the panel without an explicit HTTPS origin
    token = request.cookies.get(COOKIE, "")
    if not TOKEN.fullmatch(token):
        raise HTTPException(401, "Sign in required")
    if mutate:
        require_origin(request)
        supplied = request.headers.get("x-csrf-token", "")
        if not hmac.compare_digest(supplied.encode("utf-8"), csrf_for(token).encode("ascii")):
            raise HTTPException(403, "Invalid CSRF token")
    digest = token_digest(token)
    with web_transaction() as cursor:
        # Initial lookup is READ COMMITTED; then lock credential before session (same order as reset).
        cursor.execute("SELECT UserId FROM finance.WebSession WHERE TokenHash=?", digest)
        session = cursor.fetchone()
        if session is None:
            raise HTTPException(401, "Sign in required")
        user_id = str(session[0]).lower()
        cursor.execute("SELECT LoginName FROM finance.WebCredential WITH (UPDLOCK,HOLDLOCK) WHERE UserId=? AND IsActive=1", user_id)
        credential = cursor.fetchone()
        if credential is None:
            raise HTTPException(401, "Sign in required")
        cursor.execute(
            "SELECT 1 FROM finance.WebSession WITH (UPDLOCK,HOLDLOCK) "
            "WHERE TokenHash=? AND UserId=? AND ExpiresAtUtc>SYSUTCDATETIME()", digest, user_id
        )
        if cursor.fetchone() is None:
            raise HTTPException(401, "Sign in required")
        yield cursor, user_id, credential[0], token
