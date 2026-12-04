#!/usr/bin/env bash
set -euo pipefail
[[ ${GITHUB_ACTIONS:-} == true && ${RUNNER_ENVIRONMENT:-} == github-hosted ]]
[[ ${PG_FIXTURE_ID:-} =~ ^[a-f0-9]{12,64}$ ]]
[[ $(docker inspect -f '{{.Config.Image}}' "$PG_FIXTURE_ID") == postgres:16.16 ]]
ROOT=$(cd "$(dirname "$0")" && pwd)
JAR=$(realpath target/socialhub-backend-1.0.0.jar)
TMP=$(mktemp -d); trap 'rm -rf "$TMP"' EXIT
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
   if name!='V62__drive_persistent_media_mapping.sql': (p/'baseline'/name).write_bytes(data)
 assert (p/'baseline'/'V61__drive_workspace_oauth.sql').is_file()
 assert (p/'target'/'V62__drive_persistent_media_mapping.sql').is_file()
 for src in (p/'target').glob('*.sql'): shutil.copyfile(src,p/'failure'/src.name)
 with (p/'failure'/'V62__drive_persistent_media_mapping.sql').open('ab') as f:f.write(b'\nSELECT 1/0;\n')
PY
javac -proc:none -cp "$TMP/classes:$TMP/lib/*" -d "$TMP/test" "$ROOT/"*.java "$ROOT/../migration-v61/FlywayV61Check.java"
flyway(){ java -cp "$TMP/test:$TMP/classes:$TMP/lib/*" FlywayV61Check "$1" "$TMP/$2"; }
sql(){ docker exec "$PG_FIXTURE_ID" psql -X -v ON_ERROR_STOP=1 -U fixture -d socialhub_oauth_test -Atc "$1"; }
[[ $(sql "SELECT count(*) FROM information_schema.tables WHERE table_schema='public';") == 0 ]]
flyway migrate baseline; flyway validate baseline
docker exec -i "$PG_FIXTURE_ID" psql -X -v ON_ERROR_STOP=1 -U fixture -d socialhub_oauth_test < "$ROOT/fixture-before.sql"
history(){ sql "SELECT version,script,checksum,success FROM flyway_schema_history WHERE version<>'62' ORDER BY installed_rank;"; }
snapshot(){ sql "SELECT md5(coalesce(string_agg(to_jsonb(t)::text,'' ORDER BY id),'')) FROM publishing_jobs t; SELECT md5(coalesce(string_agg(to_jsonb(t)::text,'' ORDER BY id),'')) FROM publishing_attempts t; SELECT md5(coalesce(string_agg(to_jsonb(t)::text,'' ORDER BY workspace_id),'')) FROM drive_workspace_oauth t; SELECT md5(coalesce(string_agg(to_jsonb(t)::text,'' ORDER BY id),'')) FROM post_media t; SELECT md5(coalesce(string_agg(to_jsonb(t)::text,'' ORDER BY id),'')) FROM posts t; SELECT md5(coalesce(string_agg(to_jsonb(t)::text,'' ORDER BY workspace_id,root_id),'')) FROM drive_workspace_root_requests t;"; }
history > "$TMP/history.before"; snapshot > "$TMP/data.before"
if flyway migrate failure > "$TMP/failure.log" 2>&1; then echo 'Invalid V62 succeeded'; exit 1; fi
grep -Ei 'division by zero|22012' "$TMP/failure.log"
[[ $(sql "SELECT to_regclass('public.drive_persistent_media_mapping') IS NULL AND to_regclass('public.drive_import_media_bindings') IS NULL AND to_regprocedure('public.drive_media_sheet_matches(uuid,text[])') IS NULL;") == t ]]
[[ $(sql "SELECT count(*) FROM flyway_schema_history WHERE version='62' OR NOT success;") == 0 ]]
history > "$TMP/history.failed"; cmp "$TMP/history.before" "$TMP/history.failed"
snapshot > "$TMP/data.failed"; cmp "$TMP/data.before" "$TMP/data.failed"
flyway migrate target; flyway validate target
[[ $(sql "SELECT count(*) FROM flyway_schema_history WHERE version='62' AND script='V62__drive_persistent_media_mapping.sql' AND checksum=280688523 AND success;") == 1 ]]
[[ $(sql "SELECT count(*) FROM drive_persistent_media_mapping;") == 0 ]]
[[ $(sql "SELECT count(*) FROM drive_import_media_bindings;") == 0 ]]
history > "$TMP/history.after"; cmp "$TMP/history.before" "$TMP/history.after"
snapshot > "$TMP/data.after"; cmp "$TMP/data.before" "$TMP/data.after"
# Run production schema guards against disposable PostgreSQL, not the deployer main routine.
PG_FIXTURE_ID="$PG_FIXTURE_ID" python3 "$ROOT/check_postgres.py"
docker exec -i "$PG_FIXTURE_ID" psql -X -v ON_ERROR_STOP=1 -U fixture -d socialhub_oauth_test < "$ROOT/fixture-bindings.sql"
snapshot > "$TMP/data.final"; cmp "$TMP/data.before" "$TMP/data.final"
java -cp "$TMP/test:$TMP/classes:$TMP/lib/*" com.socialhub.media.drive.DrivePersistentMappingCheck
java -cp "$TMP/test:$TMP/classes:$TMP/lib/*" com.socialhub.media.drive.DriveThreadsImportRulesCheck
echo 'V62 FLYWAY, DATA PRESERVATION AND MAPPED SOURCE MATCH VERIFICATION PASS (NO DEPLOY)'
