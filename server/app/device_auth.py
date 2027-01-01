import hashlib
import os
import secrets
from datetime import datetime, timedelta, timezone
from uuid import UUID
import jwt
from fastapi import APIRouter, HTTPException
from pydantic import BaseModel, Field
from .db import connect

router = APIRouter(prefix="/v1/auth/device")

class Enrollment(BaseModel):
    device_id: UUID
    enrollment_token: str = Field(min_length=32, max_length=256)

class Refresh(BaseModel):
    device_id: UUID
    refresh_token: str = Field(min_length=32, max_length=256)

def digest(token):
    return hashlib.sha256(token.encode("utf-8")).digest()

def issue(cursor, user_id, device_id):
    now = datetime.now(timezone.utc)
    private_key = os.environ["JWT_PRIVATE_KEY_PEM"].replace("\\n", "\n")
    access = jwt.encode({
        "sub": str(user_id), "device_id": str(device_id),
        "iss": "sms-read", "aud": "sms-read-api",
        "iat": now, "exp": now + timedelta(minutes=15)
    }, private_key, algorithm="RS256")
    refresh = secrets.token_urlsafe(48)
    cursor.execute(
        "INSERT INTO finance.DeviceRefresh(TokenHash,DeviceId,ExpiresAtUtc) VALUES (?, ?, DATEADD(day,30,SYSUTCDATETIME()))",
        digest(refresh), str(device_id)
    )
    return {"access_token": access, "refresh_token": refresh, "token_type": "bearer", "expires_in": 900}

@router.post("/register")
def register(payload: Enrollment):
    with connect() as connection:
        cursor = connection.cursor()
        cursor.execute("SET TRANSACTION ISOLATION LEVEL SERIALIZABLE")
        cursor.execute("""SELECT UserId FROM finance.DeviceEnrollment WITH (UPDLOCK,HOLDLOCK)
            WHERE TokenHash=? AND UsedAtUtc IS NULL AND ExpiresAtUtc>SYSUTCDATETIME()""", digest(payload.enrollment_token))
        row = cursor.fetchone()
        if row is None:
            raise HTTPException(401, "Invalid enrollment")
        user_id = row[0]
        cursor.execute("SELECT 1 FROM finance.Device WITH (UPDLOCK,HOLDLOCK) WHERE DeviceId=?", str(payload.device_id))
        if cursor.fetchone():
            raise HTTPException(409, "Device already registered")
        cursor.execute("INSERT INTO finance.Device(DeviceId,UserId) VALUES (?,?)", str(payload.device_id), str(user_id))
        cursor.execute("UPDATE finance.DeviceEnrollment SET UsedAtUtc=SYSUTCDATETIME() WHERE TokenHash=?", digest(payload.enrollment_token))
        result = issue(cursor, user_id, payload.device_id)
        connection.commit()
        return result

@router.post("/refresh")
def refresh(payload: Refresh):
    with connect() as connection:
        cursor = connection.cursor()
        cursor.execute("SET TRANSACTION ISOLATION LEVEL SERIALIZABLE")
        cursor.execute("""SELECT d.UserId FROM finance.DeviceRefresh r WITH (UPDLOCK,HOLDLOCK)
            JOIN finance.Device d WITH (UPDLOCK,HOLDLOCK) ON d.DeviceId=r.DeviceId
            WHERE r.TokenHash=? AND r.DeviceId=? AND r.UsedAtUtc IS NULL
            AND r.ExpiresAtUtc>SYSUTCDATETIME() AND d.RevokedAtUtc IS NULL""",
            digest(payload.refresh_token), str(payload.device_id))
        row = cursor.fetchone()
        if row is None:
            raise HTTPException(401, "Invalid refresh credential")
        cursor.execute("UPDATE finance.DeviceRefresh SET UsedAtUtc=SYSUTCDATETIME() WHERE TokenHash=?", digest(payload.refresh_token))
        result = issue(cursor, row[0], payload.device_id)
        connection.commit()
        return result
