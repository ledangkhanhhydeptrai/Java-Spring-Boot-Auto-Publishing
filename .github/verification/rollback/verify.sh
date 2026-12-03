#!/usr/bin/env bash
set -euo pipefail
# Never execute on a self-hosted runner or the production VPS.
[[ ${GITHUB_ACTIONS:-} == true && ${RUNNER_ENVIRONMENT:-} == github-hosted && $(id -u) == 0 ]]
ROOT=$(cd "$(dirname "$0")" && pwd)
BASE=/opt/socialhub
CAND=/home/socialhub-ci-backend/incoming/candidate.jar
LIVE=$BASE/backend/socialhub-backend.jar
BACKUP=$BASE/backups/backend-cd
for name in socialhub-backend socialhub-postgres; do
    if docker inspect "$name" >/dev/null 2>&1; then echo "Existing container; refusing test"; exit 1; fi
done
[[ ! -e $BASE && ! -e /home/socialhub-ci-backend ]]
if id socialhub-ci-backend >/dev/null 2>&1; then echo "Existing deploy user; refusing test"; exit 1; fi
umask 077
cleanup() { docker rm -f socialhub-backend socialhub-postgres >/dev/null 2>&1 || true; }
trap cleanup EXIT
install -d -m 700 "$BASE/deploy" "$BACKUP"
install -d -m 755 "$BASE/backend"
useradd -m socialhub-ci-backend
install -d -m 700 -o socialhub-ci-backend -g socialhub-ci-backend /home/socialhub-ci-backend/incoming
python3 - "$LIVE" "$ROOT" <<'PY'
import sys, zipfile
from pathlib import Path
live, root = map(Path, sys.argv[1:])
for path, flag, version in [(live, 'good', 'old'), (root/'bad.jar', 'bad', 'bad'), (root/'good.jar', 'good', 'new')]:
    with zipfile.ZipFile(path, 'w') as z:
        z.writestr('BOOT-INF/classes/db/migration/V1__fixture.sql', 'SELECT 1;\n')
        for name in ['MaintenanceGate','MaintenanceStatus','MaintenanceHttpFilter','MaintenanceRabbitGuard']:
            z.writestr(f'BOOT-INF/classes/com/socialhub/maintenance/{name}.class', 'fixture only')
        z.writestr('fixture-health.txt', flag)
        z.writestr('fixture-version.txt', version)
PY
chmod 644 "$LIVE"
CRC=$(python3 -c 'import zlib; n=zlib.crc32(b"SELECT 1;"); print(n if n<2**31 else n-2**32)')
docker run -d --name socialhub-postgres --network none -e POSTGRES_USER=socialhub -e POSTGRES_DB=socialhub_test -e POSTGRES_HOST_AUTH_METHOD=trust postgres:16.16
sql() { docker exec socialhub-postgres psql -X -v ON_ERROR_STOP=1 -U socialhub -d socialhub_test -Atc "$1"; }
for i in $(seq 1 60); do
    if docker exec socialhub-postgres pg_isready -h 127.0.0.1 -U socialhub -d socialhub_test >/dev/null 2>&1; then break; fi
    sleep 1
done
docker exec socialhub-postgres pg_isready -h 127.0.0.1 -U socialhub -d socialhub_test
sql "CREATE TABLE flyway_schema_history(installed_rank int,version text,script text,checksum int,success boolean); INSERT INTO flyway_schema_history VALUES(1,'1','V1__fixture.sql',$CRC,true); CREATE TABLE fanpage_auto_start(state text); INSERT INTO fanpage_auto_start VALUES('COMPLETED'); CREATE TABLE fanpage_pilot_control(enabled boolean); INSERT INTO fanpage_pilot_control VALUES(false); CREATE TABLE social_accounts(id int PRIMARY KEY,platform text,workspace_id int); INSERT INTO social_accounts VALUES(1,'THREADS',1); CREATE TABLE posts(id int PRIMARY KEY,workspace_id int); INSERT INTO posts VALUES(1,1); CREATE TABLE threads_sheet_auto_runs(id int PRIMARY KEY,account_id int,workspace_id int,state text); INSERT INTO threads_sheet_auto_runs VALUES(1,1,1,'RUNNING'); CREATE TABLE publishing_jobs(id int PRIMARY KEY,status text,post_id int,social_account_id int,attempt_count int,scheduled_at timestamptz,locked_until timestamptz,external_post_id text,published_url text,published_at timestamptz,next_retry_at timestamptz); INSERT INTO publishing_jobs(id,status) VALUES(1,'PUBLISHED'); INSERT INTO publishing_jobs(id,status,post_id,social_account_id,attempt_count,scheduled_at) VALUES(2,'PENDING',1,1,0,'2099-01-01 00:00:00+00'); CREATE TABLE threads_sheet_auto_jobs(job_id int PRIMARY KEY,run_id int,scheduled_at timestamptz,source_row int); INSERT INTO threads_sheet_auto_jobs VALUES(2,1,'2099-01-01 00:00:00+00',2); CREATE TABLE publishing_attempts(publishing_job_id int); CREATE TABLE fixture_data(value text); INSERT INTO fixture_data VALUES('preserve-me');"
docker exec -i socialhub-postgres psql -X -v ON_ERROR_STOP=1 -U socialhub -d socialhub_test < "$ROOT/fanpage_fixture.sql"
# No secrets, no remote hosts. Only localhost HTTP is published.
docker run -d --name socialhub-backend -p 127.0.0.1:10000:10000 \
    -v "$LIVE:/app/app.jar:ro" -v "$ROOT/backend_fixture.py:/fixture.py:ro" python:3.12-slim python /fixture.py
http() { curl -sS --max-time 5 -o /dev/null -w '%{http_code}' "http://127.0.0.1:10000$1"; }
for i in $(seq 1 60); do
    if [[ $(http /actuator/health 2>/dev/null || true) == 200 ]]; then break; fi
    sleep 1
done
[[ $(http /actuator/health) == 200 ]]
hash() { sha256sum "$1" | cut -d ' ' -f 1; }
stage() { install -m 600 -o socialhub-ci-backend -g socialhub-ci-backend "$ROOT/$1" "$CAND"; }
old=$(hash "$LIVE")
stage bad.jar
bad=$(hash "$CAND")
# Check the existing fail-closed guard before exercising failure recovery.
snapshot() { sql "SELECT md5(jsonb_build_array((SELECT jsonb_agg(to_jsonb(x) ORDER BY to_jsonb(x)) FROM publishing_jobs x),(SELECT jsonb_agg(to_jsonb(x) ORDER BY to_jsonb(x)) FROM publishing_attempts x),(SELECT jsonb_agg(to_jsonb(x) ORDER BY to_jsonb(x)) FROM threads_sheet_auto_jobs x),(SELECT jsonb_agg(to_jsonb(x) ORDER BY to_jsonb(x)) FROM threads_sheet_auto_runs x),(SELECT jsonb_agg(to_jsonb(x) ORDER BY to_jsonb(x)) FROM facebook_bulk_runs x),(SELECT jsonb_agg(to_jsonb(x) ORDER BY to_jsonb(x)) FROM facebook_bulk_run_jobs x),(SELECT jsonb_agg(to_jsonb(x) ORDER BY to_jsonb(x)) FROM fanpage_auto_start x),(SELECT jsonb_agg(to_jsonb(x) ORDER BY to_jsonb(x)) FROM fanpage_pilot_control x),(SELECT jsonb_agg(to_jsonb(x) ORDER BY to_jsonb(x)) FROM google_sheet_connections x),(SELECT jsonb_agg(to_jsonb(x) ORDER BY to_jsonb(x)) FROM fanpage_media_preparations x),(SELECT jsonb_agg(to_jsonb(x) ORDER BY to_jsonb(x)) FROM fanpage_media_parts x),(SELECT jsonb_agg(to_jsonb(x) ORDER BY to_jsonb(x)) FROM fanpage_media_part_assets x),(SELECT jsonb_agg(to_jsonb(x) ORDER BY to_jsonb(x)) FROM posts x),(SELECT jsonb_agg(to_jsonb(x) ORDER BY to_jsonb(x)) FROM post_media x),(SELECT jsonb_agg(to_jsonb(x) ORDER BY to_jsonb(x)) FROM social_accounts x),(SELECT jsonb_agg(to_jsonb(x) ORDER BY to_jsonb(x)) FROM excel_imports x),(SELECT jsonb_agg(to_jsonb(x) ORDER BY to_jsonb(x)) FROM excel_import_rows x),(SELECT jsonb_agg(to_jsonb(x) ORDER BY to_jsonb(x)) FROM google_sheet_resolved_rows x))::text);"; }
baseline=$(snapshot)
# An unmapped pending job must remain blocked.
sql "INSERT INTO publishing_jobs(id,status) VALUES(3,'PENDING');"
if python3 "$ROOT/deployer.py" --deploy --expected-sha256 "$bad" > /tmp/socialhub-busy-test.log 2>&1; then echo 'Busy deployment unexpectedly succeeded'; exit 1; fi
cat /tmp/socialhub-busy-test.log
grep -F 'DEPLOY BLOCKED: active Fanpage' /tmp/socialhub-busy-test.log
[[ $(hash "$LIVE") == "$old" && $(http /) == 200 ]]
[[ -z $(ls -A "$BACKUP") ]]
sql "DELETE FROM publishing_jobs WHERE id=3;"
for state in PROCESSING NEEDS_REVIEW FAILED; do
    sql "UPDATE publishing_jobs SET status='$state' WHERE id=2;"
    if python3 "$ROOT/deployer.py" --expected-sha256 "$bad" > /tmp/socialhub-guard-test.log 2>&1; then echo "Unsafe $state allowed"; exit 1; fi
    grep -F 'DEPLOY BLOCKED:' /tmp/socialhub-guard-test.log
done
sql "UPDATE publishing_jobs SET status='PENDING' WHERE id=2;"
sql "UPDATE threads_sheet_auto_runs SET state='PREPARING' WHERE id=1;"
if python3 "$ROOT/deployer.py" --expected-sha256 "$bad"; then echo 'Preparing run allowed'; exit 1; fi
sql "UPDATE threads_sheet_auto_runs SET state='RUNNING' WHERE id=1;"
[[ $(snapshot) == "$baseline" ]]
python3 "$ROOT/deployer.py" --expected-sha256 "$bad"
blocked_fanpage() {
    if python3 "$ROOT/deployer.py" --expected-sha256 "$bad" > /tmp/socialhub-fanpage-guard.log 2>&1; then echo 'Unsafe Fanpage allowed'; exit 1; fi
    grep -F 'DEPLOY BLOCKED:' /tmp/socialhub-fanpage-guard.log
    [[ $(hash "$LIVE") == "$old" && $(http /) == 200 ]]
}
sql "UPDATE fanpage_auto_start SET state='RUNNING' WHERE run_id=10;"
blocked_fanpage
sql "UPDATE fanpage_auto_start SET state='PAUSED' WHERE run_id=10;"
[[ $(snapshot) == "$baseline" ]]
sql "UPDATE fanpage_pilot_control SET enabled=true WHERE run_id=10;"
blocked_fanpage
sql "UPDATE fanpage_pilot_control SET enabled=false WHERE run_id=10;"
[[ $(snapshot) == "$baseline" ]]
sql "UPDATE publishing_jobs SET attempt_count=1 WHERE id=11;"
blocked_fanpage
sql "UPDATE publishing_jobs SET attempt_count=0 WHERE id=11;"
[[ $(snapshot) == "$baseline" ]]
sql "INSERT INTO publishing_attempts VALUES(11);"
blocked_fanpage
sql "DELETE FROM publishing_attempts WHERE publishing_job_id=11;"
[[ $(snapshot) == "$baseline" ]]
sql "UPDATE publishing_jobs SET processing_started_at=now() WHERE id=11;"
blocked_fanpage
sql "UPDATE publishing_jobs SET processing_started_at=NULL WHERE id=11;"
[[ $(snapshot) == "$baseline" ]]
sql "UPDATE publishing_jobs SET status='PROCESSING' WHERE id=11;"
blocked_fanpage
sql "UPDATE publishing_jobs SET status='PENDING' WHERE id=11;"
[[ $(snapshot) == "$baseline" ]]
sql "UPDATE publishing_jobs SET status='NEEDS_REVIEW' WHERE id=11;"
blocked_fanpage
sql "UPDATE publishing_jobs SET status='PENDING' WHERE id=11;"
[[ $(snapshot) == "$baseline" ]]
sql "UPDATE publishing_jobs SET status='FAILED' WHERE id=11;"
blocked_fanpage
sql "UPDATE publishing_jobs SET status='PENDING' WHERE id=11;"
[[ $(snapshot) == "$baseline" ]]
sql "UPDATE fanpage_media_parts SET publishing_job_id=NULL WHERE part_number=2;"
blocked_fanpage
sql "UPDATE fanpage_media_parts SET publishing_job_id=11 WHERE part_number=2;"
[[ $(snapshot) == "$baseline" ]]
sql "UPDATE fanpage_media_parts SET asset_count=2 WHERE part_number=2;"
blocked_fanpage
sql "UPDATE fanpage_media_parts SET asset_count=1 WHERE part_number=2;"
[[ $(snapshot) == "$baseline" ]]
sql "UPDATE fanpage_media_part_assets SET public_url=NULL WHERE part_number=2;"
blocked_fanpage
sql "UPDATE fanpage_media_part_assets SET public_url='https://example.invalid/video' WHERE part_number=2;"
[[ $(snapshot) == "$baseline" ]]
sql "UPDATE facebook_bulk_run_jobs SET bulk_run_id=99 WHERE id=10;"
blocked_fanpage
sql "UPDATE facebook_bulk_run_jobs SET bulk_run_id=10 WHERE id=10;"
[[ $(snapshot) == "$baseline" ]]
sql "UPDATE publishing_jobs SET published_url=NULL WHERE id=10;"
blocked_fanpage
sql "UPDATE publishing_jobs SET published_url='https://example.invalid/published' WHERE id=10;"
[[ $(snapshot) == "$baseline" ]]
sql "UPDATE google_sheet_connections SET sync_status='ERROR' WHERE id=10;"
blocked_fanpage
sql "UPDATE google_sheet_connections SET sync_status='SYNCED' WHERE id=10;"
[[ $(snapshot) == "$baseline" ]]
sql "UPDATE fanpage_media_preparations SET receipt_written_at=now() WHERE id=10;"
blocked_fanpage
sql "UPDATE fanpage_media_preparations SET receipt_written_at=NULL WHERE id=10;"
[[ $(snapshot) == "$baseline" ]]
# Verify that a still-safe schedule change and published receipt change alter the deployer fingerprint.
python3 - "$ROOT/deployer.py" <<'PYTEST'
import runpy,sys
m=runpy.run_path(sys.argv[1]); idle=m['idle']; cmd=m['cmd']
def change(q):
    cmd('/usr/bin/docker','exec','socialhub-postgres','psql','-X','-v','ON_ERROR_STOP=1','-U','socialhub','-d','socialhub_test','-c',q)
baseline=idle()
assert baseline[0]==2, baseline
for forward, reverse in [
    ("UPDATE publishing_jobs SET scheduled_at='2099-01-02' WHERE id=11", "UPDATE publishing_jobs SET scheduled_at='2099-01-01' WHERE id=11"),
    ("UPDATE publishing_jobs SET published_url='https://example.invalid/changed' WHERE id=10", "UPDATE publishing_jobs SET published_url='https://example.invalid/published' WHERE id=10"),
    ("UPDATE excel_import_rows SET processing_status='IMPORTED' WHERE id=10", "UPDATE excel_import_rows SET processing_status='AUTO_SCHEDULED' WHERE id=10"),
    ("UPDATE fanpage_media_preparations SET source_date='2099-01-02' WHERE id=10", "UPDATE fanpage_media_preparations SET source_date='2099-01-01' WHERE id=10"),
    ("UPDATE fanpage_media_part_assets SET public_url='https://example.invalid/changed-video' WHERE part_number=2; UPDATE post_media SET public_url='https://example.invalid/changed-video',source_url='https://example.invalid/changed-video' WHERE post_id=12", "UPDATE fanpage_media_part_assets SET public_url='https://example.invalid/video' WHERE part_number=2; UPDATE post_media SET public_url='https://example.invalid/video',source_url='https://example.invalid/video' WHERE post_id=12"),
    ("INSERT INTO publishing_attempts VALUES(10)", "DELETE FROM publishing_attempts WHERE publishing_job_id=10")]:
    change(forward)
    assert idle()!=baseline, 'Snapshot did not detect change'
    change(reverse)
    assert idle()==baseline, 'Snapshot not restored'
PYTEST
[[ $(snapshot) == "$baseline" ]]
echo 'V2.3 PER-RECORD FINGERPRINT REGRESSION PASS'
echo 'PAUSED FANPAGE GUARD AND SNAPSHOT PASS'
echo 'MAPPED THREADS PENDING PREFLIGHT PASS'
echo 'BUSY GUARD PASS'
# Exercise the updated deployer, including its actual health timeout and rollback.
if python3 "$ROOT/deployer.py" --deploy --expected-sha256 "$bad" > /tmp/socialhub-rollback-test.log 2>&1; then echo 'Bad candidate unexpectedly succeeded'; exit 1; fi
cat /tmp/socialhub-rollback-test.log
grep -F 'ROLLBACK JAR OK (database untouched; maintenance remains enabled)' /tmp/socialhub-rollback-test.log
[[ $(hash "$LIVE") == "$old" && $(http /actuator/health) == 200 && $(http /) == 503 ]]
[[ $(sql 'SELECT value FROM fixture_data;') == preserve-me && $(sql 'SELECT count(*) FROM publishing_jobs;') == 4 && $(snapshot) == "$baseline" ]]
[[ $(sql 'SELECT checksum FROM flyway_schema_history;') == "$CRC" ]]
saved=$(find "$BACKUP" -mindepth 1 -maxdepth 1 -type d -print)
[[ -n $saved && $(hash "$saved/socialhub-backend.jar") == "$old" ]]
docker exec -i socialhub-postgres pg_restore -l < "$saved/database.dump" >/dev/null
echo 'ROLLBACK JAR PASS; MAINTENANCE RETAINED; DATABASE UNCHANGED'
# Operator recovery in the isolated fixture only, after health and digest checks.
docker exec socialhub-backend rm /tmp/socialhub-maintenance.request
[[ $(http /) == 200 ]]
stage good.jar
good=$(hash "$CAND")
python3 "$ROOT/deployer.py" --deploy --expected-sha256 "$good"
[[ $(hash "$LIVE") == "$good" && $(http /actuator/health) == 200 && $(http /) == 200 ]]
[[ $(sql 'SELECT value FROM fixture_data;') == preserve-me && $(snapshot) == "$baseline" ]]
echo 'SUCCESSFUL DEPLOY AFTER RECOVERY PASS'
echo 'PENDING JOBS AND SCHEDULES PRESERVED PASS'
echo 'ISOLATED ROLLBACK VERIFICATION PASS'
