"""Trusted-server provisioning; password is never accepted in argv or printed."""
import argparse
import getpass
import sys
from uuid import UUID

from .app.web_auth import web_transaction
from .app.web_passwords import make_password, normalize_login


def provision(user_id: UUID, username: str, password: str, *, reset=False):
    name = normalize_login(username)
    salt, hashed = make_password(password)
    user = str(user_id)
    with web_transaction() as cursor:
        cursor.execute("SELECT 1 FROM finance.AppUser WHERE UserId=?", user)
        if cursor.fetchone() is None:
            raise ValueError("AppUser must be provisioned first")
        cursor.execute("SELECT LoginName FROM finance.WebCredential WITH (UPDLOCK,HOLDLOCK) WHERE UserId=?", user)
        previous = cursor.fetchone()
        if reset:
            if previous is None or previous[0] != name:
                raise ValueError("Reset requires the existing login name for this user")
            cursor.execute(
                "UPDATE finance.WebCredential SET PasswordSalt=?,PasswordHash=?,FailedAttempts=0,"
                "LockedUntilUtc=NULL WHERE UserId=?", salt, hashed, user
            )
            cursor.execute("DELETE FROM finance.WebSession WHERE UserId=?", user)
        else:
            if previous is not None:
                raise ValueError("This user already has a web login; use --reset only for a password reset")
            cursor.execute("SELECT 1 FROM finance.WebCredential WITH (UPDLOCK,HOLDLOCK) WHERE LoginName=?", name)
            if cursor.fetchone() is not None:
                raise ValueError("Login name is already registered")
            cursor.execute(
                "INSERT INTO finance.WebCredential(UserId,LoginName,PasswordSalt,PasswordHash) VALUES (?,?,?,?)",
                user, name, salt, hashed
            )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("user_id", type=UUID)
    parser.add_argument("username")
    parser.add_argument("--reset", action="store_true", help="Replace password and revoke every browser session")
    args = parser.parse_args()
    if not sys.stdin.isatty():
        parser.error("An interactive terminal is required for hidden password entry")
    password = getpass.getpass("Web password (hidden): ")
    if password != getpass.getpass("Repeat password (hidden): "):
        parser.error("Passwords do not match")
    try:
        provision(args.user_id, args.username, password, reset=args.reset)
    except Exception:
        parser.exit(1, "Web account provisioning failed; check user, login and database configuration.\n")
    print("Web login configured. No mobile device credentials changed.")


if __name__ == "__main__":
    main()
