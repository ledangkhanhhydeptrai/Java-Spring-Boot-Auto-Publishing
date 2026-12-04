"""Exercise actual main control flow with temp JARs, mocked Docker/DB boundaries. No live I/O."""
from contextlib import ExitStack
from pathlib import Path
import shutil
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch
import zipfile
from test_policy import d, SQL

class Flow(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.base = Path(self.tmp.name)
        for sub in ['deploy','backend','backups']: (self.base/sub).mkdir(mode=0o700)
        self.live = self.base/'backend/live.jar'
        self.candidate = self.base/'candidate.jar'
        for path, new in [(self.live,False),(self.candidate,True)]:
            with zipfile.ZipFile(path,'w') as z:
                z.writestr('BOOT-INF/classes/db/migration/'+d.V61,'SELECT 60;\n')
                if new: z.writestr('BOOT-INF/classes/db/migration/'+d.V62,SQL)
                for cls in ['MaintenanceGate','MaintenanceStatus','MaintenanceHttpFilter','MaintenanceRabbitGuard']:
                    z.writestr('BOOT-INF/classes/com/socialhub/maintenance/'+cls+'.class','test-only')
        self.old_hash=d.sha(self.live); self.new_hash=d.sha(self.candidate)
        self.old_history=d.migrations(self.live); self.new_history=d.migrations(self.candidate)
        self.state=dict(history=self.old_history.copy(), marker=None, running=True, objects=False, roots='legacy', oauth='unchanged', jobs=[2,'jobs',1,'attempts'])
        self.behavior='success'
        self.stops=0; self.starts=0; self.backups=0
        stack=ExitStack(); self.addCleanup(stack.close)
        # Root checks are exercised on the actual temporary files; run on root in isolated CI.
        stack.enter_context(patch.multiple(d,BASE=self.base,LIVE=self.live,CANDIDATE=self.candidate,BACKUPS=self.base/'backups',LOCK=self.base/'deploy/deploy.lock'))
        stack.enter_context(patch.object(d,'cmd',side_effect=self.command))
        stack.enter_context(patch.object(d,'inside',side_effect=self.inside))
        for name,fn in dict(verify_mount=lambda:None, history=lambda:self.state['history'].copy(), healthy=lambda _:True,
                            idle=lambda:(1,'snapshot'), verify_preserved=lambda _:None,
                            create_marker=self.create_marker, check_closed=self.check_closed, marker_matches=self.marker_matches,
                            release_marker=self.release_marker, backup=self.backup, start=self.start, stop=self.stop,
                            inspect=lambda:{'State':{'Running':self.state['running']}}, all_jobs_snapshot=lambda:self.state['jobs'].copy(),
                            v62_absent=self.absent, v62_applied=self.applied, legacy_roots_snapshot=lambda:self.state['roots'], oauth_snapshot=lambda:self.state['oauth']).items():
            stack.enter_context(patch.object(d,name,side_effect=fn))
        stack.enter_context(patch.object(d.shutil,'disk_usage',return_value=SimpleNamespace(free=2**32)))
        # Restore process umask after each test.
        import os
        old_umask=os.umask(0o077); self.addCleanup(os.umask,old_umask)

    def command(self,*args,**kwargs):
        if args[0]=='/usr/sbin/runuser':
            kwargs['stdout'].write(self.candidate.read_bytes()); return SimpleNamespace()
        if 'rabbitmqctl' in args:
            return SimpleNamespace(stdout='fixture\t0\t0\t0\n' if self.behavior!='busy' else 'fixture\t1\t0\t0\n')
        raise AssertionError(args)
    def inside(self,*args):
        if args[:1]==('sh',):
            if self.state['marker'] is not None: raise RuntimeError('existing marker')
            return ''
        if args==('sha256sum','/app/app.jar'): return d.sha(self.live)+'  /app/app.jar'
        raise AssertionError(args)
    def create_marker(self,token): self.state['marker']=token
    def marker_matches(self,token): assert self.state['marker']==token
    def check_closed(self,token,_): self.marker_matches(token)
    def release_marker(self,token): self.marker_matches(token); self.state['marker']=None
    def backup(self,history):
        self.backups+=1; path=self.base/'backups/saved'; path.mkdir(); shutil.copy2(self.live,path/'socialhub-backend.jar'); return path
    def stop(self): self.stops+=1; self.state['running']=False
    def start(self):
        self.starts+=1; self.state['running']=True
        if d.sha(self.live)==self.old_hash: return
        if self.behavior=='before_commit': raise RuntimeError('startup before migration failed')
        if self.behavior=='orphan': self.state['objects']=True; raise RuntimeError('untracked schema change')
        self.state['history']=self.new_history.copy(); self.state['objects']=True
        if self.behavior=='after_commit': raise RuntimeError('startup after migration failed')
        if self.behavior=='root_drift': self.state['roots']='changed'
        if self.behavior=='job_drift': self.state['jobs'][1]='changed'
        if self.behavior=='oauth_drift': self.state['oauth']='changed'
    def absent(self):
        if self.state['objects']: raise RuntimeError('unexpected schema object')
    def applied(self):
        if not self.state['objects']: raise RuntimeError('missing schema object')
    def run_deploy(self,allow=True,deploy=True,digest=None):
        args=['deployer.py','--expected-sha256',digest or self.new_hash]
        if allow: args.append('--allow-v62')
        if deploy: args.append('--deploy')
        with patch.object(sys,'argv',args): d.main()
    def test_preflight_no_side_effect(self):
        self.run_deploy(deploy=False)
        self.assertEqual((self.stops,self.starts,self.backups),(0,0,0)); self.assertIsNone(self.state['marker']); self.assertEqual(d.sha(self.live),self.old_hash)
    def test_no_root_opt_in(self):
        with self.assertRaises(ValueError): self.run_deploy(allow=False)
        self.assertEqual(self.backups,0); self.assertEqual(d.sha(self.live),self.old_hash)
    def test_wrong_digest(self):
        with self.assertRaises(ValueError): self.run_deploy(digest='a'*64)
        self.assertEqual(self.backups,0); self.assertEqual(d.sha(self.live),self.old_hash)
    def test_busy_broker(self):
        self.behavior='busy'
        with self.assertRaises(RuntimeError): self.run_deploy()
        self.assertEqual(self.backups,0); self.assertIsNone(self.state['marker'])
    def test_success(self):
        self.run_deploy(); self.assertEqual(d.sha(self.live),self.new_hash); self.assertEqual(self.state['history'],self.new_history); self.assertIsNone(self.state['marker']); self.assertEqual((self.starts,self.stops,self.backups),(1,1,1))
    def test_failure_before_commit_rolls_back(self):
        self.behavior='before_commit'
        with self.assertRaisesRegex(RuntimeError,'startup before migration failed'): self.run_deploy()
        self.assertEqual(d.sha(self.live),self.old_hash); self.assertEqual(self.state['history'],self.old_history); self.assertIsNotNone(self.state['marker']); self.assertEqual(self.starts,2)
    def test_failure_after_commit_no_rollback(self):
        self.behavior='after_commit'
        with self.assertRaisesRegex(RuntimeError,'Rollback blocked'): self.run_deploy()
        self.assertEqual(d.sha(self.live),self.new_hash); self.assertEqual(self.state['history'],self.new_history); self.assertIsNotNone(self.state['marker']); self.assertEqual(self.starts,1)
    def test_untracked_schema_change_no_rollback(self):
        self.behavior='orphan'
        with self.assertRaisesRegex(RuntimeError,'unexpected schema object'): self.run_deploy()
        self.assertEqual(d.sha(self.live),self.new_hash); self.assertEqual(self.state['history'],self.old_history); self.assertIsNotNone(self.state['marker']); self.assertEqual(self.starts,1)
    def test_root_drift_maintenance_retained(self):
        self.behavior='root_drift'
        with self.assertRaisesRegex(RuntimeError,'Rollback blocked'): self.run_deploy()
        self.assertEqual(d.sha(self.live),self.new_hash); self.assertIsNotNone(self.state['marker'])
    def test_oauth_drift_maintenance_retained(self):
        self.behavior='oauth_drift'
        with self.assertRaisesRegex(RuntimeError,'Rollback blocked'): self.run_deploy()
        self.assertEqual(d.sha(self.live),self.new_hash); self.assertIsNotNone(self.state['marker'])
    def test_job_drift_maintenance_retained(self):
        self.behavior='job_drift'
        with self.assertRaisesRegex(RuntimeError,'Rollback blocked'): self.run_deploy()
        self.assertEqual(d.sha(self.live),self.new_hash); self.assertIsNotNone(self.state['marker'])

if __name__=='__main__': unittest.main(verbosity=2)
