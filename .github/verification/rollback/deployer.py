#!/usr/bin/python3
"""Approved idle-window deployment with persistent maintenance marker. No unattended deployment authorization."""
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import stat
import subprocess
import sys
import tempfile
import time
import zipfile
import zlib

BASE = Path('/opt/socialhub')
LIVE = BASE / 'backend/socialhub-backend.jar'
CANDIDATE = Path('/home/socialhub-ci-backend/incoming/candidate.jar')
BACKUPS = BASE / 'backups/backend-cd'
LOCK = BASE / 'deploy/deploy.lock'
CONTAINER = 'socialhub-backend'
PG = 'socialhub-postgres'
MAX = 256 * 1024 * 1024
REQUEST = '/tmp/socialhub-maintenance.request'
STATUS = '/tmp/socialhub-maintenance.status'


def cmd(*args, timeout=30, **kw):
    return subprocess.run(args, check=True, timeout=timeout, **kw)


def sql(query):
    r = cmd('/usr/bin/docker', 'exec', '-e', 'PGOPTIONS=-c statement_timeout=10000 -c lock_timeout=3000', PG,
            'psql', '-X', '-v', 'ON_ERROR_STOP=1', '-U', 'socialhub', '-d', 'socialhub_test', '-At', '-F', '\t', '-c', query,
            stdout=subprocess.PIPE, text=True)
    return r.stdout.strip()


def history():
    rows = sql('SELECT version,script,checksum,success FROM flyway_schema_history ORDER BY installed_rank;').splitlines()
    result = {}
    for row in rows:
        v, name, checksum, success = row.split('\t')
        if not v or not checksum or success != 't' or not re.fullmatch(r'V[0-9]+(?:[._][0-9]+)*__[^/]+\.sql', name) or name in result:
            raise ValueError('Unsupported or unsuccessful Flyway history row: ' + name)
        result[name] = int(checksum)
    if not result:
        raise ValueError('Empty Flyway history')
    return result


def crc(data):
    value = 0
    for line in re.split(r'\r\n|\r|\n', data.decode('utf-8-sig')):
        value = zlib.crc32(line.encode('utf-8'), value)
    return value if value < 2**31 else value - 2**32


def migrations(jar):
    prefix = 'BOOT-INF/classes/db/migration/'
    result = {}
    with zipfile.ZipFile(jar) as z:
        for info in z.infolist():
            if not info.filename.startswith(prefix) or info.is_dir():
                continue
            name = info.filename[len(prefix):]
            if not re.fullmatch(r'V[0-9]+(?:[._][0-9]+)*__[^/]+\.sql', name) or name in result or info.file_size > 8*1024*1024:
                raise ValueError('Unsupported migration resource: ' + name)
            result[name] = crc(z.read(info))
        if 'BOOT-INF/classes/' not in z.namelist() and not any(n.startswith('BOOT-INF/classes/') for n in z.namelist()):
            raise ValueError('Not a Spring Boot executable JAR')
        if not result or z.testzip() is not None:
            raise ValueError('Invalid JAR or no migrations')
    return result


def compare(label, actual, expected):
    diffs = []
    for key in sorted(actual.keys() | expected.keys()):
        if actual.get(key) != expected.get(key):
            diffs.append(f'{key}: JAR={actual.get(key)} DB={expected.get(key)}')
    if diffs:
        raise ValueError(label + ' migration mismatch:\n' + '\n'.join(diffs))
    print(f'{label}: {len(expected)} migration checksums match DB', flush=True)


def sha(path):
    with path.open('rb') as f:
        return hashlib.file_digest(f, 'sha256').hexdigest()


def idle():
    # Deliberately stricter than PROCESSING=0. This is not a global worker lock.
    a = sql("SELECT COUNT(*) FROM fanpage_auto_start WHERE state IS NULL OR state NOT IN ('COMPLETED','PAUSED');")
    b = sql('SELECT COUNT(*) FROM fanpage_pilot_control WHERE enabled IS DISTINCT FROM FALSE;')
    c = sql("SELECT COUNT(*) FROM publishing_jobs WHERE status IS DISTINCT FROM 'PUBLISHED';")
    if (a,b,c) != ('0','0','0'):
        raise RuntimeError(f'DEPLOY BLOCKED: active Fanpage states={a}, enabled gates={b}, non-PUBLISHED jobs={c}')
    print('Idle guard PASS (Fanpage states/gates and publishing_jobs)', flush=True)


def inspect():
    r = cmd('/usr/bin/docker', 'inspect', CONTAINER, stdout=subprocess.PIPE, text=True)
    return json.loads(r.stdout)[0]


def verify_mount():
    data = inspect()
    if not data['State']['Running'] or not any(m['Source'] == str(LIVE) and m['Destination'] == '/app/app.jar' for m in data['Mounts']):
        raise RuntimeError('Unexpected backend state or JAR bind mount')


def healthy(seconds):
    end = time.monotonic() + seconds
    while True:
        try:
            r = subprocess.run(['/usr/bin/curl','--silent','--show-error','--max-time','4','--noproxy','*','-o','/dev/null','-w','%{http_code}','http://127.0.0.1:10000/actuator/health'], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, timeout=6)
            if r.returncode == 0 and r.stdout == '200' and inspect()['State']['Running']:
                return True
        except (OSError, subprocess.SubprocessError):
            pass
        if time.monotonic() >= end:
            return False
        time.sleep(3)


def stop():
    cmd('/usr/bin/docker','stop','--timeout','120',CONTAINER, timeout=150)
    s = inspect()['State']
    if s['Running'] or s['OOMKilled'] or s['ExitCode'] == 137:
        raise RuntimeError('Backend did not stop gracefully; abort replacement')


def start():
    cmd('/usr/bin/docker','start',CONTAINER, timeout=60)
    if not healthy(180):
        raise RuntimeError('Backend health check did not return HTTP 200')


def backup(expected):
    d = Path(tempfile.mkdtemp(prefix=time.strftime('%Y%m%d-%H%M%S-'), dir=BACKUPS))
    shutil.copy2(LIVE, d / 'socialhub-backend.jar')
    if sha(d / 'socialhub-backend.jar') != sha(LIVE):
        raise RuntimeError('JAR backup hash mismatch')
    with (d / 'database.dump').open('xb') as f:
        cmd('/usr/bin/docker','exec',PG,'pg_dump','-U','socialhub','-d','socialhub_test','-Fc', stdout=f, timeout=300)
        f.flush(); os.fsync(f.fileno())
    with (d / 'database.dump').open('rb') as f:
        cmd('/usr/bin/docker','exec','-i',PG,'pg_restore','-l', stdin=f, stdout=subprocess.DEVNULL, timeout=60)
    (d / 'migration-checksums.json').write_text(json.dumps(expected, indent=2) + '\n')
    print(f'BACKUP: {d}', flush=True)
    return d


def require_gate(jar):
    prefix = 'BOOT-INF/classes/com/socialhub/maintenance/'
    with zipfile.ZipFile(jar) as z:
        if not all(prefix + name + '.class' in z.namelist() for name in
                   ('MaintenanceGate', 'MaintenanceStatus', 'MaintenanceHttpFilter', 'MaintenanceRabbitGuard')):
            raise RuntimeError('JAR lacks required maintenance classes: ' + str(jar))


def now_ms():
    return time.time_ns() // 1_000_000


def inside(*args):
    return cmd('/usr/bin/docker', 'exec', CONTAINER, *args, stdout=subprocess.PIPE, text=True).stdout.strip()


def marker_matches(token):
    if inside('cat', REQUEST) != token:
        raise RuntimeError('Maintenance marker missing or changed; abort')


def create_marker(token):
    inside('sh', '-eu', '-c',
           "umask 077; t=$(mktemp /tmp/socialhub-maintenance.XXXXXX); "
           "trap 'rm -f \"$t\"' EXIT; printf '%s\\n' \"$2\" > \"$t\"; ln \"$t\" \"$1\"",
           'sh', REQUEST, token)
    print('MAINTENANCE ENABLED: ' + token, flush=True)


def wait_drained(token, since, seconds=180):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        marker_matches(token)
        try:
            fields = inside('cat', STATUS).split()
        except subprocess.CalledProcessError:
            fields = []
        if len(fields) == 5 and fields[0:2] == ['DRAINED', token] and fields[4] == '0' and fields[2].isdigit() and fields[3].isdigit():
            stamp = int(fields[3])
            if since <= stamp <= now_ms() + 2000 and now_ms() - stamp <= 10000:
                print(' '.join(fields), flush=True)
                return
        time.sleep(1)
    raise RuntimeError('Maintenance drain timeout')


def http_code(path):
    return cmd('/usr/bin/curl','--silent','--show-error','--max-time','5','--noproxy','*','-o','/dev/null','-w','%{http_code}',
               'http://127.0.0.1:10000'+path, stdout=subprocess.PIPE, text=True).stdout


def check_closed(token, since):
    wait_drained(token, since)
    if http_code('/actuator/health') != '200' or http_code('/') != '503':
        raise RuntimeError('Maintenance HTTP verification failed')
    marker_matches(token)
    print('MAINTENANCE VERIFIED (health 200, API 503)', flush=True)


def release_marker(token):
    inside('sh','-eu','-c','[ "$(cat "$1")" = "$2" ]; rm -- "$1"','sh',REQUEST,token)
    # A fresh, ordinary response (including 401/404) demonstrates the filter is open.
    if http_code('/actuator/health') != '200' or http_code('/') == '503':
        raise RuntimeError('Marker released but service did not return to normal; operator check required')
    print('MAINTENANCE RELEASED', flush=True)


def main():
    p = argparse.ArgumentParser()
    mode = p.add_mutually_exclusive_group()
    mode.add_argument('--deploy', action='store_true', help='Operator-approved idle maintenance window ONLY')
    mode.add_argument('--maintenance-test', action='store_true', help='Exercise integrated marker and drain without restart')
    p.add_argument('--expected-sha256', required=True)
    args = p.parse_args()
    if os.geteuid() != 0 or not re.fullmatch(r'[0-9a-f]{64}', args.expected_sha256):
        raise ValueError('Root and a valid expected SHA256 required')
    os.umask(0o077)
    for d in (BASE/'deploy', BACKUPS, LIVE.parent):
        if d.is_symlink() or not d.is_dir() or d.stat().st_uid != 0 or d.stat().st_mode & 0o022:
            raise ValueError('Unsafe or missing root-owned directory: ' + str(d))
    if LIVE.is_symlink() or not stat.S_ISREG(LIVE.stat().st_mode) or LIVE.stat().st_uid != 0:
        raise ValueError('Unexpected live JAR')
    with LOCK.open('a') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        with tempfile.TemporaryDirectory(prefix='.backend-cd-', dir=LIVE.parent) as tmp:
            staged = Path(tmp)/'candidate.jar'
            # Read as the uploader, not root: no root access through untrusted symlinks.
            with staged.open('xb') as out:
                cmd('/usr/sbin/runuser','-u','socialhub-ci-backend','--','/usr/bin/head','-c',str(MAX+1),'--',str(CANDIDATE),stdout=out,timeout=90)
            if not 0 < staged.stat().st_size <= MAX or sha(staged) != args.expected_sha256:
                raise ValueError('Candidate size or expected SHA256 mismatch')
            verify_mount()
            expected = history()
            compare('LIVE', migrations(LIVE), expected)
            compare('CANDIDATE', migrations(staged), expected)
            require_gate(LIVE)
            require_gate(staged)
            idle()
            if not healthy(0):
                raise RuntimeError('Existing backend is not healthy')
            if not args.deploy and not args.maintenance_test:
                print('BACKEND PREFLIGHT PASS - NO DEPLOY', flush=True)
                return
            if not args.maintenance_test and sha(LIVE) == sha(staged):
                print('Identical JAR; no restart needed', flush=True)
                return
            if shutil.disk_usage(BASE).free < 1024**3:
                raise RuntimeError('Less than 1 GiB free; abort')
            token = secrets.token_hex(16)
            since = now_ms()
            create_marker(token)  # Refuses to replace an existing request.
            # From here, any exception leaves the marker in place for operator recovery.
            # The global deploy lock is held until success or failure.
            try:
                check_closed(token, since)
                idle()  # Keep the original conservative idle policy.
                if args.maintenance_test:
                    release_marker(token)
                    print('BACKEND MAINTENANCE INTEGRATION TEST PASS - NO DEPLOY', flush=True)
                    return
                saved = backup(expected)
                check_closed(token, since)
                idle()
                if history() != expected:
                    raise RuntimeError('Flyway history changed before stop')
                replaced = False
                stop_attempted = False
                try:
                    stop_attempted = True
                    stop()
                    idle()
                    if history() != expected:
                        raise RuntimeError('Flyway history changed')
                    staged.chmod(stat.S_IMODE(LIVE.stat().st_mode))
                    os.replace(staged, LIVE)
                    replaced = True
                    restart_time = now_ms()
                    start()
                    check_closed(token, restart_time)
                    if history() != expected:
                        raise RuntimeError('Unexpected Flyway change after startup')
                    idle()
                except BaseException:
                    print(f'RECOVERY: original JAR and DB backup at {saved}', file=sys.stderr, flush=True)
                    if stop_attempted and not replaced:
                        if not inspect()['State']['Running']:
                            recovery_time = now_ms()
                            start()
                            check_closed(token, recovery_time)
                        print('Original JAR retained; maintenance remains enabled', file=sys.stderr, flush=True)
                    elif replaced:
                        if history() != expected:
                            raise RuntimeError('Rollback blocked: migration history changed')
                        if inspect()['State']['Running']:
                            marker_matches(token)
                            idle()
                            stop()
                        idle()
                        if history() != expected:
                            raise RuntimeError('Rollback blocked: migration history changed')
                        restore = Path(tmp)/'restore.jar'
                        shutil.copy2(saved/'socialhub-backend.jar', restore)
                        os.replace(restore, LIVE)
                        recovery_time = now_ms()
                        start()
                        check_closed(token, recovery_time)
                        if history() != expected:
                            raise RuntimeError('Rollback history mismatch')
                        print('ROLLBACK JAR OK (database untouched; maintenance remains enabled)', file=sys.stderr, flush=True)
                    raise
                release_marker(token)
                print('BACKEND DEPLOY SUCCESS', flush=True)
            except BaseException:
                print('OPERATOR CHECK REQUIRED: token=' + token + '; check whether marker remains; do not remove it until backend is verified healthy', file=sys.stderr, flush=True)
                raise


if __name__ == '__main__':
    try:
        main()
    except Exception as e:
        print(f'BACKEND CD FAILED: {e}',file=sys.stderr,flush=True)
        sys.exit(1)
