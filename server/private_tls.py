"""Generate an instance-specific LAN HTTPS certificate without external services."""
from datetime import datetime, timedelta, timezone
import ipaddress
import os
from pathlib import Path
import ssl
import time
from uuid import uuid4

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID

LAN_NETWORKS = tuple(ipaddress.ip_network(n) for n in ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16"))


def private_ip(value):
    addr = ipaddress.IPv4Address(value)
    if not any(addr in net and addr not in (net.network_address, net.broadcast_address) for net in LAN_NETWORKS):
        raise ValueError("Choose an RFC1918 IPv4 address")
    return addr


def _write(path, data):
    with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "wb") as dest:
        dest.write(data)
        dest.flush()
        os.fsync(dest.fileno())


def _generate(folder, addr):
    # An ephemeral CA signs exactly one server certificate. Its private key is
    # never saved; only the server key and public certificates are persisted.
    folder.mkdir(mode=0o700)
    now = datetime.now(timezone.utc)
    ca_key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    ca_name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, f"SMS Read private CA {addr} {uuid4().hex[:8]}")])
    leaf_name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, str(addr))])
    ca = (x509.CertificateBuilder().subject_name(ca_name).issuer_name(ca_name)
          .public_key(ca_key.public_key()).serial_number(x509.random_serial_number())
          .not_valid_before(now - timedelta(minutes=5)).not_valid_after(now + timedelta(days=370))
          .add_extension(x509.BasicConstraints(ca=True, path_length=0), critical=True)
          .add_extension(x509.SubjectKeyIdentifier.from_public_key(ca_key.public_key()), critical=False)
          .add_extension(x509.AuthorityKeyIdentifier.from_issuer_public_key(ca_key.public_key()), critical=False)
          .add_extension(x509.KeyUsage(False, False, False, False, False, True, True, None, None), critical=True)
          .add_extension(x509.NameConstraints([x509.IPAddress(ipaddress.ip_network(f"{addr}/32"))], None), critical=True)
          .sign(ca_key, hashes.SHA256()))
    leaf = (x509.CertificateBuilder().subject_name(leaf_name).issuer_name(ca_name)
            .public_key(key.public_key()).serial_number(x509.random_serial_number())
            .not_valid_before(now - timedelta(minutes=5)).not_valid_after(now + timedelta(days=365))
            .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
            .add_extension(x509.SubjectKeyIdentifier.from_public_key(key.public_key()), critical=False)
            .add_extension(x509.AuthorityKeyIdentifier.from_issuer_public_key(ca_key.public_key()), critical=False)
            .add_extension(x509.SubjectAlternativeName([x509.IPAddress(addr)]), critical=False)
            .add_extension(x509.ExtendedKeyUsage([ExtendedKeyUsageOID.SERVER_AUTH]), critical=False)
            .add_extension(x509.KeyUsage(True, False, True, False, False, False, False, None, None), critical=True)
            .sign(ca_key, hashes.SHA256()))
    del ca_key
    _write(folder / "server-key.pem", key.private_bytes(serialization.Encoding.PEM,
             serialization.PrivateFormat.PKCS8, serialization.NoEncryption()))
    _write(folder / "local-ca.cer", ca.public_bytes(serialization.Encoding.DER))
    _write(folder / "server-chain.pem", leaf.public_bytes(serialization.Encoding.PEM)
           + ca.public_bytes(serialization.Encoding.PEM))


def inspect_certificate(folder, addr):
    chain, key, ca = (folder / n for n in ("server-chain.pem", "server-key.pem", "local-ca.cer"))
    leaf, issuer = x509.load_pem_x509_certificates(chain.read_bytes())
    public_ca = x509.load_der_x509_certificate(ca.read_bytes())
    if issuer != public_ca:
        raise ValueError("CA certificate does not match")
    leaf.verify_directly_issued_by(issuer)
    issuer.verify_directly_issued_by(issuer)
    if leaf.extensions.get_extension_for_class(x509.SubjectAlternativeName).value.get_values_for_type(x509.IPAddress) != [addr]:
        raise ValueError("Wrong certificate address")
    now = datetime.now(timezone.utc)
    if not leaf.not_valid_before_utc <= now < leaf.not_valid_after_utc:
        raise ValueError("Certificate expired; explicitly renew it")
    ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER).load_cert_chain(str(chain), str(key), password=lambda: "")
    return {"cert": str(chain), "key": str(key), "ca": str(ca),
            "fingerprint": leaf.fingerprint(hashes.SHA256()).hex(),
            "expires": leaf.not_valid_after_utc.isoformat()}


def prepare_private_tls(config, listen, port=8443, *, renew=False):
    """Reuse the latest generation; explicit renewal never overwrites an existing key."""
    addr = private_ip(listen)
    if type(port) is not int or not 1024 <= port <= 65535:
        raise ValueError("Invalid HTTPS port")
    root = config.parent / (config.name + ".private-tls") / str(addr)
    root.mkdir(mode=0o700, parents=True, exist_ok=True)
    # Existing files must remain protected by the instance directory ACL on Windows.
    previous = sorted(root.glob("generation-*"))
    if previous and not renew:
        folder = previous[-1]
    else:
        folder = root / f"generation-{time.time_ns():020d}-{uuid4().hex}"
        _generate(folder, addr)
    info = inspect_certificate(folder, addr)
    return dict(info, origin=f"https://{addr}:{port}", listen=str(addr), port=port)
