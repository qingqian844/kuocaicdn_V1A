#!/usr/bin/env python3
"""Protocol/pinned-source author checks. Fixtures do not establish actual nginx I/O."""
import difflib
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import sys
import tarfile
import tempfile
import unittest
sys.dont_write_bytecode=True
ROOT=Path(__file__).resolve().parents[1]
CHECK_OUTPUT=Path(os.environ['KC_BODY_IO_CHECK_OUTPUT']).resolve() if os.environ.get('KC_BODY_IO_CHECK_OUTPUT') else Path(tempfile.mkdtemp(prefix='kc-body-io-author-'))
CHECK_OUTPUT.mkdir(parents=True,exist_ok=True)
REFERENCE=Path(os.environ['KC_NGINX_REFERENCE']).resolve() if os.environ.get('KC_NGINX_REFERENCE') else CHECK_OUTPUT/'reference'/'nginx-1.28.0'
if not REFERENCE.exists():
    REFERENCE.parent.mkdir(parents=True,exist_ok=True)
    with tarfile.open(ROOT/'vendor/nginx-1.28.0.tar.gz') as archive:archive.extractall(REFERENCE.parent,filter='data')
def load(name,path):
    spec=importlib.util.spec_from_file_location(name,path);module=importlib.util.module_from_spec(spec);spec.loader.exec_module(module);return module
patch=load('kc_patch',ROOT/'patch_nginx.py');journal=load('kc_journal',ROOT/'verify_journal.py')
class AuthorChecks(unittest.TestCase):
    def test_official_archive_and_every_patch_input_exact(self):
        lock=json.loads((ROOT/'nginx-source-lock.json').read_text());self.assertEqual(hashlib.sha256((ROOT/'vendor/nginx-1.28.0.tar.gz').read_bytes()).hexdigest(),lock['sha256'])
        changes=patch.patched(REFERENCE)
        expected=''.join(''.join(difflib.unified_diff(before.decode().splitlines(True),after.decode().splitlines(True),fromfile='a/'+name,tofile='b/'+name)) for name,(before,after) in sorted(changes.items()))
        self.assertEqual((ROOT/'nginx-1.28.0-body-io.patch').read_text(),expected)
    def test_c_record_keys_are_exact_closed_schema_and_sorted(self):
        source=(ROOT/'module/ngx_http_kc_body_io_module.c').read_text();begin=source.index('    S("acceptedBytes"');end=source.index('#undef S',begin)
        actual=re.findall(r'\b[SR]\("([A-Za-z0-9]+)"',source[begin:end]);self.assertEqual(actual,sorted(journal.SPEC['record']['required']));self.assertEqual(len(actual),len(set(actual)))
    def test_tls_count_hook_is_positive_library_return_not_copy(self):
        changes=patch.patched(REFERENCE);ssl=changes['src/event/ngx_event_openssl.c'][1].decode()
        self.assertIn('if (n > 0) kc_body_io_tls_accept(c, (size_t) n, "ssl_write")',ssl)
        self.assertIn('if (n > 0 && written > 0) kc_body_io_tls_accept(c, written, "ssl_write")',ssl)
        copy=ssl[ssl.index('kc_body_io_tls_copy(c, in->buf, size);'):ssl.index('kc_body_io_tls_copy(c, in->buf, size);')+180]
        self.assertNotIn('kc_body_io_tls_accept',copy)
    def test_builtin_log_count_time_preserves_original_formatted_cached_msec(self):
        changes=patch.patched(REFERENCE);source=changes['src/http/modules/ngx_http_log_module.c'][1].decode()
        begin=source.index('ngx_http_log_msec(ngx_http_request_t *r, u_char *buf, ngx_http_log_op_t *op)\n{')
        body=source[begin:source.index('\n}',begin)]
        self.assertIn('seconds = tp->sec;',body);self.assertIn('millis = tp->msec;',body)
        self.assertLess(body.index('end = ngx_sprintf'),body.index('kc_body_io_original_log_time'))
        self.assertIn('return end;',body)
    def test_byte_canonical_hash_tamper_duplicate_and_unknown_properties_fail(self):
        record={key:rule.get('default','') for key,rule in journal.SPEC['record']['properties'].items()}
        record.update(schemaVersion='1',profileId='self-hosted-body-io-v1',cacheAttribution='main-request-class',type='worker-start',cacheClass='PENDING',attemptCacheClass='PENDING',seq='1',utcMs=1000,utcNs='1000000000')
        record['hash']=journal.record_hash(record);journal.check_record(record)
        record['acceptedBytes']='1';self.assertRaises(ValueError,journal.check_record,record)
        record['extra']=1;self.assertRaises(ValueError,journal.check_record,record)
        self.assertRaises(ValueError,json.loads,'{"x":1,"x":2}',object_pairs_hook=journal.unique)
    def test_full_fixed_inventory_exit_and_sidecar_chain_and_negative_missing_close(self):
        scope=dict(assignmentId='fixture-assignment',configRevision='1',generationId='fixture-generation',hostEpoch='fixture-host',nodeId='1',streamId='fixture-stream')
        inventory=hashlib.sha256(journal.canonical([scope])).hexdigest();rows=[]
        for kind in ['worker-start','scope-open','worker-ready','checkpoint','scope-close','worker-exit']:
            record={key:rule.get('default','') for key,rule in journal.SPEC['record']['properties'].items()}
            record.update(schemaVersion='1',profileId='self-hosted-body-io-v1',cacheAttribution='main-request-class',type=kind,cacheClass='PENDING',attemptCacheClass='PENDING',seq=str(len(rows)+1),utcMs=1000+len(rows),utcNs=str((1000+len(rows))*1000000),monoNs=str(1000000000+len(rows)),writerId='fixture-only-writer',bootId='fixture-boot',pid=123,startTicks='456',producerBuildSha='a'*64,scopeCount=1,scopeInventorySha=inventory,prevHash=rows[-1]['hash'] if rows else journal.ZERO)
            if kind in ('scope-open','scope-close'):record.update(scope)
            record['hash']=journal.record_hash(record);rows.append(record)
        directory=Path(tempfile.mkdtemp(prefix='protocol-fixture-',dir=CHECK_OUTPUT));path=directory/'fixture.jsonl';path.write_bytes(b''.join(journal.canonical(r)+b'\n' for r in rows))
        sidecar=directory/'fixture.jsonl.closed';final=rows[-1];sidecar.write_bytes(journal.canonical(dict(finalHash=final['hash'],finalSeq=final['seq'],scopeCount=1,scopeInventorySha=inventory,writerId=final['writerId'])))
        result=journal.verify(path,sidecar);self.assertEqual(result['structuralIntegrity'],'VALID');self.assertEqual(result['sourceVerification'],'NOT_GRANTED');self.assertEqual(result['independentLinuxIoAcceptance'],'NOT_RUN')
        sidecar.write_bytes(b'{}');self.assertRaises(ValueError,journal.verify,path,sidecar)
        del rows[-2]
        for i,r in enumerate(rows):r.update(seq=str(i+1),prevHash=rows[i-1]['hash'] if i else journal.ZERO);r['hash']=journal.record_hash(r)
        path.write_bytes(b''.join(journal.canonical(r)+b'\n' for r in rows));self.assertRaises(ValueError,journal.verify,path)
if __name__=='__main__':unittest.main(verbosity=2)
