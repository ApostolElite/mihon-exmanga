import os, tempfile, unittest
from unittest.mock import patch
from kuchie import queue_runner as q

class Queue(unittest.TestCase):
    def setUp(self):
        tmp=tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.addCleanup(os.chdir,os.getcwd())
        os.chdir(tmp.name)
        self.now=0
        self.runs=[]
        self.cancel=[]
        self.ready={1:5}
        self.valid=True
        self.tests='success'
        self.done=False
        for p in (patch.object(q,'env',dict(HOST='auto',GITHUB_RUN_ID='99',GITHUB_SHA='abc',UPSTREAM='sha',SDK='sdk',VERSION='1',NUMBER='3',GITHUB_OUTPUT='out',WINNER='1')),patch.object(q,'api',self.api),patch.object(q.time,'monotonic',lambda:self.now),patch.object(q.time,'sleep',self.sleep)):
            p.start()
            self.addCleanup(p.stop)
    def sleep(self,n): self.now+=n
    def api(self,path,body=None):
        if path.startswith('workflows'):
            if body:
                self.runs.append((self.now,body['inputs']['host']))
                return dict(workflow_run_id=len(self.runs))
            return dict(workflow_runs=[dict(display_title='xcode-27 / sha / sdk / 99')] if self.valid else [])
        i=int(path.split('/')[1])
        if path.endswith('/cancel'):
            self.cancel.append(i)
            return {}
        if i==99:return dict(jobs=[dict(name='test',conclusion=self.tests)])
        if not path.endswith('/jobs'):return dict(status='completed' if self.done else 'in_progress',conclusion='success')
        t=self.ready.get(i,5000)
        return dict(jobs=[dict(status='in_progress' if self.now>=t else 'queued',started_at=str(t),runner_id=i)])
    def test_fast(self):
        q.select()
        self.assertEqual(self.runs,[(0,'macos-26')])
    def test_race(self):
        self.ready={1:40,2:39}
        q.select()
        self.assertEqual(self.cancel,[1])
        self.assertEqual(q.Path('winner.txt').read_text(),'2')
    def test_all(self):
        self.ready={4:100}
        q.select()
        self.assertEqual(self.runs,[(0,'macos-26'),(30,'macos-15'),(60,'xcode-27'),(90,'macos-15-intel')])
        self.assertEqual(self.cancel,[1,2,3])
    def test_skip(self):
        self.valid=False
        self.ready={3:100}
        q.select()
        self.assertEqual(self.runs,[(0,'macos-26'),(30,'macos-15'),(90,'macos-15-intel')])
    def test_manual(self):
        q.env['HOST']='macos-26-intel'
        q.select()
        self.assertEqual(self.runs,[(0,'macos-26-intel')])
    def test_fail(self):
        q.select()
        self.tests='failure'
        with self.assertRaises(RuntimeError):q.monitor()
        q.cleanup()
        self.assertEqual(self.cancel,[1])
    def test_timeout(self):
        self.ready={}
        with self.assertRaises(TimeoutError):q.select()
        q.cleanup()
        self.assertEqual(self.cancel,[1,2,3,4])
    def test_ok(self):
        self.done=True
        q.monitor()
