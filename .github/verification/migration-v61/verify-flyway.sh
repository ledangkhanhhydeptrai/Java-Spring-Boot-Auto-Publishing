#!/usr/bin/env bash
set -euo pipefail
[[ ${GITHUB_ACTIONS:-} == true && ${RUNNER_ENVIRONMENT:-} == github-hosted ]]
[[ ${PG_FIXTURE_ID:-} =~ ^[a-f0-9]{12,64}$ ]]
[[ $(docker inspect -f '{{.Config.Image}}' "$PG_FIXTURE_ID") == postgres:16.16 ]]
ROOT=$(cd "$(dirname "$0")" && pwd)
JAR=$(realpath target/socialhub-backend-1.0.0.jar)
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
export TMP JAR
python3 - <<'PY'
import zipfile, os, pathlib, shutil
p=pathlib.Path(os.environ['TMP'])
for d in ['lib','classes','baseline','target','failure','test']: (p/d).mkdir()
with zipfile.ZipFile(os.environ['JAR']) as z:
 for n in z.namelist():
  if n.startswith('BOOT-INF/lib/') and n.endswith('.jar'): (p/'lib'/pathlib.Path(n).name).write_bytes(z.read(n))
  elif n.startswith('BOOT-INF/classes/') and n.endswith('.class'):
   target=p/'classes'/n.removeprefix('BOOT-INF/classes/'); target.parent.mkdir(parents=True,exist_ok=True); target.write_bytes(z.read(n))
  elif n.startswith('BOOT-INF/classes/db/migration/') and n.endswith('.sql'):
   name=pathlib.Path(n).name; data=z.read(n); (p/'target'/name).write_bytes(data)
   if name!='V61__drive_workspace_oauth.sql': (p/'baseline'/name).write_bytes(data)
 assert (p/'baseline'/'V60__drive_workspace_root_requests.sql').is_file()
 assert (p/'target'/'V61__drive_workspace_oauth.sql').is_file()
 for src in (p/'target').glob('*.sql'): shutil.copyfile(src,p/'failure'/src.name)
 with (p/'failure'/'V61__drive_workspace_oauth.sql').open('ab') as f:f.write(b'\nSELECT 1/0;\n')
PY
javac -proc:none -cp "$TMP/classes:$TMP/lib/*" -d "$TMP/test" "$ROOT/"*.java
flyway(){ java -cp "$TMP/test:$TMP/classes:$TMP/lib/*" FlywayV61Check "$1" "$TMP/$2"; }
sql(){ docker exec "$PG_FIXTURE_ID" psql -X -v ON_ERROR_STOP=1 -U fixture -d socialhub_oauth_test -Atc "$1"; }
[[ $(sql "SELECT count(*) FROM information_schema.tables WHERE table_schema='public';") == 0 ]]
flyway migrate baseline
flyway validate baseline
sql "INSERT INTO workspaces(id,name) VALUES ('00000000-0000-0000-0000-000000000001','Fixture A'),('00000000-0000-0000-0000-000000000002','Fixture B'),('00000000-0000-0000-0000-000000000009','Fixture C');
INSERT INTO users(id,email,password_hash,display_name) VALUES ('00000000-0000-0000-0000-000000000003','fixture-a@example.invalid','not-a-real-hash','Fixture A'),('00000000-0000-0000-0000-000000000010','fixture-b@example.invalid','not-a-real-hash','Fixture B');
INSERT INTO social_accounts(id,workspace_id,platform,external_account_id,display_name) VALUES ('00000000-0000-0000-0000-000000000004','00000000-0000-0000-0000-000000000001','THREADS','fixture','Fixture');
INSERT INTO posts(id,workspace_id,content) VALUES ('00000000-0000-0000-0000-000000000005','00000000-0000-0000-0000-000000000001','pending fixture'),('00000000-0000-0000-0000-000000000006','00000000-0000-0000-0000-000000000001','published fixture');
INSERT INTO publishing_jobs(id,post_id,social_account_id,status,scheduled_at,published_at,published_url,external_post_id) VALUES ('00000000-0000-0000-0000-000000000007','00000000-0000-0000-0000-000000000005','00000000-0000-0000-0000-000000000004','PENDING','2099-01-01',NULL,NULL,NULL),('00000000-0000-0000-0000-000000000008','00000000-0000-0000-0000-000000000006','00000000-0000-0000-0000-000000000004','PUBLISHED','2026-01-01','2026-01-01','https://example.invalid/published','fixture-post');
INSERT INTO publishing_attempts(publishing_job_id,attempt_number,status) VALUES ('00000000-0000-0000-0000-000000000008',1,'SUCCESS');
INSERT INTO drive_workspace_root_requests(workspace_id,root_id,requested_by,status,reviewed_at) VALUES ('00000000-0000-0000-0000-000000000001','fixture_legacy_root','00000000-0000-0000-0000-000000000003','APPROVED',now());"
history(){ sql "SELECT version,script,checksum,success FROM flyway_schema_history WHERE version<>'61' ORDER BY installed_rank;"; }
dump_data(){ docker exec "$PG_FIXTURE_ID" pg_dump -U fixture -d socialhub_oauth_test --data-only --no-owner --no-privileges --exclude-table=public.flyway_schema_history --exclude-table=public.drive_workspace_oauth | sed -E '/^\\(un)?restrict /d'; }
history > "$TMP/history.before"; dump_data > "$TMP/data.before"
if flyway migrate failure > "$TMP/failure.log" 2>&1; then echo 'Invalid V61 succeeded'; exit 1; fi
grep -Ei 'division by zero|22012' "$TMP/failure.log"
[[ $(sql "SELECT to_regclass('public.drive_workspace_oauth') IS NULL;") == t ]]
[[ $(sql "SELECT count(*) FROM flyway_schema_history WHERE version='61' OR NOT success;") == 0 ]]
history > "$TMP/history.failed"; cmp "$TMP/history.before" "$TMP/history.failed"
dump_data > "$TMP/data.failed"; cmp "$TMP/data.before" "$TMP/data.failed"
flyway migrate target; flyway validate target
[[ $(sql "SELECT count(*) FROM flyway_schema_history WHERE version='61' AND script='V61__drive_workspace_oauth.sql' AND success;") == 1 ]]
[[ $(sql "SELECT count(*) FROM drive_workspace_oauth;") == 0 ]]
history > "$TMP/history.after"; cmp "$TMP/history.before" "$TMP/history.after"
dump_data > "$TMP/data.after"; cmp "$TMP/data.before" "$TMP/data.after"
echo 'V61 MIGRATION, TRANSACTION ROLLBACK AND EXISTING DATA PASS'
java -cp "$TMP/test:$TMP/classes:$TMP/lib/*" com.socialhub.media.drive.DriveTokenCipherCheck
java -cp "$TMP/test:$TMP/classes:$TMP/lib/*" com.socialhub.media.drive.DriveOAuthCheck
# Existing data must also remain unchanged by connection and simulated conversion tests.
dump_data > "$TMP/data.final"; cmp "$TMP/data.before" "$TMP/data.final"
echo 'V61 OAUTH VERIFICATION PASS (NO DEPLOY)'
