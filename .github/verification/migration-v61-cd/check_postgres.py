"""Exercise the production V61 schema guards on an empty disposable CI PostgreSQL.
Never points at staging; only accepts the GitHub service container ID.
"""
import os
from pathlib import Path
import re
import subprocess
from unittest.mock import patch
from test_policy import d, SQL

assert os.environ.get('GITHUB_ACTIONS') == 'true'
assert os.environ.get('RUNNER_ENVIRONMENT') == 'github-hosted'
container = os.environ['PG_FIXTURE_ID']
assert re.fullmatch(r'[a-f0-9]{12,64}', container)
assert subprocess.check_output(['docker','inspect','-f','{{.Config.Image}}',container],text=True).strip() == 'postgres:16.16'
base = ['docker','exec','-i',container,'psql','-X','-v','ON_ERROR_STOP=1','-U','fixture','-d','socialhub_cd_guard_test','-At']
def sql(query):
    return subprocess.check_output(base+['-c',query],text=True).strip()
def rejected(fn):
    try: fn()
    except RuntimeError: return
    raise AssertionError('Expected guard rejection')
assert sql("SELECT count(*) FROM information_schema.tables WHERE table_schema='public'") == '0'
sql("CREATE TABLE workspaces(id uuid PRIMARY KEY); CREATE TABLE drive_workspace_root_requests(workspace_id uuid, root_id text); INSERT INTO workspaces VALUES ('00000000-0000-0000-0000-000000000001'); INSERT INTO drive_workspace_root_requests VALUES ('00000000-0000-0000-0000-000000000001','fixture_root');")
with patch.object(d,'sql',side_effect=sql):
    d.v61_absent()
    rejected(d.v61_applied)
    legacy = d.legacy_roots_snapshot()
    # V61's SET LOCAL must execute in the same transaction as its DDL, as in Flyway.
    subprocess.run(base,input='BEGIN;\n'+SQL.decode('utf-8')+'\nCOMMIT;\n',text=True,check=True)
    d.v61_applied()
    rejected(d.v61_absent)
    d.verify_legacy_roots(legacy)
    sql("INSERT INTO drive_workspace_oauth(workspace_id,generation,connected_by,status) VALUES ('00000000-0000-0000-0000-000000000001','00000000-0000-0000-0000-000000000002','00000000-0000-0000-0000-000000000003','DISCONNECTED')")
    rejected(d.v61_applied)
    sql('DELETE FROM drive_workspace_oauth')
    d.v61_applied()
    sql("UPDATE drive_workspace_root_requests SET root_id='changed'")
    rejected(lambda: d.verify_legacy_roots(legacy))
    sql('ALTER TABLE drive_workspace_oauth DROP COLUMN updated_at')
    rejected(d.v61_applied)
print('V61 REAL POSTGRES SCHEMA AND LEGACY ROOT GUARDS PASS (NO DEPLOY)')
