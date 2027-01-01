import ipaddress
import socket
import ssl
import tempfile
import threading
import unittest
from pathlib import Path
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from server.private_tls import prepare_private_tls


class PrivateTlsTests(unittest.TestCase):
    def test_reuse_explicit_renewal_and_no_ca_key(self):
        with tempfile.TemporaryDirectory() as directory:
            config = Path(directory) / "instance.json"
            config.write_text("unchanged")
            first = prepare_private_tls(config, "10.23.45.67")
            self.assertEqual(first["origin"], "https://10.23.45.67:8443")
            self.assertEqual(prepare_private_tls(config, "10.23.45.67"), first)
            self.assertEqual(set(p.name for p in Path(first["cert"]).parent.iterdir()),
                             {"server-chain.pem", "server-key.pem", "local-ca.cer"})
            leaf = x509.load_pem_x509_certificates(Path(first["cert"]).read_bytes())[0]
            self.assertEqual(first["fingerprint"], leaf.fingerprint(hashes.SHA256()).hex())
            self.assertEqual(leaf.extensions.get_extension_for_class(x509.SubjectAlternativeName)
                             .value.get_values_for_type(x509.IPAddress), [ipaddress.IPv4Address("10.23.45.67")])
            renewed = prepare_private_tls(config, "10.23.45.67", renew=True)
            self.assertNotEqual(first["fingerprint"], renewed["fingerprint"])
            self.assertTrue(Path(first["key"]).is_file())
            self.assertEqual(prepare_private_tls(config, "10.23.45.67"), renewed)
            self.assertEqual(config.read_text(), "unchanged")

    def test_reject_invalid_addresses_and_port_before_creation(self):
        with tempfile.TemporaryDirectory() as directory:
            config = Path(directory) / "instance.json"
            for address in ("0.0.0.0", "127.0.0.1", "8.8.8.8", "example.org", "2001:db8::1"):
                with self.assertRaises(ValueError):
                    prepare_private_tls(config, address)
            with self.assertRaises(ValueError):
                prepare_private_tls(config, "192.168.1.2", 80)
            self.assertEqual(list(Path(directory).iterdir()), [])

    def test_real_tls_chain_hostname_and_untrusted_ca(self):
        with tempfile.TemporaryDirectory() as directory:
            data = prepare_private_tls(Path(directory) / "instance.json", "192.168.1.2")
            server = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            server.load_cert_chain(data["cert"], data["key"])
            trust = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
            trust.verify_flags |= ssl.VERIFY_X509_STRICT
            trust.load_verify_locations(cadata=x509.load_der_x509_certificate(Path(data["ca"]).read_bytes())
                                        .public_bytes(serialization.Encoding.PEM).decode("ascii"))
            untrusted = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)

            def handshake(client, host):
                with socket.socket() as listener:
                    listener.bind(("127.0.0.1", 0))
                    listener.listen(1)
                    listener.settimeout(5)
                    port = listener.getsockname()[1]

                    def serve():
                        try:
                            conn, _ = listener.accept()
                            with conn:
                                conn.settimeout(5)
                                with server.wrap_socket(conn, server_side=True) as tls:
                                    tls.sendall(b"ok")
                        except (OSError, ssl.SSLError):
                            pass

                    thread = threading.Thread(target=serve, daemon=True)
                    thread.start()
                    try:
                        with socket.create_connection(("127.0.0.1", port), timeout=5) as raw:
                            with client.wrap_socket(raw, server_hostname=host) as tls:
                                return tls.recv(2)
                    finally:
                        thread.join(6)

            self.assertEqual(handshake(trust, "192.168.1.2"), b"ok")
            with self.assertRaises(ssl.SSLCertVerificationError):
                handshake(trust, "192.168.1.3")
            with self.assertRaises(ssl.SSLCertVerificationError):
                handshake(untrusted, "192.168.1.2")
