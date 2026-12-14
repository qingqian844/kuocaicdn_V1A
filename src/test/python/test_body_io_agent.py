"""Local tempfile + emulated /proc fixtures. No actual Linux/nginx/chrony/oracle claim."""
import importlib.util
import json
import os
from pathlib import Path
import shutil
import sqlite3
import sys
import tempfile
import time
import types
import unittest
from unittest.mock import patch
from contextlib import ExitStack
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import threading

ROOT=Path(__file__).resolve().parents[2]/'main/resources/self-hosted'
FIXTURES=Path(__file__).resolve().parents[5]/'.verification/phase4/r8-body-io/fixtures'
FIXTURES.mkdir(parents=True,exist_ok=True)
def load(name,path):
    spec=importlib.util.spec_from_file_location(name,path);module=importlib.util.module_from_spec(spec);spec.loader.exec_module(module);return module
body=load('body_io_tested',ROOT/'kuocai-body-io-agent.py')
if os.name!='posix':
    sys.modules.setdefault('pwd',types.SimpleNamespace(getpwnam=lambda value:types.SimpleNamespace(pw_uid=1000,pw_gid=1000)))
edge=load('edge_io_tested',ROOT/'kuocai-edge-agent.py')
BOOT='11111111-1111-4111-8111-111111111111'
NONCE='a'*32

def scope(assignment='assignment-one'):
    return dict(schemaVersion='1',profileId=body.PROFILE,generationId='generation-one',assignmentId=assignment,streamId='stream-one',hostEpoch='host-epoch-one',configRevision='1',nodeId='41',configDigest='d'*64)

class SpoolTest(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory(prefix='kc-body-io-fixture-',dir=FIXTURES);self.addCleanup(self.temp.cleanup);self.base=Path(self.temp.name);self.proc=self.base/'proc';self.journal=self.base/'journal';self.http=self.base/'http';self.journal.mkdir(mode=0o700);self.http.mkdir();boot=self.proc/'sys/kernel/random';boot.mkdir(parents=True);(boot/'boot_id').write_text(BOOT)
        self.clock_value=1000000;self.s=scope();self.writer=self.writer_id(20,'120');self.make_proc(10,'110',0,'master');self.make_proc(20,'120',10,'worker')
        self.spool=self.new_spool();self.spool.remember_desired(dict(domains=[dict(sourceMeasurement=self.s)],sourceRetirements=[]));self.loaded(self.s,'1');self.rows=[]
    def fixture_clock(self,writer,epoch):
        return dict(writerId=writer,observedAt=self.clock_value,utcMs=self.clock_value,monoNs='1000000000',errorBoundMs=3,clockEpoch=epoch)
    def new_spool(self):
        return body.BodyIoSpool(str(self.base/'spool.db'),str(self.journal),str(self.proc),now=lambda:self.clock_value,clock=self.fixture_clock)
    def writer_id(self,pid,ticks):return '%s:%s:%s:%s'%(BOOT,pid,ticks,NONCE)
    def name(self,pid=20,ticks='120'):return 'body-io.%s.%s.%s.jsonl'%(pid,ticks,NONCE)
    def make_proc(self,pid,ticks,parent,role):
        path=self.proc/str(pid);path.mkdir(exist_ok=True);parts=['S',str(parent)]+['0']*17+[ticks]+['0']*5;(path/'stat').write_text('%s (nginx) '%pid+' '.join(parts));(path/'comm').write_text('nginx\n');(path/'cmdline').write_bytes(('nginx: '+role+' process').encode()+b'\0');(path/'exe').write_bytes(b'actual-fixture-nginx-image')
    def loaded(self,s,version):
        (self.http/'site.conf').write_text('server {\n kc_body_io_scope '+' '.join(s[k] for k in body.SCOPE_KEYS)+';\n}\n');self.spool.active_config(version,str(self.http))
    def record(self,kind,seq,previous,s=None,pid=20,ticks='120'):
        schema=json.loads((ROOT/'body-io-probe/protocol-v1.json').read_text())['record'];row={k:v['default'] for k,v in schema['properties'].items()};row.update(schemaVersion='1',profileId=body.PROFILE,type=kind,seq=str(seq),prevHash=previous,bootId=BOOT,pid=pid,startTicks=ticks,writerId=self.writer_id(pid,ticks),producerBuildSha='a'*64,cacheClass='NOT_APPLICABLE',attemptCacheClass='NOT_APPLICABLE',cacheAttribution='main-request-class',scopeCount=1,scopeInventorySha=body.hashlib.sha256(body.canonical([{k:(s or self.s)[k] for k in body.SCOPE_KEYS}]).encode()).hexdigest(),clockEpoch=self.writer_id(pid,ticks)+':0',utcMs=self.clock_value,monoNs=str(1000+seq),flushedThroughSeq=str(seq-1),flushedThroughHash=previous)
        if s:row.update({k:s[k] for k in body.SCOPE_KEYS})
        row['utcNs']=str(self.clock_value*1000000+123);row['hash']=body.hashlib.sha256(body.canonical({k:v for k,v in row.items() if k!='hash'}).encode()).hexdigest();return row
    def write_rows(self,rows,pid=20,ticks='120',append=False):
        path=self.journal/self.name(pid,ticks)
        with path.open('ab' if append else 'wb') as stream:
            for row in rows:stream.write((body.canonical(row)+'\n').encode())
        path.chmod(0o600);return path
    def genesis(self,s=None,pid=20,ticks='120'):
        source=s or self.s;a=self.record('worker-start',1,'0'*64,source,pid,ticks);a.update({k:'' for k in body.SCOPE_KEYS});a['hash']=body.hashlib.sha256(body.canonical({k:v for k,v in a.items() if k!='hash'}).encode()).hexdigest();b=self.record('scope-open',2,a['hash'],source,pid,ticks);c=self.record('worker-ready',3,b['hash'],None,pid,ticks);c['scopeInventorySha']=b['scopeInventorySha'];c['hash']=body.hashlib.sha256(body.canonical({k:v for k,v in c.items() if k!='hash'}).encode()).hexdigest();self.write_rows([a,b,c],pid,ticks);return [a,b,c]
    def ack(self,packet):
        heads={}
        for row in packet['records']:heads[row['writerId']]={'writerId':row['writerId'],'seq':row['seq'],'hash':row['hash']}
        self.spool.acknowledge(dict(batchId=packet['batchId'],stored=True,writers=list(heads.values())))
    def test_actual_protocol_has_56_closed_fields_and_real_hash_chain(self):
        self.assertEqual(56,len(body.RECORD_KEYS));rows=self.genesis();self.assertEqual(rows[0],body.parse_record((body.canonical(rows[0])+'\n').encode()));self.assertIn('\\n',body.canonical('\n'));self.assertNotIn('\\u000a',body.canonical('\n'))
    def test_closed_shape_types_duplicate_and_hash_rejected(self):
        row=self.genesis()[0]
        for change in ({'extra':'bad'},{'pid':True},{'seq':'00'},{'hash':'f'*64},{'producerBuildSha':'X'*64},{'peer':'\n'},{'reason':'x'*513}):
            bad=dict(row,**change)
            with self.assertRaises(ValueError):body.parse_record((body.canonical(bad)+'\n').encode())
        with self.assertRaises(ValueError):body.parse_record(b'{"schemaVersion":"1","schemaVersion":"1"}\n')
    def test_nanoseconds_are_producer_values_and_terminal_tuple_is_not_synthesized(self):
        row=self.genesis()[0]
        for change in ({'utcNs':str(self.clock_value*1000000-1)},{'terminalObservedUtcNs':'1000001'},{'originalLogUtcMs':1}):
            bad=dict(row,**change);bad['hash']=body.hashlib.sha256(body.canonical({k:v for k,v in bad.items() if k!='hash'}).encode()).hexdigest()
            with self.assertRaises(ValueError):body.parse_record((body.canonical(bad)+'\n').encode())
    def test_pending_packet_survives_restart_and_wrong_ack_never_moves_cursor(self):
        self.genesis();packet=self.spool.prepare();self.assertEqual(packet,self.new_spool().prepare());wrong=dict(batchId=packet['batchId'],stored=False,writers=[])
        with self.assertRaises(ValueError):self.spool.acknowledge(wrong)
        with self.spool.connect() as db:self.assertEqual(0,db.execute('SELECT COUNT(*) FROM source_file').fetchone()[0])
        self.ack(packet)
        with self.spool.connect() as db:self.assertEqual(3,db.execute('SELECT seq FROM source_file').fetchone()[0])
    def test_exact_heads_required_and_no_implicit_duplicate_false_ack(self):
        self.genesis();packet=self.spool.prepare()
        for heads in ([],[dict(writerId=self.writer,seq='3',hash='f'*64)],[dict(writerId=self.writer,seq=3,hash=packet['records'][-1]['hash'])]):
            with self.assertRaises(ValueError):self.spool.acknowledge(dict(batchId=packet['batchId'],stored=True,writers=heads))
        self.assertEqual(packet,self.spool.prepare())
    def test_partial_append_is_unacknowledged_then_read_once_complete(self):
        rows=self.genesis();path=self.journal/self.name();extra=self.record('checkpoint',4,rows[-1]['hash']);wire=(body.canonical(extra)+'\n').encode();path.write_bytes(path.read_bytes()+wire[:-1]);packet=self.spool.prepare();self.assertEqual(3,len(packet['records']));self.ack(packet)
        with path.open('ab') as stream:stream.write(b'\n')
        packet=self.spool.prepare();self.assertEqual(['4'],[r['seq'] for r in packet['records']]);self.ack(packet)
    def test_truncation_or_chain_gap_retains_acknowledged_head(self):
        rows=self.genesis();self.ack(self.spool.prepare());path=self.journal/self.name();path.write_bytes(b'')
        with self.assertRaises(ValueError):self.spool.prepare()
        with self.spool.connect() as db:self.assertEqual(3,db.execute('SELECT seq FROM source_file').fetchone()[0])
        self.write_rows(rows);gap=self.record('checkpoint',5,rows[-1]['hash']);self.write_rows([gap],append=True)
        with self.assertRaises(ValueError):self.spool.prepare()
    def test_real_process_fixture_pid_reuse_marks_old_gone_without_new_alive_identity(self):
        rows=self.genesis();self.ack(self.spool.prepare());self.make_proc(20,'121',10,'worker');self.clock_value+=1;packet=self.spool.prepare();old=[o for o in packet['writerObservations'] if o['writerId']==self.writer][0];self.assertEqual(self.clock_value,old['observedGoneAt']);self.assertEqual('120',old['startTicks'])
    def test_executable_change_with_same_pid_ticks_is_not_silently_accepted(self):
        self.genesis();self.ack(self.spool.prepare());(self.proc/'20/exe').write_bytes(b'different-executable')
        with self.assertRaises(ValueError):self.spool.prepare()
    def test_dead_before_first_observation_never_invents_seen_alive(self):
        self.genesis();shutil.rmtree(self.proc/'20');packet=self.spool.prepare();self.assertEqual([],packet['writerObservations']);self.assertNotIn('workerCohorts',packet)
    def test_journal_less_worker_keeps_whole_cohort_pending(self):
        self.genesis();self.make_proc(21,'121',10,'worker');packet=self.spool.prepare();self.assertNotIn('workerCohorts',packet)
        with self.spool.connect() as db:self.assertIn('unique observed journal',db.execute('SELECT reason FROM source_health').fetchone()[0])
    def test_cached_cohort_does_not_skip_new_ambiguous_journal_identity(self):
        self.genesis();self.ack(self.spool.prepare())
        with self.spool.connect() as db:
            row=json.loads(db.execute('SELECT observation_json FROM source_observation').fetchone()[0]);row['writerId']=row['writerId'][:-32]+'b'*32;db.execute('INSERT INTO source_observation VALUES(?,?)',(row['writerId'],body.canonical(row)))
            with self.assertRaisesRegex(RuntimeError,'unique observed journal'):self.spool._cohorts(db,{self.writer,row['writerId']})
    def test_real_multi_master_scan_has_one_shared_inventory_without_faked_millisecond(self):
        self.genesis();other=scope('assignment-two');self.spool.remember_desired(dict(domains=[dict(sourceMeasurement=other)]));self.make_proc(30,'130',0,'master');self.make_proc(40,'140',30,'worker');self.genesis(other,40,'140');packet=self.spool.prepare();cohorts=packet['workerCohorts'];self.assertEqual(2,len(cohorts));self.assertEqual(1,len({c['cohortSetId'] for c in cohorts}));self.assertEqual({2},{c['masterCount'] for c in cohorts});self.assertEqual({self.clock_value},{c['observedAt'] for c in cohorts});self.assertEqual(1,len({c['masterInventorySha'] for c in cohorts}))
    def test_stable_config_emits_new_real_scan_witnesses_with_distinct_sets_and_times(self):
        self.genesis();first=self.spool.prepare();self.ack(first);self.clock_value+=1000;second=self.spool.prepare();a=first['workerCohorts'][0];b=second['workerCohorts'][0];self.assertNotEqual(a['cohortSetId'],b['cohortSetId']);self.assertEqual(1000000,a['observedAt']);self.assertEqual(1001000,b['observedAt']);self.assertEqual(a['writers'],b['writers']);self.assertEqual(a['activeConfigDigest'],b['activeConfigDigest'])
    def test_pending_scan_replay_retains_original_exact_set_bytes_without_rescanning(self):
        self.genesis();packet=self.spool.prepare();wire=body.canonical(packet);self.clock_value+=1000
        with patch.object(body,'nginx_processes',side_effect=AssertionError('pending must not invent another scan')):self.assertEqual(wire,body.canonical(self.new_spool().prepare()))
        with self.spool.connect() as db:self.assertEqual(1,db.execute('SELECT COUNT(*) FROM source_cohort_history').fetchone()[0])
    def test_missing_actual_master_after_previous_complete_scan_is_pending(self):
        self.genesis();self.ack(self.spool.prepare());shutil.rmtree(self.proc/'10');self.clock_value+=1000;packet=self.spool.prepare();self.assertNotIn('workerCohorts',packet)
        with self.spool.connect() as db:self.assertIn('master/child',db.execute('SELECT reason FROM source_health').fetchone()[0])
    def test_writer_ack_reference_works_after_more_than_4097_unrelated_old_histories(self):
        with self.spool.connect() as db:db.executemany('INSERT INTO source_cohort_history VALUES(?,?)',(('unrelated-old-'+str(i),'[]') for i in range(4100)))
        self.genesis();packet=self.spool.prepare();set_id=packet['workerCohorts'][0]['cohortSetId'];self.ack(packet)
        with self.spool.connect() as db:
            ref=db.execute('SELECT set_id,set_digest FROM source_writer_cohort WHERE writer_id=?',(self.writer,)).fetchone();self.assertEqual(set_id,ref[0]);self.assertEqual(body.hashlib.sha256(db.execute('SELECT payload_json FROM source_cohort_history WHERE set_id=?',(set_id,)).fetchone()[0].encode()).hexdigest(),ref[1]);self.assertTrue(self.spool._writer_cohort_acknowledged(db,self.writer));self.assertGreater(db.execute('SELECT rowid FROM source_cohort_history WHERE set_id=?',(set_id,)).fetchone()[0],4097)
        restarted=self.new_spool()
        with restarted.connect() as db:self.assertTrue(restarted._writer_cohort_acknowledged(db,self.writer));self.assertEqual(4101,db.execute('SELECT COUNT(*) FROM source_cohort_history').fetchone()[0])
        self._assert_successful_typed_drain()
    def test_writer_reference_requires_all_master_acknowledgements_and_exact_set_digest(self):
        self.genesis();other=scope('assignment-two');self.spool.remember_desired(dict(domains=[dict(sourceMeasurement=other)]));self.make_proc(30,'130',0,'master');self.make_proc(40,'140',30,'worker');self.genesis(other,40,'140');packet=self.spool.prepare();self.ack(packet)
        with self.spool.connect() as db:
            self.assertTrue(self.spool._writer_cohort_acknowledged(db,self.writer));second=packet['workerCohorts'][1];identity=self.spool._evidence_id('workerCohorts',second);old=db.execute("SELECT digest FROM source_evidence_ack WHERE kind='workerCohorts' AND identity=?",(identity,)).fetchone()[0];db.execute("DELETE FROM source_evidence_ack WHERE kind='workerCohorts' AND identity=?",(identity,));self.assertFalse(self.spool._writer_cohort_acknowledged(db,self.writer));db.execute("INSERT INTO source_evidence_ack VALUES('workerCohorts',?,?)",(identity,'f'*64));self.assertFalse(self.spool._writer_cohort_acknowledged(db,self.writer));db.execute("UPDATE source_evidence_ack SET digest=? WHERE kind='workerCohorts' AND identity=?",(old,identity));self.assertTrue(self.spool._writer_cohort_acknowledged(db,self.writer));set_id=db.execute('SELECT set_id FROM source_writer_cohort WHERE writer_id=?',(self.writer,)).fetchone()[0];raw=db.execute('SELECT payload_json FROM source_cohort_history WHERE set_id=?',(set_id,)).fetchone()[0];db.execute('UPDATE source_cohort_history SET payload_json=? WHERE set_id=?',(raw+' ',set_id));self.assertFalse(self.spool._writer_cohort_acknowledged(db,self.writer))
    def test_cohort_link_failure_rolls_back_whole_ack_then_restart_replays_exact_pending(self):
        self.genesis();packet=self.spool.prepare();wire=body.canonical(packet);original=self.spool._persist_cohort_links
        def fail(db,payload):original(db,payload);raise RuntimeError('fixture failure after link insertion')
        with patch.object(self.spool,'_persist_cohort_links',side_effect=fail),self.assertRaisesRegex(RuntimeError,'after link'):self.ack(packet)
        with self.spool.connect() as db:
            for table in ('source_file','source_observation_ack','source_evidence_ack','source_control','source_writer_cohort'):self.assertEqual(0,db.execute('SELECT COUNT(*) FROM '+table).fetchone()[0],table)
            self.assertEqual(1,db.execute('SELECT COUNT(*) FROM source_pending').fetchone()[0])
        self.spool=self.new_spool();self.assertEqual(wire,body.canonical(self.spool.prepare()));self.ack(packet)
        with self.spool.connect() as db:self.assertTrue(self.spool._writer_cohort_acknowledged(db,self.writer));self.assertEqual(0,db.execute('SELECT COUNT(*) FROM source_pending').fetchone()[0])
    def test_missing_calibration_is_pending_not_zero_bound(self):
        self.genesis();self.spool.clock=lambda *args:(_ for _ in ()).throw(RuntimeError('no calibration'));packet=self.spool.prepare();self.assertNotIn('clockObservations',packet)
        with self.spool.connect() as db:self.assertEqual('UTC_CALIBRATION_PENDING',db.execute('SELECT reason FROM source_health').fetchone()[0])
    def test_remember_desired_never_persists_private_config_and_fallback_uses_real_old_scope(self):
        self.spool.remember_desired(dict(domains=[dict(sourceMeasurement=self.s,privateKey='DO-NOT-STORE',certificate='PEM-SECRET')]))
        with self.spool.connect() as db:self.assertNotIn('DO-NOT-STORE',''.join(r[0] for r in db.execute('SELECT scope_json FROM source_scope')))
        self.spool.begin_apply();self.loaded(self.s,'2')
        with self.spool.connect() as db:self.assertEqual([self.s['assignmentId']],json.loads(db.execute('SELECT assignment_ids_json FROM source_active').fetchone()[0]))
    def test_unknown_actual_scope_after_failed_apply_keeps_active_state_invalid(self):
        self.spool.begin_apply();(self.http/'site.conf').write_text('kc_body_io_scope unknown unknown unknown unknown 1 41;\n')
        with self.assertRaises(ValueError):self.spool.active_config('2',str(self.http))
        with self.spool.connect() as db:self.assertEqual(0,db.execute('SELECT COUNT(*) FROM source_active').fetchone()[0])
    def terminal(self,rows):
        close=self.record('scope-close',4,rows[-1]['hash'],self.s);exit=self.record('worker-exit',5,close['hash']);self.write_rows([close,exit],append=True);side=dict(writerId=self.writer,finalSeq='5',finalHash=exit['hash'],scopeCount=1,scopeInventorySha=exit['scopeInventorySha']);path=self.journal/(self.name()+'.closed');path.write_bytes(body.canonical(side).encode());path.chmod(0o600);return side
    def test_closed_sidecar_only_follows_exact_terminal_ack_not_eof_or_sigquit(self):
        rows=self.genesis();self.ack(self.spool.prepare());self.terminal(rows);packet=self.spool.prepare();self.assertNotIn('closedWriters',packet);self.assertNotIn('drainCandidates',packet);self.ack(packet);packet=self.spool.prepare();self.assertEqual(1,len(packet['closedWriters']));self.assertNotIn('drainCandidates',packet)
    def test_sidecar_wrong_hash_rejected_without_deleting_logs(self):
        rows=self.genesis();self.ack(self.spool.prepare());side=self.terminal(rows);self.ack(self.spool.prepare());side['finalHash']='f'*64;(self.journal/(self.name()+'.closed')).write_text(body.canonical(side))
        with self.assertRaises(ValueError):self.spool.prepare()
        self.assertTrue((self.journal/self.name()).exists())
    def _assert_successful_typed_drain(self):
        rows=self.genesis();self.ack(self.spool.prepare());self.terminal(rows);self.ack(self.spool.prepare());self.ack(self.spool.prepare());command=dict(schemaVersion='1',profileId=body.PROFILE,generationId=self.s['generationId'],retirementIntentId='retirement-one',nativeConfigId='21',stopConfigVersion='2',stopState='STOP_REQUESTED',assignmentSetDigest='b'*64,assignments=[dict(assignment_id=self.s['assignmentId'])]);new=scope('assignment-new');self.spool.remember_desired(dict(domains=[dict(sourceMeasurement=new)],sourceRetirements=[command]));self.spool.begin_apply();self.make_proc(21,'121',10,'worker');self.genesis(new,21,'121');self.loaded(new,'2');shutil.rmtree(self.proc/'20');self.clock_value+=1;packet=self.spool.prepare();self.assertNotIn('drainCandidates',packet);self.ack(packet);packet=self.spool.prepare();self.assertEqual(1,len(packet['drainCandidates']));candidate=packet['drainCandidates'][0];self.assertEqual(['assignment-one'],candidate['excludedAssignmentIds']);self.assertEqual('5',candidate['writerHeads'][0]['fsyncSeq']);self.assertEqual(candidate['writerHeads'][0]['terminalHash'],candidate['writerHeads'][0]['fsyncHash']);self.assertEqual(packet,self.new_spool().prepare());self.ack(packet);packet=self.spool.prepare();self.assertTrue(packet is None or 'drainCandidates' not in packet)
    def test_typed_drain_requires_old_live_then_gone_terminal_ack_and_new_actual_exclusion(self):
        self._assert_successful_typed_drain()
    def test_live_writer_inventory_overrides_managed_file_exclusion(self):
        rows=self.genesis();self.ack(self.spool.prepare());self.terminal(rows);self.ack(self.spool.prepare());self.ack(self.spool.prepare());command=dict(retirementIntentId='retained-scope',generationId=self.s['generationId'],stopConfigVersion='2',stopState='STOP_REQUESTED',assignmentSetDigest='b'*64,assignments=[dict(assignment_id=self.s['assignmentId'])]);self.spool.remember_desired(dict(sourceRetirements=[command]));self.spool.begin_apply();self.make_proc(21,'121',10,'worker');self.genesis(self.s,21,'121');(self.http/'site.conf').write_text('server { return 204; }');self.spool.active_config('2',str(self.http));shutil.rmtree(self.proc/'20');self.clock_value+=1;self.ack(self.spool.prepare());packet=self.spool.prepare();self.assertTrue(packet is None or 'drainCandidates' not in packet)
    def test_real_local_http_compact_wire_and_bad_ack_retry_keep_exact_pending(self):
        self.genesis();received=[]
        class Handler(BaseHTTPRequestHandler):
            def log_message(self,*args):pass
            def do_POST(handler):
                raw=handler.rfile.read(int(handler.headers['Content-Length']));received.append((handler.path,raw,handler.headers['X-Kuocai-Node-Id'],handler.headers['Authorization']));packet=json.loads(raw);heads={r['writerId']:dict(writerId=r['writerId'],seq=r['seq'],hash=r['hash']) for r in packet['records']};ack=dict(batchId=packet['batchId'],stored=True,writers=[] if len(received)==1 else list(heads.values()));wire=json.dumps(dict(code='SUCCESS',data=ack)).encode();handler.send_response(200);handler.send_header('Content-Length',str(len(wire)));handler.end_headers();handler.wfile.write(wire)
        server=ThreadingHTTPServer(('127.0.0.1',0),Handler);thread=threading.Thread(target=server.serve_forever,daemon=True);thread.start()
        try:
            config=dict(controlPlane='http://127.0.0.1:'+str(server.server_port),nodeId='41',token='local-fixture-only')
            with patch.object(edge,'_BODY_IO',self.spool),patch.object(edge,'_BODY_IO_MODULE',body):
                with self.assertRaisesRegex(ValueError,'exact writer heads'):self.spool.report(config,edge.body_io_api_request)
                with self.spool.connect() as db:self.assertEqual(0,db.execute('SELECT COUNT(*) FROM source_file').fetchone()[0])
                self.spool.report(config,edge.body_io_api_request)
            self.assertEqual(2,len(received));self.assertEqual(received[0],received[1]);self.assertEqual('/api/self-hosted/agent/body-io',received[0][0]);self.assertEqual(body.canonical(json.loads(received[0][1])).encode(),received[0][1]);self.assertEqual('41',received[0][2]);self.assertEqual('Bearer local-fixture-only',received[0][3])
            with self.spool.connect() as db:self.assertEqual(3,db.execute('SELECT seq FROM source_file').fetchone()[0]);self.assertEqual(0,db.execute('SELECT COUNT(*) FROM source_pending').fetchone()[0])
        finally:server.shutdown();server.server_close();thread.join(2)
    def test_independent_reporter_retries_same_durable_packet_without_deleting_journal(self):
        self.genesis();calls=[]
        def unavailable(config,method,path,payload):calls.append(body.canonical(payload));raise OSError('offline')
        stop,thread=body.start_reporter({},unavailable,self.spool,interval=.03);time.sleep(.13);stop.set();thread.join(2);self.assertGreaterEqual(len(calls),2);self.assertEqual(1,len(set(calls)));self.assertTrue((self.journal/self.name()).exists())

class RenderTest(unittest.TestCase):
    def test_scope_on_every_http_https_redirect_and_icp_server_and_cache_peer_never_origin(self):
        with tempfile.TemporaryDirectory(prefix='kc-body-render-',dir=FIXTURES) as directory:
            domain=dict(domainName='source.example.test',originType='ip',originAddress='192.0.2.1',originProtocol='http',httpPort=80,httpsPort=443,sourceMeasurement=scope(),sourceCachePeerEndpoints=['cache.internal:80'],httpsEnabled=1,forceRedirect='on',certificate='TEST CERT',privateKey='TEST KEY')
            edge.write_domain_config(directory,domain);text=(Path(directory)/(edge.safe_name(domain['domainName'])+'.conf')).read_text();self.assertEqual(text.count('server {'),text.count('kc_body_io_scope '));self.assertEqual(text.count('server {'),text.count('kc_body_io_peer_role cache-peer;'));domain['icpBlocked']=True;edge.write_domain_config(directory,domain);text=(Path(directory)/(edge.safe_name(domain['domainName'])+'.conf')).read_text(encoding='utf-8');self.assertEqual(text.count('server {'),text.count('kc_body_io_scope '))
    def test_http_journal_is_opt_in_and_scope_injection_or_empty_peer_marker_rejected(self):
        policy=dict(directory='/cache',maxSizeGb=5);self.assertNotIn('kc_body_io_journal',edge.base_config_content(policy));self.assertIn('kc_body_io_journal /var/lib/kuocai-edge/body-io;',edge.base_config_content(dict(policy,bodyIoMeasurementEnabled=True)));bad=dict(sourceMeasurement=dict(scope(),assignmentId='x;return 200;'))
        with self.assertRaises(ValueError):edge.body_source_lines(bad)
        with self.assertRaises(ValueError):edge.body_source_lines(dict(sourceMeasurement=scope(),sourceCachePeerEndpoints=[]))
    def test_installer_and_runtime_versions_are_explicit_17_with_companion_not_old_r7_claim(self):
        self.assertEqual('1.7.0',body.VERSION);self.assertEqual('1.7.0',edge.AGENT_VERSION)
        source=(ROOT.parents[1]/'java/com/kuocai/cdn/service/SelfHostedNodeInstallService.java').read_text(encoding='utf-8');self.assertIn('CURRENT_AGENT_VERSION = "1.7.0"',source);self.assertIn('/opt/kuocai-edge/kuocai-body-io-agent.py',source)

class ClockTest(unittest.TestCase):
    def tracking(self,**changes):
        fields={'Stratum':'3','Ref time (UTC)':'Sun Oct 18 05:59:50 2026','System time':'0.001 seconds slow of NTP time','Root delay':'0.002 seconds','Root dispersion':'0.001 seconds','Skew':'1.000 ppm','Leap status':'Normal'};fields.update(changes);return types.SimpleNamespace(returncode=0,stdout='\n'.join(k+' : '+v for k,v in fields.items()))
    def clocks(self):
        now=int(datetime(2026,10,18,6,0,tzinfo=timezone.utc).timestamp()*1000000000);return patch.object(body.time,'time_ns',side_effect=[now-1000000,now,now])
    def test_real_chronyc_parser_uses_measured_positive_error_bound(self):
        calls=[]
        def run(command,**kwargs):calls.append((command,kwargs));return self.tracking()
        with self.clocks(),patch.object(body.time,'monotonic_ns',return_value=123456789):result=body.calibrated_clock('writer','writer:0',run=run)
        self.assertEqual(['chronyc','-n','tracking'],calls[0][0]);self.assertEqual(2,calls[0][1]['timeout']);self.assertEqual(5,result['errorBoundMs']);self.assertEqual('123456789',result['monoNs']);self.assertEqual('writer:0',result['clockEpoch'])
    def test_unsynchronized_expired_nonfinite_or_unbounded_clock_is_rejected(self):
        for change in ({'Leap status':'Not synchronised'},{'Ref time (UTC)':'Sun Oct 18 05:00:00 2026'},{'System time':'nan seconds'},{'Root dispersion':'61 seconds'}):
            with self.subTest(change=change),self.clocks(),self.assertRaises((RuntimeError,ValueError)):body.calibrated_clock('writer','writer:0',run=lambda *a,**k:self.tracking(**change))
    def test_missing_chronyc_does_not_become_zero_clock_evidence(self):
        with self.clocks(),self.assertRaises(FileNotFoundError):body.calibrated_clock('writer','writer:0',run=lambda *a,**k:(_ for _ in ()).throw(FileNotFoundError('fixture executable absent')))

class ActualCInteropTest(unittest.TestCase):
    """Unmodified extracted-C/MSVC output, with simulated process/event data; no Linux I/O claim."""
    directory=Path(__file__).resolve().parent/'fixtures/body-io-c'
    hashes={'actual-main.jsonl':'69b3aff40c05b0f5c426b605158c68c9b5a33057bfd6c8bf92ec51f1b1bad26e','actual-child.jsonl':'871a4329407dfa7703f121b7b7f1e960fdbc6a4269fc076e459ef7303bcd3268','actual-unknown.jsonl':'a4f9ee95c6a25837b026be865a3afab4c501b7c60e92acce9f6b18583a845b52'}
    def rows(self,name):
        raw=(self.directory/name).read_bytes();self.assertEqual(self.hashes[name],body.hashlib.sha256(raw).hexdigest());return [body.parse_record(line) for line in raw.splitlines(keepends=True)]
    def wire(self,row):
        row=dict(row);row['hash']=body.hashlib.sha256(body.canonical({k:v for k,v in row.items() if k!='hash'}).encode()).hexdigest();return (body.canonical(row)+'\n').encode()
    def test_actual_c_main_child_and_unknown_full_chains_parse_without_relabeling(self):
        for name,count in [('actual-main.jsonl',13),('actual-child.jsonl',15),('actual-unknown.jsonl',14)]:
            with self.subTest(name=name):self.assertEqual(count,len(self.rows(name)))
        gap=next(r for r in self.rows('actual-unknown.jsonl') if r['peerRole']=='UNKNOWN');self.assertEqual('source-gap',gap['type']);self.assertEqual('0',gap['acceptedBytes']);self.assertEqual('UNKNOWN',body.parse_record(self.wire(gap))['peerRole'])
    def test_unknown_is_not_accepted_as_attributed_bytes_or_non_gap_control(self):
        gap=next(r for r in self.rows('actual-unknown.jsonl') if r['peerRole']=='UNKNOWN')
        for change in ({'type':'body-event','acceptedBytes':'1','direction':'origin'},{'type':'checkpoint'},{'acceptedBytes':'1'}):
            with self.subTest(change=change),self.assertRaisesRegex(ValueError,'unknown peer'):body.parse_record(self.wire(dict(gap,**change)))
    def test_actual_child_empty_tuple_closes_refs_but_cannot_become_a_main_terminal(self):
        child=next(r for r in self.rows('actual-child.jsonl') if r['type']=='request-end' and not r['isMain']);self.assertEqual('',child['terminalClockEpoch']);self.assertEqual(0,child['originalLogUtcMs'])
        for kind in ('request-end','cache-classified'):
            self.assertFalse(body.parse_record(self.wire(dict(child,type=kind)))['isMain'])
            with self.assertRaisesRegex(ValueError,'terminal clock tuple'):body.parse_record(self.wire(dict(child,type=kind,isMain=True)))
    def test_main_terminal_keeps_clock_requirements_and_child_cannot_claim_main_clock(self):
        rows=[r for r in self.rows('actual-main.jsonl') if r['type'] in ('request-end','cache-classified') and r['isMain']];self.assertEqual(2,len(rows))
        for row in rows:
            empty=dict(row,originalLogUtcMs=0,terminalObservedUtcMs=0,terminalObservedUtcNs='0',terminalObservedMonoNs='0',terminalClockEpoch='',terminalClockErrorNs='0')
            with self.assertRaisesRegex(ValueError,'terminal clock tuple'):body.parse_record(self.wire(empty))
            with self.assertRaisesRegex(ValueError,'nonterminal clock tuple'):body.parse_record(self.wire(dict(row,isMain=False)))
    def test_actual_c_negative_wire_variants_remain_rejected(self):
        for name in ('bad-hash.jsonl','bad-noncanonical-backslash.jsonl','bad-short-control-escape.jsonl'):
            with self.subTest(name=name),self.assertRaises(ValueError):
                for line in (self.directory/name).read_bytes().splitlines(keepends=True):body.parse_record(line)

class ApplyTest(unittest.TestCase):
    """Real apply/render/copy/SQLite; nginx commands and Windows symlink mechanics are fixtures."""
    def setUp(self):
        self.fixture=SpoolTest(methodName='runTest');self.fixture.setUp();self.addCleanup(self.fixture.doCleanups);self.spool=self.fixture.spool;self.base=self.fixture.base;self.events=[]
        self.domain=dict(domainName='apply.example.test',originType='ip',originAddress='192.0.2.1',originProtocol='http',httpPort=80,httpsEnabled=0,sourceMeasurement=scope('assignment-new'))
        self.old=self.base/'old-http';self.old.mkdir();self.filename=edge.safe_name(self.domain['domainName'])+'.conf';self.old_text='server {\n kc_body_io_scope '+' '.join(self.fixture.s[k] for k in body.SCOPE_KEYS)+';\n}\n';(self.old/self.filename).write_text(self.old_text)
        # The real installer and the agent's main entry both initialize this parent before apply_config.
        self.release_root = self.base / 'releases'
        self.release_root.mkdir(mode=0o700)
        self.active=str(self.base/'active');Path(self.active).write_text(str(self.old));self.links={self.active:str(self.old)};self.original_replace=os.replace;self.original_islink=os.path.islink;self.original_realpath=os.path.realpath
    def patches(self,test_results,reload_error=False):
        stack=ExitStack();original_begin=self.spool.begin_apply;original_active=self.spool.active_config
        def begin():self.events.append('begin');original_begin()
        def active(version,path):self.events.append('actual');original_active(version,path)
        def reload():
            self.events.append('reload')
            with self.spool.connect() as db:self.assertEqual(0,db.execute('SELECT COUNT(*) FROM source_active').fetchone()[0])
            if reload_error:raise RuntimeError('fixture reload failed')
        def symlink(target,path):self.links[str(path)]=str(target);Path(path).write_text(str(target))
        def replace(source,target):
            self.original_replace(source,target)
            if str(source) in self.links:self.links[str(target)]=self.links.pop(str(source))
            else:self.links.pop(str(target),None)
        replacements=dict(RELEASE_ROOT=str(self.base/'releases'),ACTIVE_LINK=self.active,STREAM_ACTIVE_LINK=str(self.base/'stream-active'),body_io_spool=lambda:self.spool,prepare_body_io_directory=lambda:None,detected_disks=lambda:[dict(mountPath='/',writable=True)],install_base_config=lambda policy:None,save_active_cache_policy=lambda policy:None,save_uri_statistics_config=lambda *args:None,reload_nginx=reload,nginx_worker_pids=lambda:{20},retire_previous_nginx_workers=lambda pids:self.events.append('sigquit'),api_request=lambda *args:self.events.append('apply-result'))
        stack.enter_context(patch.multiple(edge,**replacements));stack.enter_context(patch.object(self.spool,'begin_apply',side_effect=begin));stack.enter_context(patch.object(self.spool,'active_config',side_effect=active));stack.enter_context(patch.object(edge.os,'symlink',side_effect=symlink));stack.enter_context(patch.object(edge.os,'replace',side_effect=replace));stack.enter_context(patch.object(edge.os.path,'islink',side_effect=lambda path:str(path) in self.links or self.original_islink(path)));stack.enter_context(patch.object(edge.os.path,'realpath',side_effect=lambda path:self.links[str(path)] if str(path) in self.links else self.original_realpath(path)));stack.enter_context(patch.object(edge.subprocess,'run',side_effect=test_results));return stack
    def test_actual_apply_fallback_tracks_loaded_old_scope_after_nginx_validation_and_reload(self):
        tests=[types.SimpleNamespace(returncode=1,stderr='fixture bad directive in '+self.filename,stdout=''),types.SimpleNamespace(returncode=0,stderr='',stdout='')]
        with self.patches(tests):version,warning=edge.apply_config({},dict(version=2,cachePolicy=dict(bodyIoMeasurementEnabled=True),domains=[self.domain]))
        self.assertEqual(2,version);self.assertIn('kept its previous configuration',warning);self.assertEqual(self.old_text,(self.base/'releases/2/http'/self.filename).read_text());self.assertEqual(['begin','reload','sigquit','actual','apply-result'],self.events)
        with self.spool.connect() as db:self.assertEqual(['assignment-one'],json.loads(db.execute('SELECT assignment_ids_json FROM source_active').fetchone()[0]))
    def test_reload_failure_rolls_back_link_and_keeps_actual_config_evidence_invalid(self):
        with self.patches([types.SimpleNamespace(returncode=0,stderr='',stdout='')],reload_error=True),self.assertRaisesRegex(RuntimeError,'fixture reload failed'):edge.apply_config({},dict(version=2,cachePolicy=dict(bodyIoMeasurementEnabled=True),domains=[self.domain]))
        self.assertEqual(str(self.old),self.links[self.active]);self.assertEqual(['begin','reload'],self.events)
        with self.spool.connect() as db:self.assertEqual(0,db.execute('SELECT COUNT(*) FROM source_active').fetchone()[0])

    def set_existing_release(self):
        # Simulate the old, live release being retried after the agent restarts.
        target = self.release_root / '2' / 'http'
        target.parent.mkdir(mode=0o700)
        self.old.rename(target)
        self.old = target
        self.links[self.active] = str(target)
        Path(self.active).write_text(str(target))
        return (target / self.filename).stat().st_ino

    def repeat_version(self, fail=False):
        success = types.SimpleNamespace(returncode=0, stderr='', stdout='')
        desired = dict(version=2, cachePolicy=dict(bodyIoMeasurementEnabled=True), domains=[self.domain])
        with self.patches([success], reload_error=fail):
            return edge.apply_config({}, desired)

    def test_repeat_revision_preserves_the_original_release(self):
        inode = self.set_existing_release()
        version, _ = self.repeat_version()
        self.assertEqual(2, version)
        selected = Path(self.links[self.active])
        self.assertEqual(self.release_root, selected.parent.parent)
        self.assertRegex(selected.parent.name, r'^2\.[a-f0-9]{24}$')
        self.assertEqual('http', selected.name)
        self.assertTrue((selected / self.filename).is_file())
        self.assertEqual(0o700, selected.parent.stat().st_mode & 0o777)
        self.assertEqual(inode, (self.old / self.filename).stat().st_ino)
        self.assertEqual(self.old_text, (self.old / self.filename).read_text())
        self.assertEqual(['begin','reload','sigquit','actual','apply-result'], self.events)

    def test_repeat_revision_failure_keeps_the_rollback_target_readable(self):
        inode = self.set_existing_release()
        with self.assertRaisesRegex(RuntimeError, 'fixture reload failed'):
            self.repeat_version(fail=True)
        self.assertEqual(self.old, Path(self.links[self.active]))
        self.assertEqual(inode, (self.old / self.filename).stat().st_ino)
        self.assertEqual(self.old_text, (self.old / self.filename).read_text())
        self.assertEqual(['begin','reload'], self.events)
        with self.spool.connect() as db:
            self.assertEqual(0, db.execute('SELECT COUNT(*) FROM source_active').fetchone()[0])

    def test_repeat_revision_never_overwrites_an_unrelated_file(self):
        occupied = self.release_root / '2'
        occupied.write_bytes(b'keep')
        inode = occupied.stat().st_ino
        version, _ = self.repeat_version()
        self.assertEqual(2, version)
        self.assertEqual(inode, occupied.stat().st_ino)
        self.assertEqual(b'keep', occupied.read_bytes())
        self.assertNotEqual(occupied, Path(self.links[self.active]).parent)
        self.assertTrue((Path(self.links[self.active]) / self.filename).is_file())


if __name__=='__main__':unittest.main(verbosity=2)
