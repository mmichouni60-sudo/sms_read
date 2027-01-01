"""Fresh, isolated SMS Read instance setup (Windows or Linux; never updates existing databases)."""
import argparse
from contextlib import closing
import getpass
import ipaddress
import json
import os
from pathlib import Path
import re
import secrets
import ssl
import sys
import tempfile
from urllib.parse import urlsplit
from uuid import UUID, uuid4

import pyodbc
from cryptography.fernet import Fernet
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from .app.web_passwords import make_password, normalize_login
from .private_tls import prepare_private_tls

ROOT = Path(__file__).resolve().parents[1]
MIGRATIONS = (
    "001_initial.sql", "002_device_credentials.sql", "003_account_confirmation.sql",
    "004_account_correction.sql", "005_refah_bank.sql", "006_user_sms_template_profile.sql",
    "007_web_panel.sql", "008_private_bank_catalog.sql",
)
DB_NAME = re.compile(r"sms_read_[a-z0-9_]{1,48}", re.ASCII | re.IGNORECASE)
LOGIN_NAME = re.compile(r"sms_read_app_[a-f0-9]{16}")
REQUIRED = {"db_name", "sql_dsn", "jwt_private", "jwt_public", "fernet_key", "user_id", "network"}
LAN_NETWORKS = tuple(ipaddress.ip_network(n) for n in ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16"))


def default_config():
    home = Path(os.environ["LOCALAPPDATA"]) if os.name == "nt" else Path.home() / ".config"
    return home / "SMSRead" / "instance.json"


def config_path(value=None):
    path = Path(value or default_config()).expanduser().resolve()
    if path == ROOT or ROOT in path.parents:
        raise ValueError("Keep the instance configuration outside the source repository")
    return path


def database_name(value):
    if not DB_NAME.fullmatch(value):
        raise ValueError("New database name must start SMS_Read_ and contain only ASCII letters, digits or underscore")
    return value


def quote_odbc(value):
    if not value or any(ord(c) < 32 or ord(c) == 127 for c in value):
        raise ValueError("Invalid SQL connection field")
    return "{" + value.replace("}", "}}") + "}"


def local_sql(server):
    return bool(re.fullmatch(r"(?:localhost|127\.0\.0\.1|\.|\(local\))(?:\\[A-Za-z0-9_]+|,[0-9]{1,5})?", server, re.I))


def dsn(server, database, *, username=None, password=None, local_trust=False):
    if local_trust and not local_sql(server):
        raise ValueError("Local development certificate exception is limited to loopback SQL Server")
    result = ("Driver={ODBC Driver 18 for SQL Server};Server=" + quote_odbc(server)
              + ";Database=" + quote_odbc(database) + ";Encrypt=yes;TrustServerCertificate="
              + ("yes" if local_trust else "no") + ";")
    if username is None:
        if password is not None:
            raise ValueError("Unexpected password")
        return result + "Trusted_Connection=yes;"
    return result + "UID=" + quote_odbc(username) + ";PWD=" + quote_odbc(password) + ";"


def network_settings(mode="local", *, origin=None, port=None, listen=None, cert=None, key=None):
    # Local and external proxy modes never listen directly on network interfaces.
    if mode not in {"local", "lan", "external"}:
        raise ValueError("Unknown network mode")
    port = (8443 if mode == "lan" else 8000) if port is None else port
    if type(port) is not int or not 1024 <= port <= 65535:
        raise ValueError("Choose an unprivileged port between 1024 and 65535")
    if mode == "local":
        if any(x is not None for x in (origin, listen, cert, key)):
            raise ValueError("Local mode is loopback-only; no HTTPS origin")
        return {"mode": mode, "port": port, "origin": None, "listen": "127.0.0.1",
                "cert": None, "key": None}
    if not origin or any(c.isspace() or ord(c) < 32 for c in origin) or "\\" in origin:
        raise ValueError("Enter an exact HTTPS origin")
    url = urlsplit(origin)
    if (url.scheme != "https" or not url.hostname or url.username or url.password or
            url.path not in ("", "/") or url.query or url.fragment or not url.netloc.isascii()):
        raise ValueError("Origin must be HTTPS without credentials, path or query")
    origin = origin.rstrip("/")
    origin_port = 443 if url.port is None else url.port
    if not 1 <= origin_port <= 65535:
        raise ValueError("Invalid origin port")
    if mode == "external":
        if any(x is not None for x in (listen, cert, key)):
            raise ValueError("External mode uses a separate HTTPS gateway; API remains on loopback")
        return {"mode": mode, "port": port, "origin": origin, "listen": "127.0.0.1",
                "cert": None, "key": None}
    try:
        addr = ipaddress.IPv4Address(listen)
    except (ValueError, TypeError):
        raise ValueError("LAN mode requires a specific private IPv4 interface") from None
    if not any(addr in subnet for subnet in LAN_NETWORKS) or origin_port != port:
        raise ValueError("LAN mode requires RFC1918 IP and matching HTTPS origin port")
    if not cert or not key:
        raise ValueError("LAN mode requires a trusted TLS certificate and matching private key")
    cert, key = str(Path(cert).resolve()), str(Path(key).resolve())
    # Fails before saving configuration if certificate/key cannot be loaded.
    ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER).load_cert_chain(cert, key, password=lambda: "")
    return {"mode": mode, "port": port, "origin": origin, "listen": str(addr),
            "cert": cert, "key": key}


def validated_network(value):
    if set(value) != {"mode", "port", "origin", "listen", "cert", "key"}:
        raise ValueError("Invalid network settings")
    mode = value["mode"]
    if mode != "lan" and value["listen"] != "127.0.0.1":
        raise ValueError("Loopback required")
    return network_settings(mode, origin=value["origin"], port=value["port"],
                            listen=value["listen"] if mode == "lan" else None,
                            cert=value["cert"], key=value["key"])


def load_instance(path):
    value = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(value, dict) or set(value) != REQUIRED:
        raise ValueError("Invalid instance configuration")
    database_name(value["db_name"])
    UUID(value["user_id"])
    Fernet(value["fernet_key"].encode("ascii"))
    value["network"] = validated_network(value["network"])
    return value


def write_instance(path, value, *, replace=False):
    path.parent.mkdir(parents=True, mode=0o700, exist_ok=True)
    data = json.dumps(value, ensure_ascii=False, indent=2) + "\n"
    if not replace:
        # Exclusive create: an existing installation must never lose its keys.
        with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600),
                       "w", encoding="utf-8") as file:
            file.write(data)
            file.flush()
            os.fsync(file.fileno())
        return
    if not path.is_file():
        raise ValueError("Installation not found")
    fd, name = tempfile.mkstemp(prefix=".instance-", dir=path.parent)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as file:
            file.write(data)
            file.flush()
            os.fsync(file.fileno())
        os.replace(name, path)
    finally:
        if os.path.exists(name):
            os.unlink(name)


def check_admin(cur, name, login):
    if tuple(cur.execute("SELECT DB_NAME(), IS_SRVROLEMEMBER('sysadmin')").fetchone()) != ("master", 1):
        raise ValueError("Setup requires a trusted SQL sysadmin connection to master")
    if cur.execute("SELECT CONVERT(int, SERVERPROPERTY('IsIntegratedSecurityOnly'))").fetchone()[0] != 0:
        raise ValueError("SQL authentication is disabled; no server authentication settings were changed")
    if tuple(cur.execute("SELECT DB_ID(?), SUSER_ID(?)", name, login).fetchone()) != (None, None):
        raise ValueError("Database or login already exists; choose a fresh installation")


def create_database(admin_dsn, name, login, password):
    """Create only a new database and a dedicated runtime SQL login, never adopt or delete objects."""
    database_name(name)
    if not LOGIN_NAME.fullmatch(login) or not re.fullmatch(r"[A-Za-z0-9_!+-]{32,100}", password):
        raise ValueError("Invalid generated login")
    scripts = [(ROOT / "database/sqlserver" / s).read_text(encoding="utf-8") for s in MIGRATIONS]
    with closing(pyodbc.connect(admin_dsn, autocommit=True, timeout=10)) as conn:
        cur = conn.cursor()
        check_admin(cur, name, login)
        cur.execute(f"CREATE DATABASE [{name}]")
        cur.execute(f"USE [{name}]")
        for migration, script in zip(MIGRATIONS, scripts):
            print("Applying " + migration)
            cur.execute(script)
            while cur.nextset():
                pass
        cur.execute("USE [master]")
        # Both identifiers and the generated ASCII password were validated above.
        cur.execute(f"CREATE LOGIN [{login}] WITH PASSWORD='{password}', DEFAULT_DATABASE=[{name}], CHECK_POLICY=ON, CHECK_EXPIRATION=OFF")
        cur.execute(f"USE [{name}]")
        cur.execute(f"CREATE USER [{login}] FOR LOGIN [{login}]")
        cur.execute(f"GRANT SELECT, INSERT, UPDATE, DELETE ON SCHEMA::finance TO [{login}]")
        # Restore the administrator's database context before returning a pooled connection.
        cur.execute("USE [master]")


def verify_runtime(connection_string, name):
    with closing(pyodbc.connect(connection_string, timeout=10, autocommit=True)) as conn:
        row = conn.cursor().execute("SELECT DB_NAME(), IS_SRVROLEMEMBER('sysadmin'), IS_MEMBER('db_owner'), "
                                    "HAS_PERMS_BY_NAME(DB_NAME(), 'DATABASE', 'CREATE TABLE'), "
                                    "OBJECT_ID('finance.UserSmsTemplateProfile'), OBJECT_ID('finance.WebCredential'), "
                                    "COL_LENGTH('finance.Bank','OwnerUserId')").fetchone()
        if (row[0].lower() != name.lower() or any(v != 0 for v in row[1:4]) or
                any(v is None for v in row[4:])):
            raise ValueError("Runtime identity is overprivileged or instance schema is incomplete")


def keys():
    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    return {
        "jwt_private": key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                         serialization.NoEncryption()).decode("ascii"),
        "jwt_public": key.public_key().public_bytes(serialization.Encoding.PEM,
                                                    serialization.PublicFormat.SubjectPublicKeyInfo).decode("ascii"),
        "fernet_key": Fernet.generate_key().decode("ascii"),
    }


def apply_env(instance):
    os.environ.update({
        "SQLSERVER_CONNECTION_STRING": instance["sql_dsn"],
        "JWT_PRIVATE_KEY_PEM": instance["jwt_private"],
        "JWT_PUBLIC_KEY_PEM": instance["jwt_public"],
        "SMS_ENCRYPTION_KEY_BASE64": instance["fernet_key"],
        "PANEL_ORIGIN": instance["network"]["origin"] or "",
    })
    from .app.config import config
    config.cache_clear()


def install(path):
    if path.exists():
        raise ValueError("Instance already configured; use check or serve. No keys overwritten")
    if "ODBC Driver 18 for SQL Server" not in pyodbc.drivers():
        raise ValueError("Install Microsoft ODBC Driver 18 for SQL Server first")
    if not sys.stdin.isatty():
        raise ValueError("Interactive terminal required")
    server = input("SQL Server [localhost]: ").strip() or "localhost"
    name = database_name(input("New database [SMS_Read_Dev]: ").strip() or "SMS_Read_Dev")
    auth = input("Admin connection: Windows integrated (W) or SQL login (S) [W]: ").strip().upper() or "W"
    if auth not in ("W", "S"):
        raise ValueError("Choose W or S")
    admin_user = input("SQL administrator login: ").strip() if auth == "S" else None
    admin_password = getpass.getpass("SQL administrator password: ") if auth == "S" else None
    local_trust = False
    if local_sql(server):
        local_trust = input("Local SQL development only: trust unverified SQL certificate? [y/N]: ").lower() == "y"
    admin = dsn(server, "master", username=admin_user, password=admin_password, local_trust=local_trust)
    name_web = normalize_login(input("First panel username [owner]: ").strip() or "owner")
    password = getpass.getpass("Panel password (12+ characters): ")
    if password != getpass.getpass("Repeat panel password: "):
        raise ValueError("Passwords do not match")
    salt, hashed = make_password(password)
    del password
    login = "sms_read_app_" + secrets.token_hex(8)
    runtime_password = "Aa1!" + secrets.token_urlsafe(36)
    runtime = dsn(server, name, username=login, password=runtime_password, local_trust=local_trust)
    instance = dict(db_name=name, sql_dsn=runtime, user_id=str(uuid4()), network=network_settings(), **keys())
    print("A NEW database and restricted SQL login will be created. Existing databases will not be modified.")
    if input(f"Type {name} to continue: ").strip() != name:
        raise ValueError("Cancelled")
    # Preflight before reserving keys; a wrong SQL password/certificate must be retryable.
    with closing(pyodbc.connect(admin, autocommit=True, timeout=10)) as conn:
        try:
            check_admin(conn.cursor(), name, login)
        except ValueError as error:
            print(str(error), file=sys.stderr)  # Only messages defined in check_admin.
            raise
    # Preserve keys if database setup later fails; never automatically delete data.
    write_instance(path, instance)
    print("Instance keys saved outside the repository. Keep an access-controlled secure backup.")
    create_database(admin, name, login, runtime_password)
    verify_runtime(runtime, name)
    with closing(pyodbc.connect(runtime, autocommit=False, timeout=10)) as conn:
        cur = conn.cursor()
        cur.execute("INSERT INTO finance.AppUser(UserId) VALUES (?)", instance["user_id"])
        cur.execute("INSERT INTO finance.WebCredential(UserId,LoginName,PasswordSalt,PasswordHash) VALUES (?,?,?,?)",
                    instance["user_id"], name_web, salt, hashed)
        conn.commit()
    print(f"Setup complete. Database: {name}. Panel username: {name_web}.")
    print("Run check, then serve. Local mode exposes only a loopback health check until HTTPS is configured.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", help="Private JSON path outside the source checkout")
    sub = parser.add_subparsers(dest="action", required=True)
    for action in ("init", "check", "serve", "enroll"):
        sub.add_parser(action)
    net = sub.add_parser("network", help="Explicitly choose access mode; never changes firewall or SQL settings")
    net.add_argument("mode", choices=("local", "lan", "external"))
    net.add_argument("--origin")
    net.add_argument("--port", type=int)
    net.add_argument("--listen")
    net.add_argument("--cert")
    net.add_argument("--key")
    private = sub.add_parser("private-tls", help="Create/reuse a private LAN HTTPS certificate without Internet")
    private.add_argument("--listen", required=True)
    private.add_argument("--port", type=int, default=8443)
    private.add_argument("--renew", action="store_true", help="Explicitly generate a new certificate; phones must update the pin")
    args = parser.parse_args()
    try:
        path = config_path(args.config)
        if args.action == "init":
            install(path)
            return
        instance = load_instance(path)
        if args.action == "private-tls":
            info = prepare_private_tls(path, args.listen, args.port, renew=args.renew)
            proposed = network_settings("lan", origin=info["origin"], port=info["port"],
                                        listen=info["listen"], cert=info["cert"], key=info["key"])
            write_instance(path, dict(instance, network=proposed), replace=True)
            print("Private LAN HTTPS configured. Restart server; configure local firewall separately.")
            print("Address: " + info["origin"])
            print("SHA-256 (Android): " + info["fingerprint"])
            print("Expires UTC: " + info["expires"])
            print("Public CA certificate (optional browser trust): " + info["ca"])
            return
        if args.action == "network":
            proposed = network_settings(args.mode, origin=args.origin, port=args.port,
                                        listen=args.listen, cert=args.cert, key=args.key)
            write_instance(path, dict(instance, network=proposed), replace=True)
            print("Network mode saved. Restart the server. Configure firewall/gateway separately.")
            return
        verify_runtime(instance["sql_dsn"], instance["db_name"])
        with closing(pyodbc.connect(instance["sql_dsn"], autocommit=True, timeout=10)) as conn:
            if not conn.cursor().execute("SELECT 1 FROM finance.AppUser WHERE UserId=?", instance["user_id"]).fetchone():
                raise ValueError("Instance user is missing; setup was incomplete")
        apply_env(instance)
        settings = instance["network"]
        if args.action == "check":
            print(f"Database and account verified. Access mode: {settings['mode']}.")
        elif args.action == "serve":
            import uvicorn
            uvicorn.run("server.app.main:app", host=settings["listen"], port=settings["port"],
                        ssl_certfile=settings["cert"], ssl_keyfile=settings["key"],
                        proxy_headers=settings["mode"] == "external", forwarded_allow_ips="127.0.0.1",
                        access_log=False)
        elif args.action == "enroll":
            if not settings["origin"]:
                raise ValueError("Configure a trusted HTTPS endpoint before provisioning a phone")
            from .app.device_auth import digest
            token = secrets.token_urlsafe(48)
            with closing(pyodbc.connect(instance["sql_dsn"], autocommit=False, timeout=10)) as conn:
                conn.cursor().execute("INSERT INTO finance.DeviceEnrollment(TokenHash,UserId,ExpiresAtUtc) "
                                      "VALUES (?,?,DATEADD(minute,15,SYSUTCDATETIME()))", digest(token), instance["user_id"])
                conn.commit()
            print("One-time enrollment code (expires in 15 minutes; do not share):")
            print(token)
    except KeyboardInterrupt:
        parser.exit(1, "\nCancelled. Existing instance data was not deleted.\n")
    except pyodbc.Error as exc:
        # Only a validated SQLSTATE, not SQL error text (which may contain connection details).
        state = str(exc.args[0]) if exc.args else ""
        if re.fullmatch(r"[A-Z0-9]{5}", state):
            print("SQLSTATE: " + state, file=sys.stderr)
        parser.exit(1, "SQL operation stopped. Check SQL login, permissions, server reachability and TLS. "
                    "No database or keys were automatically deleted.\n")
    except Exception:
        # Do not expose connection strings, SQL login secrets, identifiers in SQL error details or tokens.
        parser.exit(1, "Operation stopped. Check prerequisites, SQL authorization/TLS and instance configuration. "
                    "No database or keys were automatically deleted. If initialization failed, inspect the new instance before retrying.\n")


if __name__ == "__main__":
    main()
