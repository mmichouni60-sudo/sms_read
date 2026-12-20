#!/usr/bin/env python3
"""Sign a verified unsigned SMS Read APK with the owner's local PKCS12 key.

No network access, key generation, key upload, or password arguments. The
expected SHA-256 values must come from independently trusted sources.
"""
import argparse
import getpass
import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile


def digest(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def fingerprint(value):
    normalized = value.replace(':', '').strip().lower()
    if not re.fullmatch(r'[0-9a-f]{64}', normalized):
        raise ValueError('Expected a 64-digit SHA-256 hex fingerprint')
    return normalized


def run(command, env=None):
    result = subprocess.run([str(x) for x in command], check=True, stdout=subprocess.PIPE,
                            stderr=subprocess.PIPE, text=True, encoding='utf-8', errors='replace', env=env)
    return result.stdout


def package_info(aapt, apk):
    text = run([aapt, 'dump', 'badging', apk])
    if not re.search(r"^package: name='com\.smsread\.app' versionCode='[0-9]+'", text, re.M):
        raise ValueError('Not the expected SMS Read Android package')
    if 'application-debuggable' in text or 'application-testOnly' in text:
        raise ValueError('Refusing to release-sign a debug/test APK')
    return text.splitlines()[0]


def sign(args):
    source = args.input.resolve(strict=True)
    keystore = args.keystore.resolve(strict=True)
    parent = args.output.parent.resolve(strict=True)
    output = parent / args.output.name
    if output.exists() or output.is_symlink():
        raise FileExistsError('Output already exists; choose a fresh filename')
    expected_cert = fingerprint(args.expected_cert)
    if digest(source) != fingerprint(args.expected_sha256):
        raise ValueError('Unsigned APK SHA-256 mismatch; refusing to sign')
    build_tools = args.build_tools.resolve(strict=True)
    suffix = '.exe' if os.name == 'nt' else ''
    zipalign = build_tools / ('zipalign' + suffix)
    aapt = build_tools / ('aapt' + suffix)
    apksigner = ['java', '-jar', build_tools / 'lib' / 'apksigner.jar']
    info = package_info(aapt, source)
    # Reject already-signed APKs to prevent replacing someone else's signature.
    if subprocess.run([str(x) for x in (*apksigner, 'verify', source)],
                      stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode == 0:
        raise ValueError('Input APK is already signed')
    env = os.environ.copy()
    store_pass = env.get('SMS_READ_KEYSTORE_PASSWORD') or getpass.getpass('Keystore password: ')
    if not store_pass:
        raise ValueError('Empty keystore password')
    env['SMS_READ_KEYSTORE_PASSWORD'] = store_pass
    # PKCS12 normally uses the same password for the key and keystore.
    env['SMS_READ_KEY_PASSWORD'] = env.get('SMS_READ_KEY_PASSWORD') or store_pass
    try:
        with tempfile.TemporaryDirectory(prefix='.sms-read-sign-', dir=parent) as work:
            aligned = Path(work) / 'aligned.apk'
            signed = Path(work) / 'signed.apk'
            # Native SQLCipher binaries require proper 16 KiB alignment.
            run([zipalign, '-P', '16', '-f', '4', source, aligned])
            run([*apksigner, 'sign', '--ks', keystore, '--ks-type', 'PKCS12',
                 '--ks-key-alias', args.alias, '--ks-pass', 'env:SMS_READ_KEYSTORE_PASSWORD',
                 '--key-pass', 'env:SMS_READ_KEY_PASSWORD', '--out', signed, aligned], env)
            verification = run([*apksigner, 'verify', '--verbose', '--print-certs', signed])
            fingerprints = re.findall(r'^Signer #[0-9]+ certificate SHA-256 digest: ([0-9a-fA-F:]+)\s*$',
                                      verification, re.M)
            if len(fingerprints) != 1 or fingerprint(fingerprints[0]) != expected_cert:
                raise ValueError('Signing certificate differs from the pinned owner certificate')
            run([zipalign, '-c', '-P', '16', '4', signed])
            if package_info(aapt, signed) != info:
                raise ValueError('Package metadata changed during signing')
            signed_hash = digest(signed)
            # Exclusive create, never overwrite another APK or the keystore.
            with output.open('xb') as destination:
                try:
                    with signed.open('rb') as stream:
                        shutil.copyfileobj(stream, destination)
                    destination.flush()
                    os.fsync(destination.fileno())
                except BaseException:
                    destination.close()
                    output.unlink(missing_ok=True)
                    raise
            if digest(output) != signed_hash:
                output.unlink()
                raise ValueError('Output verification failed')
            print(info)
            print('Signer SHA-256:', expected_cert)
            print('APK SHA-256:', signed_hash)
            print('Signed APK:', output)
    finally:
        env.pop('SMS_READ_KEYSTORE_PASSWORD', None)
        env.pop('SMS_READ_KEY_PASSWORD', None)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--input', type=Path, required=True, help='Verified unsigned release APK')
    parser.add_argument('--output', type=Path, required=True, help='New signed APK path')
    parser.add_argument('--keystore', type=Path, required=True, help='Owner-controlled PKCS12 file')
    parser.add_argument('--alias', default='sms-read')
    parser.add_argument('--build-tools', type=Path, required=True, help='Android SDK build-tools/35.0.0')
    parser.add_argument('--expected-sha256', required=True, help='Unsigned APK hash from the trusted CI run')
    parser.add_argument('--expected-cert', required=True, help='Pinned SHA-256 of the owner certificate')
    args = parser.parse_args()
    try:
        sign(args)
    except subprocess.CalledProcessError as error:
        # Do not echo command lines, environment, or external tool stderr (may contain secrets).
        print(f'Signing tool failed with status {error.returncode}; no verified APK produced.', file=sys.stderr)
        return 1
    except (OSError, ValueError) as error:
        print(f'Signing failed: {error}', file=sys.stderr)
        return 1
    return 0


if __name__ == '__main__':
    sys.exit(main())
