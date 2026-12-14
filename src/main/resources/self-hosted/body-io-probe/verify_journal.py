#!/usr/bin/env python3
"""Strict local byte/chain/protocol checks. This does not attest a running producer or source trust."""
import argparse
import hashlib
import json
from pathlib import Path
import re

ROOT=Path(__file__).resolve().parent
SPEC=json.loads((ROOT/'protocol-v1.json').read_text(encoding='utf-8'))
ZERO='0'*64
SCOPE_KEYS=('assignmentId','configRevision','generationId','hostEpoch','nodeId','streamId')
def canonical(value):return json.dumps(value,sort_keys=True,separators=(',',':'),ensure_ascii=True).encode('ascii')
def unique(pairs):
    result={}
    for key,value in pairs:
        if key in result:raise ValueError('duplicate JSON property')
        result[key]=value
    return result
def record_hash(record):return hashlib.sha256(canonical({k:v for k,v in record.items() if k!='hash'})).hexdigest()
def check_record(record):
    schema=SPEC['record']
    if set(record)!=set(schema['required']):raise ValueError('record key set differs from fixed protocol')
    for key,rule in schema['properties'].items():
        value=record[key];kind=rule['type']
        if kind=='string' and (type(value) is not str or len(value)>512 or any(ord(c)<32 or ord(c)>126 for c in value)):raise ValueError('bounded ASCII string required: '+key)
        if kind=='integer' and (type(value) is not int or not rule['minimum']<=value<=rule['maximum']):raise ValueError('safe integer required: '+key)
        if kind=='boolean' and type(value) is not bool:raise ValueError('boolean required: '+key)
        if 'pattern' in rule and re.fullmatch(rule['pattern'],value) is None:raise ValueError('canonical token required: '+key)
        if 'const' in rule and value!=rule['const']:raise ValueError('constant changed: '+key)
        if 'enum' in rule and value not in rule['enum']:raise ValueError('unknown enum: '+key)
    if int(record['utcNs'])//1000000!=record['utcMs']:raise ValueError('actual UTC nano/milli tuple changed')
    if record['hash']!=record_hash(record):raise ValueError('record SHA mismatch')
def verify(path,closed=None):
    previous=ZERO;rows=[];writer=None;inventory={};open_scopes=set();ready=False;exited=False;requests={};attempts=set();incomplete=[];hashes={'0':ZERO}
    with Path(path).open('rb') as stream:
        for raw in stream:
            if len(raw)>16384 or not raw.endswith(b'\n'):raise ValueError('oversized or unterminated JSONL record')
            record=json.loads(raw.decode('ascii'),object_pairs_hook=unique);check_record(record)
            if raw!=canonical(record)+b'\n':raise ValueError('noncanonical raw bytes')
            if record['seq']!=str(len(rows)+1) or record['prevHash']!=previous:raise ValueError('sequence/previous hash discontinuity')
            identity=tuple(record[k] for k in ('writerId','bootId','pid','startTicks','producerBuildSha','scopeInventorySha','scopeCount'))
            if writer is None:writer=identity
            elif writer!=identity:raise ValueError('writer identity/inventory changed')
            if exited:raise ValueError('record after terminal worker-exit')
            if record['flushedThroughSeq'] not in hashes or hashes[record['flushedThroughSeq']]!=record['flushedThroughHash']:raise ValueError('flushed predecessor is not an exact earlier row')
            kind=record['type'];scope={k:record[k] for k in SCOPE_KEYS};assignment=record['assignmentId'];request_id=record['requestId']
            if not rows and kind!='worker-start':raise ValueError('first record must be worker-start')
            if kind=='scope-open':
                if ready or not all(scope.values()) or assignment in inventory:raise ValueError('scope-open is late, duplicate or missing host identity')
                inventory[assignment]=scope;open_scopes.add(assignment)
            elif kind=='worker-ready':
                actual=[inventory[k] for k in sorted(inventory)]
                if ready or record['scopeCount']!=len(actual) or hashlib.sha256(canonical(actual)).hexdigest()!=record['scopeInventorySha']:raise ValueError('actual loaded scope inventory differs')
                ready=True
            elif assignment and (assignment not in open_scopes or scope!=inventory[assignment]):raise ValueError('event scope is not an exact currently-open loaded assignment')
            if kind=='scope-close':open_scopes.remove(assignment)
            if kind in ('source-gap','clock-discontinuity'):incomplete.append(kind+':'+record['reason'])
            if kind=='request-start':
                if request_id in requests or not request_id:raise ValueError('duplicate/missing request identity')
                requests[request_id]={'edge':0,'origin':0,'cache-peer':0,'closed':False,'class':None,'main':record['isMain'],'mainId':record['mainRequestId']}
            if kind in ('attempt-start','attempt-end','body-event','request-end','cache-classified','io-discard'):
                if request_id not in requests or requests[request_id]['closed']:raise ValueError('event without open exact request')
            if kind=='attempt-start':
                if not record['attemptId'] or record['attemptId'] in attempts:raise ValueError('duplicate attempt')
                attempts.add(record['attemptId'])
            if kind=='attempt-end':
                if record['attemptId'] not in attempts:raise ValueError('attempt-end without attempt-start')
                attempts.remove(record['attemptId'])
            if kind=='body-event':
                direction=record['direction']
                if direction not in ('edge','origin','cache-peer') or int(record['acceptedBytes'])<=0:raise ValueError('body-event needs exact positive accepted bytes and direction')
                if direction!='edge' and record['attemptId'] not in attempts:raise ValueError('upstream body has no actual open attempt')
                if record['cacheClass']!='PENDING':raise ValueError('body cache class must await stable main association')
                requests[request_id][direction]+=int(record['acceptedBytes'])
            elif int(record['acceptedBytes']):raise ValueError('control record invented accepted bytes')
            if kind in ('request-end','cache-classified') and record['isMain']:
                if int(record['terminalObservedUtcNs'])//1000000!=record['terminalObservedUtcMs'] or not record['terminalClockEpoch'] or not int(record['terminalObservedMonoNs']):raise ValueError('original terminal observation tuple missing')
                if int(record['terminalObservedMonoNs'])>int(record['monoNs']):raise ValueError('terminal observation is after its emission')
                if not record['cacheFinal'] or record['cacheClass'] in ('PENDING','UNKNOWN') or not record['terminalStatus'] or not record['originalLogUtcMs']:incomplete.append('request-terminal-or-classification-unproven:'+request_id)
            if kind=='cache-classified':
                request=requests[request_id]
                if not request['main'] or request['class'] is not None:raise ValueError('cache classification must occur once for main request')
                request['class']=record['cacheClass']
            if kind=='request-end':
                request=requests[request_id]
                if [request[k] for k in ('edge','origin','cache-peer')]!=[int(record[k]) for k in ('edgeBytes','originBytes','cachePeerBytes')]:raise ValueError('closed request counters differ from exact body events')
                if request['main'] and request['class']!=record['cacheClass']:raise ValueError('main cache classification changed or absent')
                request['closed']=True
            if kind=='worker-exit':
                if not ready or open_scopes or attempts or any(not r['closed'] for r in requests.values()):raise ValueError('worker exit has open source scopes or request/attempt references')
                exited=True
            previous=record['hash'];hashes[record['seq']]=previous;rows.append(record)
    if not rows:raise ValueError('empty journal is not coverage')
    if closed:
        sidecar=json.loads(Path(closed).read_text(encoding='ascii'),object_pairs_hook=unique)
        expected={'finalHash':previous,'finalSeq':str(len(rows)),'scopeCount':rows[-1]['scopeCount'],'scopeInventorySha':rows[-1]['scopeInventorySha'],'writerId':rows[-1]['writerId']}
        if not exited or sidecar!=expected or Path(closed).read_bytes()!=canonical(expected):raise ValueError('closed sidecar differs from actual terminal row')
    return {'structuralIntegrity':'VALID','rows':len(rows),'workerExitRecord':exited,'closedSidecarChecked':bool(closed),'incompleteReasons':incomplete,'sourceVerification':'NOT_GRANTED','livePidExecutableAttestation':'NOT_CHECKED','independentLinuxIoAcceptance':'NOT_RUN'}
def main():
    parser=argparse.ArgumentParser();parser.add_argument('journal',type=Path);parser.add_argument('--closed',type=Path);args=parser.parse_args();print(json.dumps(verify(args.journal,args.closed),indent=2))
if __name__=='__main__':main()
