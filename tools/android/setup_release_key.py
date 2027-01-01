#!/usr/bin/env python3
"""One-time owner setup for SMS Read signing, in a private Codespace.
Private values are passed only to keytool and encrypted GitHub Secrets via stdin.
Never replaces a configured key, secret or release tag. Only migrates the old owner-only approval rule.
"""
import argparse
import base64
import getpass
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys

OWNER = 'mmichouni60-sudo'
REPO = OWNER + '/sms_read'
ENV = 'android-release'
API = 'repos/' + REPO
EP = API + '/environments/' + ENV
KEY_SECRET = 'SMS_READ_KEYSTORE_BASE64'
PASSWORD_SECRET = 'SMS_READ_KEYSTORE_PASSWORD'
CERT_VAR = 'SMS_READ_CERT_SHA256'
ALIAS_VAR = 'SMS_READ_KEY_ALIAS'
BRANCH = 'feature/phase-5-secure-sync'


class SetupError(Exception):
    pass


def run(args, *, payload=None, env=None, missing_ok=False):
    try:
        result = subprocess.run(args, input=payload, stdout=subprocess.PIPE,
                                stderr=subprocess.PIPE, env=env, check=False)
    except FileNotFoundError:
        raise SetupError(f'Required tool not installed: {args[0]}') from None
    if result.returncode:
        if missing_ok and b'HTTP 404' in result.stderr:
            return None
        # Never echo command payloads, private keys, passwords, or auth tokens.
        raise SetupError(f'{args[0]} failed (exit {result.returncode}). Check owner login and permissions.')
    return result.stdout


def api(path, method='GET', value=None, missing_ok=False):
    args = ['gh', 'api', '--hostname', 'github.com', '--method', method, path]
    payload = None
    if value is not None:
        args += ['--input', '-']
        payload = json.dumps(value).encode()
    result = run(args, payload=payload, missing_ok=missing_ok)
    return json.loads(result) if result else None


def gh_list(kind):
    fields = 'name' if kind == 'secret' else 'name,value'
    data = run(['gh', kind, 'list', '--repo', 'github.com/' + REPO, '--env', ENV, '--json', fields])
    return {item['name']: item.get('value') for item in json.loads(data)}


def gh_set(kind, name, value):
    # stdin only: secret never appears in shell history or argv.
    run(['gh', kind, 'set', name, '--repo', 'github.com/' + REPO, '--env', ENV], payload=value)


def check_owner():
    user = api('user')
    repo = api(API)
    if user.get('login', '').lower() != OWNER or not repo.get('permissions', {}).get('admin'):
        raise SetupError('Sign in to GitHub CLI as the repository owner before running setup.')
    if repo.get('full_name', '').lower() != REPO:
        raise SetupError('Unexpected repository identity.')
    return user['id']


def ensure_environment(owner_id):
    """Allow unattended releases, only from the dedicated android-v* tag scope."""
    expected_policy = {'protected_branches': False, 'custom_branch_policies': True}
    config = {'reviewers': [], 'wait_timer': 0, 'prevent_self_review': False,
              'deployment_branch_policy': expected_policy}
    info = api(EP, missing_ok=True)
    if info is None or not (info.get('protection_rules') or info.get('deployment_branch_policy')):
        if info is not None and (gh_list('secret') or gh_list('variable')):
            raise SetupError('Environment already contains settings; refusing to alter its protections.')
        api(EP, 'PUT', config)
        info = api(EP)
    policy = info.get('deployment_branch_policy') or {}
    if not policy.get('custom_branch_policies') or policy.get('protected_branches'):
        raise SetupError('Existing environment must be restricted to the android-v* release tags.')
    matching = api(EP + '/deployment-branch-policies?per_page=100')
    policies = matching.get('branch_policies', [])
    if matching.get('total_count') != len(policies):
        raise SetupError('Unexpected number of deployment policies; inspect environment.')
    if not policies:
        api(EP + '/deployment-branch-policies', 'POST', {'name': 'android-v*', 'type': 'tag'})
        policies = api(EP + '/deployment-branch-policies?per_page=100').get('branch_policies', [])
    if [(item.get('name'), item.get('type')) for item in policies] != [('android-v*', 'tag')]:
        raise SetupError('Existing deployment rules are not restricted to android-v* tags. No secrets written.')

    # GitHub represents the tag/branch restriction as a branch_policy rule.
    # Only migrate the old script's exact, owner-only approval rule. Do not remove
    # unrelated reviewers, wait timers, custom deployment rules or tag restrictions.
    rules = info.get('protection_rules', [])
    unexpected = [r for r in rules if r.get('type') not in ('branch_policy', 'required_reviewers')
                  and not (r.get('type') == 'wait_timer' and r.get('wait_timer') == 0)]
    if unexpected:
        raise SetupError('Existing environment has other protection rules; no approval settings changed.')
    reviewers = [r for r in rules if r.get('type') == 'required_reviewers']
    if reviewers:
        allowed = [(item.get('type'), item.get('reviewer', {}).get('id'))
                   for rule in reviewers for item in rule.get('reviewers', [])]
        if len(reviewers) != 1 or allowed != [('User', owner_id)] or reviewers[0].get('prevent_self_review'):
            raise SetupError('Existing approval rules are not the old owner-only configuration; no rules changed.')
        api(EP, 'PUT', config)

    # Re-read both protection and tag policy before writing secrets.
    confirmed = api(EP)
    policy = confirmed.get('deployment_branch_policy') or {}
    final_policies = api(EP + '/deployment-branch-policies?per_page=100')
    allowed = [(p.get('name'), p.get('type')) for p in final_policies.get('branch_policies', [])]
    blocking = [r for r in confirmed.get('protection_rules', []) if r.get('type') != 'branch_policy'
                and not (r.get('type') == 'wait_timer' and r.get('wait_timer') == 0)]
    if (blocking or not policy.get('custom_branch_policies') or policy.get('protected_branches')
            or allowed != [('android-v*', 'tag')] or final_policies.get('total_count') != 1):
        raise SetupError('Unattended tag-only environment could not be verified; no secrets written.')
    print('Android release environment: automatic signing, restricted to android-v* tags.')

def fingerprint(value):
    digest = value.replace(':', '').strip().lower()
    if not re.fullmatch(r'[0-9a-f]{64}', digest):
        raise SetupError('Invalid pinned certificate SHA-256.')
    return digest


def alias_valid(value):
    return bool(re.fullmatch(r'[a-z0-9][a-z0-9._-]{0,47}', value))


def prompt_password(confirm):
    if not sys.stdin.isatty():
        raise SetupError('Run interactively in a private terminal (not in Actions logs).')
    password = getpass.getpass('Keystore password (hidden): ')
    if len(password) < 12 or password != password.strip() or any(ord(c) < 32 or ord(c) == 127 for c in password):
        raise SetupError('Use at least 12 characters, without leading/trailing whitespace or control characters.')
    if confirm and password != getpass.getpass('Repeat password (hidden): '):
        raise SetupError('Passwords do not match. No key created.')
    return password


def key_env(password):
    return dict(os.environ, SMS_READ_SETUP_PASSWORD=password)


def create_key(path, alias, password):
    if path.exists() or path.is_symlink():
        raise SetupError('Existing local keystore found; never generate a replacement.')
    run(['keytool', '-genkeypair', '-noprompt', '-storetype', 'PKCS12',
         '-keystore', str(path), '-alias', alias, '-keyalg', 'RSA', '-keysize', '3072',
         '-validity', '10000', '-dname', 'CN=' + alias,
         '-storepass:env', 'SMS_READ_SETUP_PASSWORD', '-keypass:env', 'SMS_READ_SETUP_PASSWORD'],
        env=key_env(password))
    path.chmod(0o600)


def cert_hash(path, alias, password):
    cert = run(['keytool', '-exportcert', '-storetype', 'PKCS12', '-keystore', str(path),
                '-alias', alias, '-storepass:env', 'SMS_READ_SETUP_PASSWORD'], env=key_env(password))
    return hashlib.sha256(cert).hexdigest()


def setup_key(home=None):
    secrets = gh_list('secret')
    variables = gh_list('variable')
    pin = variables.get(CERT_VAR)
    alias = variables.get(ALIAS_VAR)
    keys_present = KEY_SECRET in secrets or PASSWORD_SECRET in secrets
    if 'SMS_READ_KEY_PASSWORD' in secrets and not (pin and KEY_SECRET in secrets and PASSWORD_SECRET in secrets):
        raise SetupError('Existing separate key password found. Preserve the existing configuration.')
    if keys_present and not pin:
        raise SetupError('Existing signing secrets without a pinned certificate. Never replace them automatically.')
    if pin:
        pin = fingerprint(pin)
        alias = alias or 'sms-read'  # compatibility with the earlier fixed alias
        if not alias_valid(alias):
            raise SetupError('Invalid existing key alias; no credentials changed.')
    if pin and KEY_SECRET in secrets and PASSWORD_SECRET in secrets:
        print('Signing key already configured; no secrets changed. Certificate:', pin)
        return
    folder = Path.home() / '.sms-read-owner' if home is None else Path(home)
    if folder.is_symlink():
        raise SetupError('Private key directory must not be a symlink.')
    folder.mkdir(mode=0o700, parents=True, exist_ok=True)
    folder.chmod(0o700)
    path = folder / 'sms-read.p12'
    if path.is_symlink():
        raise SetupError('Keystore must not be a symlink.')
    if pin and not path.is_file():
        raise SetupError('Partial setup exists. Restore the ORIGINAL encrypted keystore at ' + str(path))
    if not alias:
        alias = input('Signing key name [sms-read]: ').strip().lower() or 'sms-read'
    if not alias_valid(alias):
        raise SetupError('Key name: 1–48 lowercase ASCII letters, numbers, dot, underscore or dash.')
    exists = path.exists()
    password = prompt_password(confirm=not exists)
    if not exists:
        create_key(path, alias, password)
    actual = cert_hash(path, alias, password)
    if pin and pin != actual:
        raise SetupError('Local key does not match the pinned certificate. No credentials changed.')
    # Save name then certificate before secrets: partial uploads resume with exactly this key.
    if ALIAS_VAR not in variables:
        gh_set('variable', ALIAS_VAR, alias.encode())
    if not pin:
        gh_set('variable', CERT_VAR, actual.encode())
    now = gh_list('variable')
    if now.get(ALIAS_VAR) != alias or fingerprint(now.get(CERT_VAR, '')) != actual:
        raise SetupError('Signing settings changed during setup; no secrets uploaded.')
    if PASSWORD_SECRET not in secrets:
        gh_set('secret', PASSWORD_SECRET, password.encode())
    if KEY_SECRET not in secrets:
        gh_set('secret', KEY_SECRET, base64.b64encode(path.read_bytes()))
    del password
    # Verify names are present; GitHub deliberately cannot return decrypted secret values.
    final = gh_list('secret')
    pins = gh_list('variable')
    if not {KEY_SECRET, PASSWORD_SECRET} <= final.keys() or fingerprint(pins.get(CERT_VAR, '')) != actual or pins.get(ALIAS_VAR) != alias:
        raise SetupError('Setup was not confirmed. Preserve the local key; rerun without creating a replacement.')
    print('Stable signing key registered. Certificate:', actual)
    print('Encrypted backup file:', path)
    print('Keep a secure copy of this file and password before deleting your Codespace.')


def publish():
    head = api(API + '/git/ref/heads/' + BRANCH)['object']['sha']
    if not re.fullmatch(r'[0-9a-f]{40}', head):
        raise SetupError('Unexpected development commit.')
    runs = api(API + '/actions/runs?head_sha=' + head + '&event=push&status=success&per_page=100')
    if not any(r.get('head_sha') == head and r.get('conclusion') == 'success' and
               r.get('path', '').split('@')[0] == '.github/workflows/ci.yml'
               for r in runs.get('workflow_runs', [])):
        raise SetupError('The current development commit has not passed CI. No release tag created; retry later.')
    gradle = api(API + '/contents/mobile/android/app/build.gradle.kts?ref=' + head)
    source = base64.b64decode(gradle['content']).decode()
    match = re.search(r'^val currentVersionName = "([0-9]+\.[0-9]+\.[0-9]+)"$', source, re.M)
    if not match:
        raise SetupError('Unable to verify release version. No tag created.')
    tag = 'android-v' + match[1]
    found = api(API + '/git/ref/tags/' + tag, missing_ok=True)
    if found:
        if found.get('object', {}).get('sha') != head:
            raise SetupError('This release tag already exists at another commit; increment version. Never move a tag.')
        print('Release tag already exists:', tag)
    else:
        if input(f'Create release {tag} from tested commit {head[:12]}? [y/N]: ').strip().lower() != 'y':
            print('Key setup complete. No release tag created.')
            return
        api(API + '/git/refs', 'POST', {'ref': 'refs/tags/' + tag, 'sha': head})
        print('Release tag created:', tag)
    print('Open https://github.com/' + REPO + '/actions to track Android Release. No manual signing approval is required.')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--publish', action='store_true', help='Offer to publish the tested development version')
    args = parser.parse_args()
    os.umask(0o077)
    try:
        owner_id = check_owner()
        ensure_environment(owner_id)
        setup_key()
        if args.publish:
            publish()
    except (SetupError, OSError, ValueError, KeyError) as error:
        print('Setup stopped:', error, file=sys.stderr)
        return 1
    except (KeyboardInterrupt, EOFError):
        print('Setup cancelled; keep any existing key and rerun safely.', file=sys.stderr)
        return 1
    return 0


if __name__ == '__main__':
    sys.exit(main())
