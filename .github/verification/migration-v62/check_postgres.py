import importlib.util, os, pathlib, re, subprocess
pg=os.environ['PG_FIXTURE_ID']
assert os.environ.get('GITHUB_ACTIONS')=='true' and os.environ.get('RUNNER_ENVIRONMENT')=='github-hosted'
assert re.fullmatch('[a-f0-9]{12,64}',pg)
p=pathlib.Path(__file__).resolve().parent.parent/'rollback/deployer.py'
spec=importlib.util.spec_from_file_location('deployer',p); d=importlib.util.module_from_spec(spec); spec.loader.exec_module(d)
def sql(q):
    return subprocess.check_output(['docker','exec',pg,'psql','-X','-v','ON_ERROR_STOP=1','-U','fixture','-d','socialhub_oauth_test','-Atc',q],text=True).strip()
d.sql=sql
d.v62_applied()
try: d.v62_absent()
except RuntimeError: pass
else: raise AssertionError('existing V62 schema was not blocked')
assert d.legacy_roots_snapshot() and d.oauth_snapshot()
print('Production V62 schema guard PASS')
