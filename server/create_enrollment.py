"""Run on the trusted server: python -m server.create_enrollment USER_UUID."""
import argparse
import secrets
from uuid import UUID
from .app.db import connect
from .app.device_auth import digest

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("user_id", type=UUID)
    args = parser.parse_args()
    token = secrets.token_urlsafe(48)
    with connect() as connection:
        cursor = connection.cursor()
        cursor.execute("INSERT INTO finance.DeviceEnrollment(TokenHash,UserId,ExpiresAtUtc) VALUES (?,?,DATEADD(minute,15,SYSUTCDATETIME()))", digest(token), str(args.user_id))
        connection.commit()
    print(token)

if __name__ == "__main__":
    main()
