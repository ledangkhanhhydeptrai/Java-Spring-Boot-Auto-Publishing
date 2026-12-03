#!/usr/bin/env bash
set -euo pipefail
[[ ${GITHUB_ACTIONS:-} == true && ${RUNNER_ENVIRONMENT:-} == github-hosted ]]
[[ ${PG_FIXTURE_ID:-} =~ ^[0-9a-f]{12,64}$ ]]
[[ $(docker inspect -f '{{.Config.Image}}' "$PG_FIXTURE_ID") == postgres:16.16 ]]
ROOT=$(cd "$(dirname "$0")" && pwd)
JAR=$(realpath target/socialhub-backend-1.0.0.jar)
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
export TMP JAR
python3 - <<'PY'
from pathlib import Path
import os, zipfile, hashlib
p=Path(os.environ['TMP'])
for d in ['lib','baseline','target','failure']: (p/d).mkdir()
with zipfile.ZipFile(os.environ['JAR']) as z:
    for n in z.namelist():
        if n.startswith('BOOT-INF/lib/') and n.endswith('.jar'):
            (p/'lib'/Path(n).name).write_bytes(z.read(n))
        elif n.startswith('BOOT-INF/classes/db/migration/') and n.endswith('.sql'):
            name=Path(n).name
            data=z.read(n)
            (p/'target'/name).write_bytes(data)
            if name!='V60__drive_workspace_root_requests.sql': (p/'baseline'/name).write_bytes(data)
    assert (p/'baseline'/'V59__fanpage_multi_media_dispatch.sql').is_file()
    v60=p/'target'/'V60__drive_workspace_root_requests.sql'
    assert hashlib.sha256(v60.read_bytes().replace(b'\r\n',b'\n').replace(b'\r',b'\n')).hexdigest()=='afb5b39868188a0986278d01570ac3b455045ae615e5b7bc3352f7e878a836be'
    import shutil
    for src in (p/'target').glob('*.sql'): shutil.copyfile(src,p/'failure'/src.name)
    with (p/'failure'/v60.name).open('ab') as out: out.write(b'\nSELECT 1/0;\n')
PY
javac -cp "$TMP/lib/*" -d "$TMP" "$ROOT/FlywayCheck.java"
flyway() { java -cp "$TMP:$TMP/lib/*" FlywayCheck "$1" "$TMP/$2"; }
sql() { docker exec "$PG_FIXTURE_ID" psql -X -v ON_ERROR_STOP=1 -U fixture -d socialhub_migration_test -Atc "$1"; }
[[ $(sql "SELECT count(*) FROM information_schema.tables WHERE table_schema='public';") == 0 ]]
flyway migrate baseline
flyway validate baseline
# Real schema, synthetic rows only. No application secrets or live accounts.
sql "INSERT INTO workspaces(id,name) VALUES ('00000000-0000-0000-0000-000000000001','Fixture A'),('00000000-0000-0000-0000-000000000002','Fixture B');
INSERT INTO users(id,email,password_hash,display_name) VALUES ('00000000-0000-0000-0000-000000000003','fixture@example.invalid','not-a-real-hash','Fixture');
INSERT INTO social_accounts(id,workspace_id,platform,external_account_id,display_name) VALUES ('00000000-0000-0000-0000-000000000004','00000000-0000-0000-0000-000000000001','THREADS','fixture','Fixture');
INSERT INTO posts(id,workspace_id,content) VALUES ('00000000-0000-0000-0000-000000000005','00000000-0000-0000-0000-000000000001','pending fixture'),('00000000-0000-0000-0000-000000000006','00000000-0000-0000-0000-000000000001','published fixture');
INSERT INTO publishing_jobs(id,post_id,social_account_id,status,scheduled_at,published_at,published_url,external_post_id) VALUES ('00000000-0000-0000-0000-000000000007','00000000-0000-0000-0000-000000000005','00000000-0000-0000-0000-000000000004','PENDING','2099-01-01',NULL,NULL,NULL),('00000000-0000-0000-0000-000000000008','00000000-0000-0000-0000-000000000006','00000000-0000-0000-0000-000000000004','PUBLISHED','2026-01-01','2026-01-01','https://example.invalid/published','fixture-post');
INSERT INTO publishing_attempts(publishing_job_id,attempt_number,status) VALUES ('00000000-0000-0000-0000-000000000008',1,'SUCCESS');"
history() { sql "SELECT version,script,checksum,success FROM flyway_schema_history WHERE version<>'60' ORDER BY installed_rank;"; }
# Preserve all pre-existing table data, not only job counts. Filter pg_dump's random restrict key.
dump_data() { docker exec "$PG_FIXTURE_ID" pg_dump -U fixture -d socialhub_migration_test --data-only --no-owner --no-privileges --exclude-table=public.flyway_schema_history --exclude-table=public.drive_workspace_root_requests | sed -E '/^\\(un)?restrict /d'; }
history > "$TMP/history.before"
dump_data > "$TMP/data.before"
# Negative test: fail inside V60 after its DDL. PostgreSQL must roll back the table and index.
if flyway migrate failure > "$TMP/expected-failure.log" 2>&1; then echo 'Invalid migration succeeded'; exit 1; fi
cat "$TMP/expected-failure.log"
grep -Ei 'division by zero|22012' "$TMP/expected-failure.log"
[[ $(sql "SELECT to_regclass('public.drive_workspace_root_requests') IS NULL AND to_regclass('public.drive_workspace_root_one_approved') IS NULL;") == t ]]
[[ $(sql "SELECT count(*) FROM flyway_schema_history WHERE version='60' OR NOT success;") == 0 ]]
history > "$TMP/history.failed"; cmp "$TMP/history.before" "$TMP/history.failed"
dump_data > "$TMP/data.failed"; cmp "$TMP/data.before" "$TMP/data.failed"
echo 'FAILED MIGRATION TRANSACTION ROLLBACK PASS'
flyway migrate target
flyway validate target
[[ $(sql "SELECT count(*) FROM flyway_schema_history WHERE version='60' AND script='V60__drive_workspace_root_requests.sql' AND checksum=-2004936466 AND success;") == 1 ]]
history > "$TMP/history.after"; cmp "$TMP/history.before" "$TMP/history.after"
dump_data > "$TMP/data.after"; cmp "$TMP/data.before" "$TMP/data.after"
echo 'V60 FLYWAY AND OLD DATA PRESERVATION PASS'
# Registry DB constraints: pending default, unique approved root, valid status/timestamp.
A=00000000-0000-0000-0000-000000000001; B=00000000-0000-0000-0000-000000000002; U=00000000-0000-0000-0000-000000000003
sql "INSERT INTO drive_workspace_root_requests(workspace_id,root_id,requested_by) VALUES ('$A','fixture_root_01','$U'),('$B','fixture_root_01','$U');"
[[ $(sql "SELECT count(*) FROM drive_workspace_root_requests WHERE status='PENDING' AND reviewed_at IS NULL;") == 2 ]]
sql "UPDATE drive_workspace_root_requests SET status='APPROVED',reviewed_at=now() WHERE workspace_id='$A';"
if sql "UPDATE drive_workspace_root_requests SET status='APPROVED',reviewed_at=now() WHERE workspace_id='$B';"; then echo 'Duplicate approved root allowed'; exit 1; fi
if sql "UPDATE drive_workspace_root_requests SET status='REVOKED' WHERE workspace_id='$B';"; then echo 'Invalid review timestamp allowed'; exit 1; fi
if sql "INSERT INTO drive_workspace_root_requests(workspace_id,root_id,requested_by) VALUES ('$A','bad!','$U');"; then echo 'Invalid root allowed'; exit 1; fi
[[ $(sql "SELECT count(*) FROM drive_workspace_root_requests WHERE status='APPROVED';") == 1 ]]
# Probe previous migration-set validation only; not evidence of old Spring Boot startup compatibility.
flyway validate baseline
flyway migrate baseline
[[ $(sql "SELECT count(*) FROM flyway_schema_history WHERE version='60' AND success;") == 1 ]]
[[ $(sql "SELECT count(*) FROM drive_workspace_root_requests;") == 2 ]]
flyway validate target
echo 'PREVIOUS MIGRATION SET COMPATIBILITY (Flyway defaults only) PASS'
echo 'POSTGRESQL V60 VERIFICATION PASS (NO DEPLOY)'
