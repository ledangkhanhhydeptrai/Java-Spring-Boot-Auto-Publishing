import importlib.util
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import zipfile

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location('deployer', HERE.parent/'rollback/deployer.py')
d = importlib.util.module_from_spec(spec)
spec.loader.exec_module(d)
SQL = (HERE.parents[2]/'src/main/resources/db/migration'/d.V62).read_bytes().replace(b'\r\n',b'\n')

class Policy(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.old = {'V1__fixture.sql': b'SELECT 1;\n', d.V61: b'SELECT 60;\n'}
        self.live = self.jar('old', self.old)
        self.expected = d.migrations(self.live)
        self.new = dict(self.old, **{d.V62: SQL})

    def jar(self, name, files):
        p = self.root/(name+'.jar')
        with zipfile.ZipFile(p, 'w') as z:
            for k,v in files.items(): z.writestr('BOOT-INF/classes/db/migration/'+k,v)
        return p

    def plan(self, files, allow=True):
        return d.candidate_history(self.live,self.jar('new',files),self.expected,allow_v62=allow)

    def test_both_flags_rejected(self):
        with self.assertRaises(ValueError): d.candidate_history(self.live,self.jar('new',self.new),self.expected,allow_v61=True,allow_v62=True)
    def test_v61_flag_cannot_approve_v62(self):
        with self.assertRaises(ValueError): d.candidate_history(self.live,self.jar('new',self.new),self.expected,allow_v61=True)
    def test_legacy_root_drift(self):
        with patch.object(d,'legacy_roots_snapshot',return_value='changed'),self.assertRaises(RuntimeError): d.verify_legacy_roots('old')
    def test_default_exact(self): self.assertEqual(self.plan(self.old,False),self.expected)
    def test_default_rejects_v62(self):
        with self.assertRaises(ValueError): self.plan(self.new,False)
    def test_exact_v62(self): self.assertEqual(self.plan(self.new)[d.V62],d.V62_CRC)
    def test_crlf(self): self.assertEqual(self.plan(dict(self.new,**{d.V62:SQL.replace(b'\n',b'\r\n')}))[d.V62],d.V62_CRC)
    def test_modified_v62(self):
        with self.assertRaises(ValueError): self.plan(dict(self.new,**{d.V62: SQL+b'-- edit\n'}))
    def test_crc_equal_different_bytes(self):
        # Flyway CRC omits line terminators; strong byte comparison must also hold.
        self.assertEqual(d.crc(b'SELECT 60;\n'),d.crc(b'SELECT\n 60;\n'))
        with self.assertRaises(ValueError): self.plan(dict(self.new,**{d.V61:b'SELECT\n 60;\n'}))
    def test_old_missing(self):
        with self.assertRaises(ValueError): self.plan({d.V62:SQL,d.V61:self.old[d.V61]})
    def test_extra_migration(self):
        with self.assertRaises(ValueError): self.plan(dict(self.new,**{'V63__unexpected.sql':b'SELECT 62;'}))
    def test_no_v61(self):
        live=self.jar('early',{'V1__fixture.sql':self.old['V1__fixture.sql']})
        with self.assertRaises(ValueError): d.candidate_history(live,self.jar('new',self.new),d.migrations(live),allow_v62=True)
    def test_v62_already_applied(self):
        live=self.jar('applied',self.new)
        with self.assertRaises(ValueError): d.candidate_history(live,live,d.migrations(live),allow_v62=True)
    def test_normal_release_after_v62(self):
        live=self.jar('applied',self.new)
        self.assertEqual(d.candidate_history(live,live,d.migrations(live)),d.migrations(live))
    def test_object_absent(self):
        with patch.object(d,'sql',return_value='true'): d.v62_absent()
    def test_preexisting_object_block(self):
        with patch.object(d,'sql',return_value='false'),self.assertRaises(RuntimeError): d.v62_absent()
    def test_schema_check(self):
        with patch.object(d,'sql',side_effect=['true','0']): d.v62_applied()
    def test_schema_check_invalid(self):
        with patch.object(d,'sql',return_value='false'),self.assertRaises(RuntimeError): d.v62_applied()
    def test_schema_check_unexpected_data(self):
        with patch.object(d,'sql',side_effect=['true','1']),self.assertRaises(RuntimeError): d.v62_applied()
    def test_oauth_change_block(self):
        with patch.object(d,'oauth_snapshot',return_value='changed'),self.assertRaises(RuntimeError): d.verify_oauth_snapshot('old')
    def test_job_change_block(self):
        with patch.object(d,'all_jobs_snapshot',return_value=[1,'changed',0,'empty']),self.assertRaises(RuntimeError): d.verify_all_jobs([1,'old',0,'empty'])
    def test_broker_empty_and_busy(self):
        from types import SimpleNamespace
        for output in ['q\t0\t0\t0\n','name\tmessages_ready\tmessages_unacknowledged\tconsumers\nq\t0\t0\t0\n']:
            with patch.object(d,'cmd',return_value=SimpleNamespace(stdout=output)): d.broker_idle()
        for output in ['', 'q\t1\t0\t0\n','q\t0\t1\t0\n','q\t0\t0\t1\n','invalid']:
            with patch.object(d,'cmd',return_value=SimpleNamespace(stdout=output)),self.assertRaises(RuntimeError): d.broker_idle()

if __name__=='__main__': unittest.main(verbosity=2)
