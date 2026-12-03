#!/usr/bin/python3
"""Maintenance deployment; only pristine mapped Threads or paused multi-media Fanpage PENDING jobs may remain."""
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
    r = cmd('/usr/bin/docker', 'exec', '-e', 'PGOPTIONS=-c statement_timeout=10000 -c lock_timeout=3000 -c default_transaction_read_only=on -c jit=off', PG,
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
    # Narrow exception: pristine Threads and explicitly paused, fully mapped multi-media Fanpage runs.
    # A PENDING job is durable state, not an in-flight network operation.
    result = json.loads(sql("""
        WITH fan_scope AS MATERIALIZED (
            SELECT r.id AS run_id, r.workspace_id, g.connection_id,
                   md5(jsonb_build_array(to_jsonb(r),to_jsonb(g),to_jsonb(t),to_jsonb(c))::text) AS scope_hash
            FROM facebook_bulk_runs r
            JOIN fanpage_pilot_control g ON g.run_id=r.id AND g.workspace_id=r.workspace_id
            JOIN fanpage_auto_start t ON t.run_id=r.id AND t.workspace_id=r.workspace_id AND t.connection_id=g.connection_id
            JOIN google_sheet_connections c ON c.id=g.connection_id AND c.workspace_id=r.workspace_id
            WHERE r.status='RUNNING' AND g.enabled IS FALSE AND t.state='PAUSED'
              AND c.sync_status='SYNCED' AND c.writeback_enabled IS TRUE
              AND (SELECT count(*) FROM fanpage_auto_start t2 WHERE t2.run_id=r.id)=1
              AND EXISTS (SELECT 1 FROM facebook_bulk_run_jobs b JOIN publishing_jobs j ON j.id=b.publishing_job_id
                          WHERE b.bulk_run_id=r.id AND j.status IS DISTINCT FROM 'PUBLISHED')
        ), fan_sources AS MATERIALIZED (
            SELECT v.*
            FROM (SELECT DISTINCT workspace_id,connection_id FROM fan_scope) s
            CROSS JOIN LATERAL (
                SELECT v0.* FROM fanpage_media_job_sources v0
                WHERE v0.workspace_id=s.workspace_id AND v0.connection_id=s.connection_id
                OFFSET 0
            ) v
        ), fan_member_keys AS MATERIALIZED (
            SELECT s.run_id, b.publishing_job_id AS id, j.status,
                (j.id IS NOT NULL AND v.publishing_job_id IS NOT NULL
                 AND f.id IS NOT NULL AND part.publishing_job_id=j.id
                 AND f.receipt_error IS NULL
                 AND NOT EXISTS (SELECT 1 FROM fanpage_media_parts z
                     LEFT JOIN facebook_bulk_run_jobs bm ON bm.publishing_job_id=z.publishing_job_id
                     WHERE z.preparation_id=f.id AND bm.bulk_run_id IS DISTINCT FROM s.run_id)
                 AND ((j.status='PUBLISHED' AND j.published_at IS NOT NULL
                       AND nullif(btrim(j.external_post_id),'') IS NOT NULL
                       AND nullif(btrim(j.published_url),'') IS NOT NULL
                       AND j.locked_until IS NULL AND j.next_retry_at IS NULL)
                   OR (j.status='PENDING' AND j.attempt_count=0 AND j.scheduled_at IS NOT NULL
                       AND j.locked_until IS NULL AND j.processing_started_at IS NULL
                       AND j.external_post_id IS NULL AND j.published_url IS NULL AND j.published_at IS NULL
                       AND j.next_retry_at IS NULL AND j.last_error IS NULL AND f.receipt_written_at IS NULL
                       AND NOT EXISTS (SELECT 1 FROM publishing_attempts pa WHERE pa.publishing_job_id=j.id)))) IS TRUE AS safe,
                s.scope_hash, b.id AS mapping_id, j.id AS job_id,
                md5(to_jsonb(v)::text) AS source_hash,
                f.id AS prep_id, part.preparation_id AS part_prep_id,
                part.part_number AS part_no, child.id AS child_id, parent.id AS parent_id,
                a.id AS account_id, e.id AS import_id, x.id AS excel_row_id
            FROM fan_scope s JOIN facebook_bulk_run_jobs b ON b.bulk_run_id=s.run_id
            LEFT JOIN publishing_jobs j ON j.id=b.publishing_job_id
            LEFT JOIN fan_sources v ON v.publishing_job_id=j.id AND v.workspace_id=s.workspace_id
                AND v.connection_id=s.connection_id AND v.account_id=j.social_account_id AND v.child_post_id=j.post_id
            LEFT JOIN fanpage_media_preparations f ON f.id=v.preparation_id
            LEFT JOIN fanpage_media_parts part ON part.preparation_id=f.id AND part.part_number=v.part_number
            LEFT JOIN posts child ON child.id=j.post_id
            LEFT JOIN posts parent ON parent.id=f.parent_post_id
            LEFT JOIN social_accounts a ON a.id=j.social_account_id
            LEFT JOIN excel_imports e ON e.id=f.import_id
            LEFT JOIN excel_import_rows x ON x.id=f.excel_row_id
), h_mapping AS MATERIALIZED (
            SELECT z.id AS id, md5(to_jsonb(z)::text) AS digest
            FROM facebook_bulk_run_jobs z
            JOIN (SELECT DISTINCT mapping_id AS id FROM fan_member_keys WHERE mapping_id IS NOT NULL) k ON k.id=z.id
        ), h_job AS MATERIALIZED (
            SELECT z.id AS id, md5(to_jsonb(z)::text) AS digest
            FROM publishing_jobs z
            JOIN (SELECT DISTINCT job_id AS id FROM fan_member_keys WHERE job_id IS NOT NULL) k ON k.id=z.id
        ), h_prep AS MATERIALIZED (
            SELECT z.id AS id, md5(to_jsonb(z)::text) AS digest
            FROM fanpage_media_preparations z
            JOIN (SELECT DISTINCT prep_id AS id FROM fan_member_keys WHERE prep_id IS NOT NULL) k ON k.id=z.id
        ), h_account AS MATERIALIZED (
            SELECT z.id AS id, md5(to_jsonb(z)::text) AS digest
            FROM social_accounts z
            JOIN (SELECT DISTINCT account_id AS id FROM fan_member_keys WHERE account_id IS NOT NULL) k ON k.id=z.id
        ), h_import AS MATERIALIZED (
            SELECT z.id AS id, md5(to_jsonb(z)::text) AS digest
            FROM excel_imports z
            JOIN (SELECT DISTINCT import_id AS id FROM fan_member_keys WHERE import_id IS NOT NULL) k ON k.id=z.id
        ), h_excel_row AS MATERIALIZED (
            SELECT z.id AS id, md5(to_jsonb(z)::text) AS digest
            FROM excel_import_rows z
            JOIN (SELECT DISTINCT excel_row_id AS id FROM fan_member_keys WHERE excel_row_id IS NOT NULL) k ON k.id=z.id
        ), h_posts AS MATERIALIZED (
            SELECT z.id, md5(to_jsonb(z)::text) AS digest FROM posts z
            JOIN (SELECT child_id AS id FROM fan_member_keys WHERE child_id IS NOT NULL
                  UNION SELECT parent_id AS id FROM fan_member_keys WHERE parent_id IS NOT NULL) k ON k.id=z.id
        ), h_parts AS MATERIALIZED (
            SELECT z.preparation_id,z.part_number,md5(to_jsonb(z)::text) AS digest
            FROM fanpage_media_parts z
            JOIN (SELECT DISTINCT part_prep_id,part_no FROM fan_member_keys WHERE part_prep_id IS NOT NULL) k
              ON k.part_prep_id=z.preparation_id AND k.part_no=z.part_number
        ), h_assets AS MATERIALIZED (
            SELECT z.preparation_id,z.part_number,
                   md5(jsonb_agg(to_jsonb(z) ORDER BY z.asset_number)::text) AS digest
            FROM fanpage_media_part_assets z
            JOIN (SELECT DISTINCT prep_id,part_no FROM fan_member_keys WHERE prep_id IS NOT NULL AND part_no IS NOT NULL) k
              ON k.prep_id=z.preparation_id AND k.part_no=z.part_number
            GROUP BY z.preparation_id,z.part_number
        ), h_media AS MATERIALIZED (
            SELECT z.post_id AS id, md5(jsonb_agg(to_jsonb(z) ORDER BY to_jsonb(z))::text) AS digest
            FROM post_media z
            JOIN (SELECT DISTINCT child_id AS id FROM fan_member_keys WHERE child_id IS NOT NULL) k ON k.id=z.post_id
            GROUP BY z.post_id
        ), h_attempts AS MATERIALIZED (
            SELECT z.publishing_job_id AS id, md5(jsonb_agg(to_jsonb(z) ORDER BY to_jsonb(z))::text) AS digest
            FROM publishing_attempts z
            JOIN (SELECT DISTINCT job_id AS id FROM fan_member_keys WHERE job_id IS NOT NULL) k ON k.id=z.publishing_job_id
            GROUP BY z.publishing_job_id
        ), fan_members AS MATERIALIZED (
            SELECT k.run_id,k.id,k.status,k.safe,
                   md5(jsonb_build_array(k.scope_hash,k.source_hash,
                       h_mapping.digest, h_job.digest, h_prep.digest, h_account.digest, h_import.digest, h_excel_row.digest, hc.digest, hp.digest, ht.digest, ha.digest, h_media.digest, h_attempts.digest)::text) AS member_hash
            FROM fan_member_keys k
            LEFT JOIN h_mapping ON h_mapping.id=k.mapping_id
            LEFT JOIN h_job ON h_job.id=k.job_id
            LEFT JOIN h_prep ON h_prep.id=k.prep_id
            LEFT JOIN h_account ON h_account.id=k.account_id
            LEFT JOIN h_import ON h_import.id=k.import_id
            LEFT JOIN h_excel_row ON h_excel_row.id=k.excel_row_id
            LEFT JOIN h_posts hc ON hc.id=k.child_id
            LEFT JOIN h_posts hp ON hp.id=k.parent_id
            LEFT JOIN h_parts ht ON ht.preparation_id=k.part_prep_id AND ht.part_number=k.part_no
            LEFT JOIN h_assets ha ON ha.preparation_id=k.prep_id AND ha.part_number=k.part_no
            LEFT JOIN h_media ON h_media.id=k.child_id
            LEFT JOIN h_attempts ON h_attempts.id=k.job_id
        ), fan_checks AS MATERIALIZED (
            SELECT run_id, bool_and(safe) AND count(*)=count(DISTINCT id) AS safe,
                   md5(jsonb_agg(jsonb_build_array(id,member_hash) ORDER BY id,member_hash)::text) AS run_hash
            FROM fan_members GROUP BY run_id
        ), pending AS (
            SELECT j.id, to_jsonb(j) AS job_data, to_jsonb(m) AS mapping_data,
                   r.id AS run_id, r.state AS run_state,
                   (j.status = 'PENDING' AND a.platform = 'THREADS'
                    AND j.attempt_count = 0 AND j.scheduled_at IS NOT NULL
                    AND j.locked_until IS NULL AND j.external_post_id IS NULL
                    AND j.published_url IS NULL AND j.published_at IS NULL
                    AND j.next_retry_at IS NULL
                    AND m.job_id IS NOT NULL AND r.id IS NOT NULL
                    AND r.account_id = j.social_account_id
                    AND r.workspace_id = a.workspace_id AND p.workspace_id = r.workspace_id
                    AND j.scheduled_at = m.scheduled_at
                    AND r.state IN ('RUNNING','PAUSED')
                    AND NOT EXISTS (SELECT 1 FROM publishing_attempts pa WHERE pa.publishing_job_id=j.id)) IS TRUE AS safe
            FROM publishing_jobs j
            LEFT JOIN social_accounts a ON a.id=j.social_account_id
            LEFT JOIN posts p ON p.id=j.post_id
            LEFT JOIN threads_sheet_auto_jobs m ON m.job_id=j.id
            LEFT JOIN threads_sheet_auto_runs r ON r.id=m.run_id
            WHERE j.status IS DISTINCT FROM 'PUBLISHED' AND a.platform IS DISTINCT FROM 'FACEBOOK_PAGE'
            UNION ALL
            SELECT j.id,to_jsonb(j),jsonb_build_object('fanpage_run_hash',fc.run_hash),
                   fm.run_id,'PAUSED', (fm.safe AND fc.safe AND fm.status='PENDING') IS TRUE
            FROM publishing_jobs j JOIN social_accounts a ON a.id=j.social_account_id AND a.platform='FACEBOOK_PAGE'
            LEFT JOIN fan_members fm ON fm.id=j.id
            LEFT JOIN fan_checks fc ON fc.run_id=fm.run_id
            WHERE j.status IS DISTINCT FROM 'PUBLISHED'
        )
        SELECT json_build_object(
            'fanpage', (SELECT count(*) FROM fanpage_auto_start WHERE state IS NULL OR state NOT IN ('COMPLETED','PAUSED')),
            'gates', (SELECT count(*) FROM fanpage_pilot_control WHERE enabled IS DISTINCT FROM FALSE),
            'preparing', (SELECT count(*) FROM threads_sheet_auto_runs WHERE state IS NULL OR state IN ('QUEUED','PREPARING')),
            'unsafe', count(*) FILTER (WHERE NOT safe) + count(*) - count(DISTINCT id),
            'pending', count(*) FILTER (WHERE safe),
            'fingerprint', md5(coalesce(jsonb_agg(jsonb_build_array(id,job_data,mapping_data,run_id,run_state) ORDER BY id)::text,'[]'))
        ) FROM pending;
    """))
    if any(result[k] != 0 for k in ('fanpage','gates','preparing','unsafe')):
        raise RuntimeError('DEPLOY BLOCKED: active Fanpage states={fanpage}, enabled gates={gates}, Threads preparing={preparing}, unsafe jobs={unsafe}'.format(**result))
    if not isinstance(result['pending'], int) or not re.fullmatch(r'[0-9a-f]{32}', result['fingerprint']):
        raise RuntimeError('Unexpected pending snapshot')
    print(f"Idle guard PASS (safe Threads/Fanpage PENDING={result['pending']}; no unsafe jobs)", flush=True)
    return result['pending'], result['fingerprint']


def verify_preserved(expected_pending):
    if idle() != expected_pending:
        raise RuntimeError('Pending job or mapping snapshot changed while maintenance was active; operator check required')
    print(f'PENDING SNAPSHOT VERIFIED ({expected_pending[0]} jobs)', flush=True)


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
                expected_pending = idle()  # Snapshot only after the admission gate is drained.
                if args.maintenance_test:
                    check_closed(token, since)
                    verify_preserved(expected_pending)
                    release_marker(token)
                    print('BACKEND MAINTENANCE INTEGRATION TEST PASS - NO DEPLOY', flush=True)
                    return
                saved = backup(expected)
                check_closed(token, since)
                verify_preserved(expected_pending)
                if history() != expected:
                    raise RuntimeError('Flyway history changed before stop')
                replaced = False
                stop_attempted = False
                try:
                    stop_attempted = True
                    stop()
                    verify_preserved(expected_pending)
                    if history() != expected:
                        raise RuntimeError('Flyway history changed')
                    staged.chmod(stat.S_IMODE(LIVE.stat().st_mode))
                    os.replace(staged, LIVE)
                    replaced = True
                    restart_time = now_ms()
                    start()
                    if inside('sha256sum', '/app/app.jar').split()[0] != args.expected_sha256:
                        raise RuntimeError('Running JAR digest differs from candidate')
                    check_closed(token, restart_time)
                    if history() != expected:
                        raise RuntimeError('Unexpected Flyway change after startup')
                    verify_preserved(expected_pending)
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
                            verify_preserved(expected_pending)
                            stop()
                        verify_preserved(expected_pending)
                        if history() != expected:
                            raise RuntimeError('Rollback blocked: migration history changed')
                        restore = Path(tmp)/'restore.jar'
                        shutil.copy2(saved/'socialhub-backend.jar', restore)
                        os.replace(restore, LIVE)
                        recovery_time = now_ms()
                        start()
                        if inside('sha256sum', '/app/app.jar').split()[0] != sha(saved/'socialhub-backend.jar'):
                            raise RuntimeError('Running rollback JAR digest mismatch')
                        check_closed(token, recovery_time)
                        if history() != expected:
                            raise RuntimeError('Rollback history mismatch')
                        verify_preserved(expected_pending)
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
