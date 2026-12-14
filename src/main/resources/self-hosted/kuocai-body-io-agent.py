"""Durable collector for the body-I/O producer. Neither EOF nor an apply ACK is a drain proof."""
import hashlib
import json
import os
import re
import sqlite3
import stat
import time
import uuid
import math
import subprocess
import threading
import sys
from datetime import datetime, timezone
from contextlib import contextmanager

VERSION = "1.7.0"

PROFILE = "self-hosted-body-io-v1"
JOURNAL_ROOT = "/var/lib/kuocai-edge/body-io"
DATABASE = "/var/lib/kuocai-edge/body-io.sqlite3"
MAX_LINE = 65536
MAX_BATCH = 256 * 1024
MAX_RECORDS = 256
SCOPE_KEYS = ("generationId", "assignmentId", "streamId", "hostEpoch", "configRevision", "nodeId")
HEX = re.compile(r"[a-f0-9]{64}\Z")
FILE = re.compile(r"body-io\.([1-9][0-9]*)\.([1-9][0-9]*)\.([a-f0-9]{32})\.jsonl\Z")
TOKEN = re.compile(r"[a-zA-Z0-9][a-zA-Z0-9._:-]{0,159}\Z")
DECIMAL = re.compile(r"(?:0|[1-9][0-9]{0,18})\Z")
RECORD_KEYS = set("acceptedBytes assignmentId attemptCacheClass attemptId bootId cacheAttribution cacheClass cacheFinal cachePeerBytes clockEpoch clockErrorNs configRevision coverageFromMonoNs coverageFromUtcMs coverageToMonoNs coverageToUtcMs direction edgeBytes flushedThroughHash flushedThroughSeq generationId hash hostEpoch http2StreamId ioKind isMain mainRequestId monoNs nodeId originBytes originalLogUtcMs peer peerRole pid prevHash producerBuildSha profileId reason requestId schemaVersion scopeCount scopeInventorySha seq slice startTicks streamId terminalClockEpoch terminalClockErrorNs terminalObservedMonoNs terminalObservedUtcMs terminalObservedUtcNs terminalStatus type utcMs utcNs writerId".split())
DECIMAL_KEYS = set("acceptedBytes cachePeerBytes clockErrorNs coverageFromMonoNs coverageToMonoNs edgeBytes flushedThroughSeq monoNs originBytes seq startTicks utcNs terminalObservedUtcNs terminalObservedMonoNs terminalClockErrorNs".split())
INTEGER_KEYS = set("coverageFromUtcMs coverageToUtcMs originalLogUtcMs pid scopeCount terminalStatus utcMs terminalObservedUtcMs".split())
TYPES = set("worker-start scope-open worker-ready checkpoint request-start attempt-start body-event attempt-end cache-classified request-end io-discard source-gap clock-discontinuity scope-close worker-exit".split())
CACHE_CLASSES = set("PENDING UNKNOWN NOT_APPLICABLE MISS BYPASS EXPIRED STALE UPDATING REVALIDATED HIT SCARCE".split())


def canonical(value):
    # Final producer kc_quote and independent verifier use JSON short control escapes.
    return json.dumps(value, sort_keys=True, ensure_ascii=True, allow_nan=False, separators=(',', ':'))


def unique_object(pairs):
    out = {}
    for key, value in pairs:
        if key in out:
            raise ValueError("body I/O duplicate JSON key")
        out[key] = value
    return out


def parse_record(line):
    if len(line) > MAX_LINE or not line.endswith(b"\n"):
        raise ValueError("body I/O record exceeds frame limit")
    row = json.loads(line.decode("utf-8"), object_pairs_hook=unique_object)
    if not isinstance(row, dict) or set(row) != RECORD_KEYS or row.get("schemaVersion") != "1" or row.get("profileId") != PROFILE:
        raise ValueError("body I/O profile mismatch")
    if line != (canonical(row) + "\n").encode("utf-8"):
        raise ValueError("body I/O noncanonical frame")
    for key in RECORD_KEYS:
        value = row[key]
        if key in INTEGER_KEYS:
            if type(value) is not int or not 0 <= value <= 9007199254740991:
                raise ValueError("body I/O integer field invalid")
        elif key in ("isMain", "cacheFinal"):
            if type(value) is not bool:
                raise ValueError("body I/O boolean field invalid")
        elif not isinstance(value, str) or len(value)>512 or any(ord(c)<32 or ord(c)>126 for c in value):
            raise ValueError("body I/O unbounded or nonprintable ASCII string field")
        if key in DECIMAL_KEYS and (not DECIMAL.fullmatch(value) or int(value) > 9223372036854775807):
            raise ValueError("body I/O decimal field invalid")
    if row['type'] not in TYPES or row['cacheClass'] not in CACHE_CLASSES or row['attemptCacheClass'] not in CACHE_CLASSES or row['cacheAttribution'] != 'main-request-class':
        raise ValueError('body I/O enum field invalid')
    if row['direction'] not in ('', 'edge', 'origin', 'cache-peer') or row['peerRole'] not in ('', 'origin', 'cache-peer', 'UNKNOWN') or row['ioKind'] not in ('', 'writev', 'sendfile', 'ssl_write', 'ssl_sendfile', 'recv', 'readv', 'ssl_read'):
        raise ValueError('body I/O transport field invalid')
    if row['peerRole']=='UNKNOWN' and (row['type']!='source-gap' or int(row['acceptedBytes'])!=0):
        raise ValueError('body I/O unknown peer is a zero-byte gap, never an attributed event')
    if row['pid'] < 1 or int(row['startTicks']) < 1 or row['type'] == 'body-event' and int(row['acceptedBytes']) < 1:
        raise ValueError('body I/O positive identity/event required')
    if int(row['utcNs']) // 1000000 != row['utcMs'] or int(row['terminalObservedUtcNs']) // 1000000 != row['terminalObservedUtcMs']:
        raise ValueError('body I/O actual nanoseconds/milliseconds mismatch')
    if row['type'] in ('request-end','cache-classified') and row['isMain']:
        if not row['terminalClockEpoch']:
            raise ValueError('body I/O terminal clock tuple missing')
    elif row['originalLogUtcMs'] or row['terminalObservedUtcMs'] or int(row['terminalObservedUtcNs']) or int(row['terminalObservedMonoNs']) or int(row['terminalClockErrorNs']) or row['terminalClockEpoch']:
        raise ValueError('body I/O nonterminal clock tuple is not empty')
    if any(row[key] for key in SCOPE_KEYS) and not all(isinstance(row[key], str) and TOKEN.fullmatch(row[key]) for key in SCOPE_KEYS):
        raise ValueError('body I/O partial host scope')
    if not all(HEX.fullmatch(row[key]) for key in ('scopeInventorySha', 'producerBuildSha')):
        raise ValueError('body I/O inventory/build hash invalid')
    seq = row.get("seq")
    if not isinstance(seq, str) or not re.fullmatch(r"[1-9][0-9]{0,18}", seq) or int(seq) > 9223372036854775807:
        raise ValueError("body I/O sequence invalid")
    supplied = row.get("hash")
    if not isinstance(supplied, str) or not HEX.fullmatch(supplied) or not isinstance(row.get("prevHash"), str) or not HEX.fullmatch(row["prevHash"]):
        raise ValueError("body I/O hash invalid")
    content = dict(row)
    del content["hash"]
    if hashlib.sha256(canonical(content).encode("utf-8")).hexdigest() != supplied:
        raise ValueError("body I/O frame hash mismatch")
    return row


def process_identity(pid, proc_root="/proc"):
    """A PID is never an identity on its own. Read start ticks before and after hashing the live executable."""
    root = os.path.join(proc_root, str(int(pid)))
    def ticks():
        with open(os.path.join(root, "stat"), "r", encoding="ascii") as stream:
            value = stream.read()
        return value[value.rfind(")") + 2:].split()[19]
    with open(os.path.join(proc_root, "sys/kernel/random/boot_id"), "r", encoding="ascii") as stream:
        boot = stream.read().strip()
    before = ticks()
    digest = hashlib.sha256()
    with open(os.path.join(root, "exe"), "rb") as stream:
        original = os.fstat(stream.fileno())
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    after = os.stat(os.path.join(root, "exe"))
    with open(os.path.join(proc_root, "sys/kernel/random/boot_id"), "r", encoding="ascii") as stream:
        final_boot = stream.read().strip()
    if before != ticks() or boot != final_boot or (original.st_dev, original.st_ino) != (after.st_dev, after.st_ino):
        raise RuntimeError("body I/O process identity changed during observation")
    return {"bootId": boot, "pid": int(pid), "startTicks": before, "executableSha256": digest.hexdigest()}


def nginx_processes(proc_root="/proc"):
    """Inventory all nginx masters/children twice. A journal-less worker never becomes an empty cohort."""
    def scan():
        result = []
        for name in sorted(os.listdir(proc_root)):
            if not name.isdecimal():
                continue
            root = os.path.join(proc_root, name)
            try:
                with open(os.path.join(root, 'comm'), encoding='ascii') as stream:
                    comm = stream.read().strip()
                with open(os.path.join(root, 'cmdline'), 'rb') as stream:
                    raw_command = stream.read(65536).replace(b'\0', b' ')
                if comm != 'nginx' and not raw_command.startswith(b'nginx:'):
                    continue
                command = raw_command.decode('ascii', 'strict')
                identity = process_identity(int(name), proc_root)
                with open(os.path.join(root, 'stat'), encoding='ascii') as stream:
                    value = stream.read()
                parts = value[value.rfind(')') + 2:].split()
                if parts[19] != identity['startTicks']:
                    raise RuntimeError('body I/O process changed during cohort scan')
                role = 'master' if 'master process' in command else 'worker' if 'worker process' in command else 'helper' if 'cache manager process' in command or 'cache loader process' in command else 'unknown'
                result.append(dict(identity, parentPid=int(parts[1]), role=role))
            except FileNotFoundError:
                raise RuntimeError('body I/O /proc changed during cohort scan')
        return result
    first = scan()
    second = scan()
    if first != second or not first or any(p['role'] == 'unknown' for p in first):
        raise RuntimeError('body I/O nginx process cohort incomplete')
    masters = {p['pid']: p for p in first if p['role'] == 'master'}
    if not masters or any(p['role'] != 'master' and p['parentPid'] not in masters for p in first):
        raise RuntimeError('body I/O nginx master/child relationship incomplete')
    return first


def calibrated_clock(writer, epoch, run=subprocess.run):
    """No chronyc/current synchronization proof means no clock observation, never an invented zero bound."""
    before = time.time_ns()
    probe = run(['chronyc', '-n', 'tracking'], stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=2, universal_newlines=True)
    if probe.returncode:
        raise RuntimeError('body I/O chronyc tracking unavailable')
    fields = {line.split(':', 1)[0].strip(): line.split(':', 1)[1].strip() for line in probe.stdout.splitlines() if ':' in line}
    def seconds(key):
        value = float(fields[key].split()[0])
        if not math.isfinite(value):
            raise ValueError('body I/O clock bound not finite')
        return abs(value)
    if fields.get('Leap status') != 'Normal' or not 1 <= int(fields['Stratum']) <= 15:
        raise RuntimeError('body I/O UTC clock is not synchronized')
    reference = datetime.strptime(fields['Ref time (UTC)'], '%a %b %d %H:%M:%S %Y').replace(tzinfo=timezone.utc).timestamp()
    after = time.time_ns()
    age = after / 1000000000 - reference
    if not 0 <= age <= 600 or after < before:
        raise RuntimeError('body I/O clock calibration expired or moved backwards')
    bound = seconds('System time') + seconds('Root delay') / 2 + seconds('Root dispersion') + age * seconds('Skew') / 1000000 + (after - before) / 1000000000
    error = max(1, math.ceil(bound * 1000))
    if error > 60000:
        raise RuntimeError('body I/O clock calibration bound exceeds protocol')
    mono = time.monotonic_ns()
    utc = time.time_ns() // 1000000
    return dict(writerId=writer, observedAt=utc, utcMs=utc, monoNs=str(mono), errorBoundMs=error, clockEpoch=epoch)


class BodyIoSpool:
    def __init__(self, database=DATABASE, journal_root=JOURNAL_ROOT, proc_root="/proc", now=None, clock=calibrated_clock):
        self.database, self.journal_root, self.proc_root = database, journal_root, proc_root
        self.now = now or (lambda: time.time_ns() // 1000000)
        self.clock = clock
        os.makedirs(os.path.dirname(database), mode=0o700, exist_ok=True)
        with self.connect() as db:
            db.executescript("""
            CREATE TABLE IF NOT EXISTS source_scope(assignment_id TEXT PRIMARY KEY,scope_json TEXT NOT NULL);
            CREATE TABLE IF NOT EXISTS source_retirement(intent_id TEXT PRIMARY KEY,command_json TEXT NOT NULL);
            CREATE TABLE IF NOT EXISTS source_file(name TEXT PRIMARY KEY,device TEXT NOT NULL,inode TEXT NOT NULL,offset INTEGER NOT NULL,writer_id TEXT NOT NULL,seq INTEGER NOT NULL,head TEXT NOT NULL);
            CREATE TABLE IF NOT EXISTS source_pending(singleton INTEGER PRIMARY KEY CHECK(singleton=1),payload_json TEXT NOT NULL,commit_json TEXT NOT NULL);
            CREATE TABLE IF NOT EXISTS source_observation(writer_id TEXT PRIMARY KEY,observation_json TEXT NOT NULL);
            CREATE TABLE IF NOT EXISTS source_observation_ack(writer_id TEXT PRIMARY KEY,digest TEXT NOT NULL);
            CREATE TABLE IF NOT EXISTS source_active(singleton INTEGER PRIMARY KEY CHECK(singleton=1),version TEXT NOT NULL,assignment_ids_json TEXT NOT NULL,config_digest TEXT NOT NULL);
            CREATE TABLE IF NOT EXISTS source_control(writer_id TEXT NOT NULL,seq INTEGER NOT NULL,type TEXT NOT NULL,row_json TEXT NOT NULL,PRIMARY KEY(writer_id,seq));
            CREATE TABLE IF NOT EXISTS source_evidence_ack(kind TEXT NOT NULL,identity TEXT NOT NULL,digest TEXT NOT NULL,PRIMARY KEY(kind,identity));
            CREATE TABLE IF NOT EXISTS source_cohort(singleton INTEGER PRIMARY KEY CHECK(singleton=1),fingerprint TEXT NOT NULL,payload_json TEXT NOT NULL);
            CREATE TABLE IF NOT EXISTS source_cohort_history(set_id TEXT PRIMARY KEY,payload_json TEXT NOT NULL);
            CREATE TABLE IF NOT EXISTS source_writer_cohort(writer_id TEXT PRIMARY KEY,set_id TEXT NOT NULL,set_digest TEXT NOT NULL);
            CREATE TABLE IF NOT EXISTS source_drain(intent_id TEXT PRIMARY KEY,candidate_json TEXT NOT NULL);
            CREATE TABLE IF NOT EXISTS source_health(singleton INTEGER PRIMARY KEY CHECK(singleton=1),observed_at INTEGER NOT NULL,reason TEXT NOT NULL);
            """)
        if os.name == 'posix':
            os.chmod(database, 0o600)

    @contextmanager
    def connect(self):
        db = sqlite3.connect(self.database, timeout=10)
        try:
            db.execute("PRAGMA journal_mode=WAL")
            db.execute("PRAGMA synchronous=FULL")
            with db:
                yield db
        finally:
            db.close()

    def remember_desired(self, desired):
        """Persist only the host identity projection, never certificates, private keys or full domain config."""
        with self.connect() as db:
            for domain in desired.get("domains") or []:
                source = domain.get("sourceMeasurement")
                if source is None:
                    continue
                if source.get("schemaVersion") != "1" or source.get("profileId") != PROFILE:
                    raise ValueError("body I/O assignment profile mismatch")
                for key in SCOPE_KEYS:
                    if not isinstance(source.get(key), str) or not TOKEN.fullmatch(source[key]):
                        raise ValueError("body I/O host assignment token invalid")
                if not isinstance(source.get("configDigest"), str) or not HEX.fullmatch(source["configDigest"]):
                    raise ValueError("body I/O config digest required")
                saved = {key: source[key] for key in SCOPE_KEYS + ("schemaVersion", "profileId", "configDigest")}
                value = canonical(saved)
                old = db.execute("SELECT scope_json FROM source_scope WHERE assignment_id=?", (source["assignmentId"],)).fetchone()
                if old and old[0] != value:
                    raise ValueError("body I/O assignment identity reused")
                db.execute("INSERT OR IGNORE INTO source_scope VALUES(?,?)", (source["assignmentId"], value))
            for command in desired.get("sourceRetirements") or []:
                intent = command.get("retirementIntentId")
                if not isinstance(intent, str) or not TOKEN.fullmatch(intent):
                    raise ValueError("body I/O retirement identity invalid")
                value = canonical(command)
                old = db.execute("SELECT command_json FROM source_retirement WHERE intent_id=?", (intent,)).fetchone()
                if old and old[0] != value:
                    raise ValueError("body I/O retirement snapshot changed")
                db.execute("INSERT OR IGNORE INTO source_retirement VALUES(?,?)", (intent, value))

    def active_config(self, version, http_directory):
        """Read the files actually selected by nginx -t, including preserved fallback files."""
        assignments, files = set(), []
        for name in sorted(os.listdir(http_directory)):
            if not name.endswith(".conf"):
                continue
            path = os.path.join(http_directory, name)
            with open(path, "rb") as stream:
                data = stream.read()
            files.append([name, hashlib.sha256(data).hexdigest()])
            for match in re.finditer(rb"(?m)^\s*kc_body_io_scope\s+([^;\n]+);\s*$", data):
                tokens = match.group(1).decode("ascii").split()
                if len(tokens) != 6 or any(not TOKEN.fullmatch(token) for token in tokens):
                    raise ValueError("body I/O actual config scope invalid")
                db_scope = None
                with self.connect() as db:
                    saved = db.execute('SELECT scope_json FROM source_scope WHERE assignment_id=?', (tokens[1],)).fetchone()
                    if saved:
                        db_scope = json.loads(saved[0])
                if db_scope is None or tokens != [db_scope[key] for key in SCOPE_KEYS]:
                    raise ValueError('body I/O actually loaded scope differs from host identity')
                assignments.add(tokens[1])
        with self.connect() as db:
            for assignment in assignments:
                if not db.execute("SELECT 1 FROM source_scope WHERE assignment_id=?", (assignment,)).fetchone():
                    raise ValueError("body I/O actual config has unknown host scope")
            db.execute("INSERT OR REPLACE INTO source_active VALUES(1,?,?,?)", (str(version), canonical(sorted(assignments)), hashlib.sha256(canonical(files).encode()).hexdigest()))

    def begin_apply(self):
        self.observe_live()
        with self.connect() as db:
            db.execute('DELETE FROM source_active')

    def _file(self, name):
        if not FILE.fullmatch(name):
            raise ValueError("body I/O journal name invalid")
        directory = os.stat(self.journal_root, follow_symlinks=False)
        if not stat.S_ISDIR(directory.st_mode) or os.path.islink(self.journal_root) or os.name == 'posix' and directory.st_mode & 0o022:
            raise ValueError("body I/O journal root is symlink or world writable")
        flags = os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0)
        fd = os.open(os.path.join(self.journal_root, name), flags)
        info = os.fstat(fd)
        if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or os.path.islink(os.path.join(self.journal_root,name)) or os.name == 'posix' and info.st_mode & 0o022:
            os.close(fd)
            raise ValueError("body I/O journal is not a private regular single-link file")
        return os.fdopen(fd, "rb"), info

    def _observe(self, db, row):
        writer = row["writerId"]
        old = db.execute("SELECT observation_json FROM source_observation WHERE writer_id=?", (writer,)).fetchone()
        observed = json.loads(old[0]) if old else None
        try:
            actual = process_identity(row["pid"], self.proc_root)
            alive = actual["bootId"] == row["bootId"] and actual["startTicks"] == row["startTicks"]
        except FileNotFoundError:
            alive = False
            actual = None
        if alive:
            if observed and (observed["executableSha256"] != actual["executableSha256"] or observed["observedGoneAt"] is not None):
                raise ValueError("body I/O writer identity was reused after terminal observation")
            if observed is None:
                observed = dict(actual, writerId=writer, observedAliveAt=self.now(), observedGoneAt=None)
        elif observed is not None and observed["observedGoneAt"] is None:
            observed["observedGoneAt"] = self.now()
        if observed is not None:
            db.execute("INSERT OR REPLACE INTO source_observation VALUES(?,?)", (writer, canonical(observed)))

    def observe_live(self):
        """Observe existing journals before a reload can retire workers; does not acknowledge any byte."""
        if not os.path.isdir(self.journal_root):
            return
        names = sorted(name for name in os.listdir(self.journal_root) if FILE.fullmatch(name))
        if len(names) > 4096:
            raise RuntimeError('body I/O journal inventory exceeds finite scan')
        with self.connect() as db:
            for name in names:
                with self._file(name)[0] as stream:
                    line = stream.readline(MAX_LINE + 1)
                if not line.endswith(b'\n'):
                    continue
                row = parse_record(line)
                match = FILE.fullmatch(name)
                expected = '%s:%s:%s:%s' % (row['bootId'], match[1], match[2], match[3])
                if row['writerId'] != expected or row['type'] != 'worker-start' or row['seq'] != '1' or row['prevHash'] != '0' * 64:
                    raise ValueError('body I/O live journal genesis mismatch')
                self._observe(db, row)

    @staticmethod
    def _evidence_id(kind, value):
        if kind == 'writerObservations' or kind == 'closedWriters':
            return value['writerId']
        if kind == 'drainCandidates':
            return value['retirementIntentId']
        if kind == 'workerCohorts':
            return value['cohortSetId'] + ':' + str(value['masterPid']) + ':' + value['masterStartTicks']
        return value['writerId'] + ':' + str(value['observedAt'])

    def _cohorts(self, db, eligible):
        active = db.execute('SELECT version,assignment_ids_json,config_digest FROM source_active WHERE singleton=1').fetchone()
        if active is None:
            return []
        start = self.now()
        processes = nginx_processes(self.proc_root)
        end = self.now()
        if end < start or end - start > 10000:
            raise RuntimeError('body I/O cohort scan exceeded real time bounds')
        observations = [json.loads(row[0]) for row in db.execute('SELECT observation_json FROM source_observation')]
        masters = sorted((p for p in processes if p['role'] == 'master'), key=lambda p:(p['pid'],int(p['startTicks'])))
        if len(masters) > 32:
            raise RuntimeError('body I/O too many actual nginx masters')
        inventory = [{'masterPid':p['pid'],'masterStartTicks':p['startTicks'],'masterExecutableSha256':p['executableSha256']} for p in masters]
        inventory_hash = hashlib.sha256(canonical(inventory).encode()).hexdigest()
        result, set_id = [], str(uuid.uuid4())
        for master in masters:
            writers = []
            for process in processes:
                if process['parentPid'] != master['pid'] or process['role'] != 'worker':
                    continue
                actual = [o for o in observations if o['writerId'] in eligible and o['observedGoneAt'] is None and all(o[k] == process[k] for k in ('bootId','pid','startTicks','executableSha256'))]
                if len(actual) != 1:
                    raise RuntimeError('body I/O live worker lacks unique observed journal identity')
                value = actual[0]
                writers.append({k:value[k] for k in ('writerId','pid','startTicks','executableSha256')})
            if not writers:
                raise RuntimeError('body I/O nginx master has no journal-associated worker cohort')
            result.append(dict(bootId=master['bootId'],observedAt=end,scanStartUtcMs=start,scanEndUtcMs=end,masterPid=master['pid'],masterStartTicks=master['startTicks'],masterExecutableSha256=master['executableSha256'],activeConfigVersion=active[0],activeConfigDigest=active[2],writers=sorted(writers,key=lambda w:w['writerId']),cohortSetId=set_id,masterCount=len(masters),masterInventorySha=inventory_hash))
        fingerprint = hashlib.sha256(canonical([processes,active[0],active[2],[c['writers'] for c in result]]).encode()).hexdigest()
        # This is a new complete double-/proc scan, even when its membership is unchanged.
        # Only retrying source_pending reuses an earlier scan's exact set ID and timestamp.
        db.execute('INSERT OR REPLACE INTO source_cohort VALUES(1,?,?)',(fingerprint,canonical(result)))
        db.execute('INSERT INTO source_cohort_history VALUES(?,?)',(set_id,canonical(result)))
        return result

    def _closed(self, db):
        result = []
        for name, device, inode, offset, writer, seq, head in db.execute('SELECT * FROM source_file ORDER BY writer_id'):
            terminal = db.execute("SELECT row_json FROM source_control WHERE writer_id=? AND seq=? AND type='worker-exit'",(writer,seq)).fetchone()
            if not terminal or not os.path.exists(os.path.join(self.journal_root,name+'.closed')):
                continue
            with self._file(name)[0] as stream:
                info = os.fstat(stream.fileno())
            if (str(info.st_dev),str(info.st_ino),info.st_size) != (device,inode,offset):
                raise ValueError('body I/O closed journal is not the exact acknowledged terminal file')
            path = os.path.join(self.journal_root,name+'.closed')
            fd = os.open(path,os.O_RDONLY|getattr(os,'O_NOFOLLOW',0))
            with os.fdopen(fd,'rb') as stream:
                info = os.fstat(stream.fileno())
                data = stream.read(2049)
            if os.path.islink(path) or not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or len(data)>2048 or os.name=='posix' and info.st_mode&0o022:
                raise ValueError('body I/O closed sidecar is not a private regular file')
            sidecar = json.loads(data.decode('ascii'),object_pairs_hook=unique_object)
            row = json.loads(terminal[0])
            expected = dict(writerId=writer,finalSeq=str(seq),finalHash=head,scopeCount=row['scopeCount'],scopeInventorySha=row['scopeInventorySha'])
            if sidecar != expected or data != canonical(sidecar).encode('ascii') or int(row['flushedThroughSeq']) != seq-1 or row['flushedThroughHash'] != row['prevHash']:
                raise ValueError('body I/O sidecar/terminal fsync chain mismatch')
            result.append(sidecar)
        return result

    def _acknowledged_cohort_set(self, db, set_id, expected_digest=None):
        saved = db.execute('SELECT payload_json FROM source_cohort_history WHERE set_id=?',(set_id,)).fetchone()
        if not saved:
            return None
        digest = hashlib.sha256(saved[0].encode()).hexdigest()
        if expected_digest is not None and digest != expected_digest:
            return None
        values = json.loads(saved[0])
        if not isinstance(values,list) or not 1<=len(values)<=32:
            return None
        first = values[0]
        if first.get('masterCount') != len(values):
            return None
        masters, writers = [], set()
        for value in values:
            if value.get('cohortSetId') != set_id or any(value.get(k)!=first.get(k) for k in ('masterCount','masterInventorySha','observedAt','bootId')):
                return None
            own_digest = hashlib.sha256(canonical(value).encode()).hexdigest()
            if db.execute("SELECT digest FROM source_evidence_ack WHERE kind='workerCohorts' AND identity=?",(self._evidence_id('workerCohorts',value),)).fetchone() != (own_digest,):
                return None
            masters.append({k:value[k] for k in ('masterPid','masterStartTicks','masterExecutableSha256')})
            for writer in value['writers']:
                if writer['writerId'] in writers:
                    return None
                writers.add(writer['writerId'])
        masters.sort(key=lambda m:(m['masterPid'],int(m['masterStartTicks'])))
        if len({(m['masterPid'],m['masterStartTicks']) for m in masters})!=len(masters) or hashlib.sha256(canonical(masters).encode()).hexdigest()!=first['masterInventorySha']:
            return None
        return digest, writers

    def _writer_cohort_acknowledged(self, db, writer):
        saved = db.execute('SELECT set_id,set_digest FROM source_writer_cohort WHERE writer_id=?',(writer,)).fetchone()
        complete = self._acknowledged_cohort_set(db,*saved) if saved else None
        return complete is not None and writer in complete[1]

    def _persist_cohort_links(self, db, payload):
        for set_id in sorted({c['cohortSetId'] for c in payload.get('workerCohorts',[])}):
            complete = self._acknowledged_cohort_set(db,set_id)
            if complete is None:
                raise ValueError('body I/O complete cohort set lacks exact acknowledgements')
            digest, writers = complete
            for writer in sorted(writers):
                old = db.execute('SELECT set_id FROM source_writer_cohort WHERE writer_id=?',(writer,)).fetchone()
                if old:
                    if not self._writer_cohort_acknowledged(db,writer):
                        raise ValueError('body I/O immutable writer cohort reference conflicts')
                else:
                    db.execute('INSERT INTO source_writer_cohort VALUES(?,?,?)',(writer,set_id,digest))

    def _drains(self, db, cohorts, closed):
        if not cohorts:
            return []
        active = db.execute('SELECT version,assignment_ids_json,config_digest FROM source_active WHERE singleton=1').fetchone()
        loaded = set(json.loads(active[1])); closed_by = {c['writerId']:c for c in closed}
        result = []
        for intent, raw in db.execute('SELECT * FROM source_retirement ORDER BY intent_id'):
            frozen = db.execute('SELECT candidate_json FROM source_drain WHERE intent_id=?',(intent,)).fetchone()
            if frozen:
                result.append(json.loads(frozen[0]));continue
            command = json.loads(raw)
            if command.get('stopState') == 'NODE_IDENTITY_MISSING' or not DECIMAL.fullmatch(str(command.get('stopConfigVersion',''))) or int(command['stopConfigVersion'])<1 or int(active[0])<int(command['stopConfigVersion']):
                continue
            ids = {str(row['assignment_id']) for row in command.get('assignments',[])}
            if not ids or ids & loaded:
                continue
            control_rows = db.execute('SELECT row_json FROM source_control ORDER BY writer_id,seq LIMIT 100001').fetchall()
            if len(control_rows) > 100000:
                raise RuntimeError('body I/O control inventory exceeds finite drain scan')
            controls = [json.loads(r[0]) for r in control_rows]
            # A new /proc identity alone cannot prove which scopes its configuration loaded.
            # Its complete producer inventory must already have a durable host ACK, even
            # when nginx's managed .conf files no longer contain the retired assignment.
            current_complete = True
            for current in (w['writerId'] for c in cohorts for w in c['writers']):
                own = [row for row in controls if row['writerId']==current]
                ready = [row for row in own if row['type']=='worker-ready']
                opened = [{key:row[key] for key in SCOPE_KEYS} for row in own if row['type']=='scope-open']
                if len(ready)!=1 or len(opened)!=ready[0]['scopeCount'] or len({row['assignmentId'] for row in opened})!=len(opened) or hashlib.sha256(canonical(sorted(opened,key=lambda row:row['assignmentId'])).encode()).hexdigest()!=ready[0]['scopeInventorySha'] or any(row['assignmentId'] in ids for row in opened) or any(row['type'] in ('worker-exit','source-gap','clock-discontinuity') for row in own):
                    current_complete = False
                    break
            if not current_complete:
                continue
            writers = {row['writerId'] for row in controls if row['type']=='scope-open' and row['assignmentId'] in ids}
            if not writers or any(not any(row['type']=='scope-open' and row['assignmentId']==assignment for row in controls) for assignment in ids):
                continue
            heads = []
            for writer in sorted(writers):
                observation = db.execute('SELECT observation_json FROM source_observation WHERE writer_id=?',(writer,)).fetchone()
                observed = json.loads(observation[0]) if observation else None
                terminal = closed_by.get(writer)
                if not observed or observed['observedGoneAt'] is None or not terminal or any(row['writerId']==writer and row['type'] in ('source-gap','clock-discontinuity') for row in controls):
                    break
                if any(any(w['writerId']==writer for w in cohort['writers']) for cohort in cohorts):
                    break
                own = [row for row in controls if row['writerId']==writer]
                opened = [{key:row[key] for key in SCOPE_KEYS} for row in own if row['type']=='scope-open']
                if len(opened)!=terminal['scopeCount'] or len({row['assignmentId'] for row in opened})!=len(opened) or hashlib.sha256(canonical(sorted(opened,key=lambda row:row['assignmentId'])).encode()).hexdigest()!=terminal['scopeInventorySha'] or {row['assignmentId'] for row in own if row['type']=='scope-close'}!={row['assignmentId'] for row in opened} or not any(row['type']=='worker-ready' for row in own):
                    break
                if not any(identity.startswith(writer+':') for (identity,) in db.execute("SELECT identity FROM source_evidence_ack WHERE kind='clockObservations'")):
                    break
                if not self._writer_cohort_acknowledged(db,writer):
                    break
                heads.append(dict(writerId=writer,terminalSeq=terminal['finalSeq'],terminalHash=terminal['finalHash'],fsyncSeq=terminal['finalSeq'],fsyncHash=terminal['finalHash']))
            else:
                candidate = dict(retirementIntentId=intent,generationId=command['generationId'],assignmentSetDigest=command['assignmentSetDigest'],stopConfigVersion=str(command['stopConfigVersion']),activeConfigVersion=active[0],activeConfigDigest=active[2],excludedAssignmentIds=sorted(ids),writerHeads=heads,observedAt=self.now())
                db.execute('INSERT INTO source_drain VALUES(?,?)',(intent,canonical(candidate)))
                result.append(candidate)
        return result

    def _evidence(self, db, eligible, seen):
        result = dict(clockObservations=[],workerCohorts=[],closedWriters=[],drainCandidates=[])
        try:
            cohorts = self._cohorts(db,eligible)
            result['workerCohorts'] = cohorts
        except (OSError,ValueError,RuntimeError) as error:
            cohorts = []
            db.execute('INSERT OR REPLACE INTO source_health VALUES(1,?,?)',(self.now(),str(error)[:400]))
        closed = self._closed(db)
        result['closedWriters'] = closed
        result['drainCandidates'] = self._drains(db,cohorts,closed)
        clock_sample = None
        clock_failed = False
        for writer in sorted(eligible)[:32]:
            observation = db.execute('SELECT observation_json FROM source_observation WHERE writer_id=?',(writer,)).fetchone()
            if not observation or json.loads(observation[0])['observedGoneAt'] is not None:
                continue
            row = seen.get(writer)
            if not row or not row.get('clockEpoch'):
                saved = db.execute('SELECT row_json FROM source_control WHERE writer_id=? ORDER BY seq DESC LIMIT 1',(writer,)).fetchone()
                row = json.loads(saved[0]) if saved else None
            if row and row.get('clockEpoch'):
                try:
                    if clock_failed:
                        continue
                    if clock_sample is None:
                        clock_sample = self.clock(writer,row['clockEpoch'])
                    result['clockObservations'].append(dict(clock_sample,writerId=writer,clockEpoch=row['clockEpoch']))
                except (OSError,ValueError,RuntimeError,subprocess.SubprocessError,KeyError):
                    clock_failed = True
                    db.execute('INSERT OR REPLACE INTO source_health VALUES(1,?,?)',(self.now(),'UTC_CALIBRATION_PENDING'))
        for kind in result:
            if kind == 'clockObservations':
                continue
            result[kind] = [v for v in result[kind] if db.execute('SELECT digest FROM source_evidence_ack WHERE kind=? AND identity=?',(kind,self._evidence_id(kind,v))).fetchone() != (hashlib.sha256(canonical(v).encode()).hexdigest(),)]
        result['closedWriters'] = result['closedWriters'][:64]
        result['drainCandidates'] = result['drainCandidates'][:32]
        return result

    def prepare(self):
        with self.connect() as db:
            db.execute("BEGIN IMMEDIATE")
            pending = db.execute("SELECT payload_json FROM source_pending WHERE singleton=1").fetchone()
            if pending:
                return json.loads(pending[0])
            if not os.path.exists(self.journal_root):
                return None
            records, commits, seen_writers, controls, size = [], [], {}, [], 0
            for name in sorted(os.listdir(self.journal_root)):
                match = FILE.fullmatch(name)
                if not match:
                    continue
                with self._file(name)[0] as stream:
                    info = os.fstat(stream.fileno())
                    saved = db.execute("SELECT device,inode,offset,writer_id,seq,head FROM source_file WHERE name=?", (name,)).fetchone()
                    offset, writer, seq, head = (saved[2], saved[3], saved[4], saved[5]) if saved else (0, None, 0, "0" * 64)
                    if saved and (saved[0] != str(info.st_dev) or saved[1] != str(info.st_ino) or info.st_size < offset):
                        raise ValueError("body I/O journal replaced or truncated; cursor retained")
                    stream.seek(offset)
                    while len(records) < MAX_RECORDS:
                        before = stream.tell()
                        line = stream.readline(MAX_LINE + 1)
                        if not line:
                            break
                        if not line.endswith(b"\n") and len(line) <= MAX_LINE:
                            break # A live partial append is not loss and is not an acknowledged frame.
                        row = parse_record(line)
                        expected = "%s:%s:%s:%s" % (row.get("bootId"), match.group(1), match.group(2), match.group(3))
                        if row.get("writerId") != expected or str(row.get("pid")) != match.group(1) or row.get("startTicks") != match.group(2):
                            raise ValueError("body I/O filename/process identity mismatch")
                        if int(row["seq"]) != seq + 1 or row["prevHash"] != head or writer is not None and row["writerId"] != writer:
                            raise ValueError("body I/O journal gap or chain changed; cursor retained")
                        if seq == 0 and row.get("type") != "worker-start":
                            raise ValueError("body I/O writer has no genesis record")
                        assignment = row.get("assignmentId")
                        if assignment:
                            scope = db.execute("SELECT scope_json FROM source_scope WHERE assignment_id=?", (assignment,)).fetchone()
                            if not scope or any(json.loads(scope[0])[key] != row.get(key) for key in SCOPE_KEYS):
                                raise ValueError("body I/O producer scope is not an immutable host assignment")
                        if records and size + len(line) > MAX_BATCH - 131072:
                            stream.seek(before)
                            break
                        records.append(row);size += len(line)
                        if row['type'] in ('worker-start','scope-open','worker-ready','scope-close','worker-exit','source-gap','clock-discontinuity'):
                            controls.append(row)
                        writer, seq, head, offset = row["writerId"], int(row["seq"]), row["hash"], stream.tell()
                        seen_writers[writer] = row
                    if writer is not None and (not saved or offset != saved[2]):
                        commits.append([name, str(info.st_dev), str(info.st_ino), offset, writer, seq, head])
                    if len(records) >= MAX_RECORDS or size >= MAX_BATCH - 131072:
                        break
            observations = [json.loads(row[0]) for row in db.execute("SELECT observation_json FROM source_observation ORDER BY writer_id")]
            # A writer may exit without producing another byte. Recheck remembered identities; EOF itself proves nothing.
            for observed in observations:
                seen_writers.setdefault(observed["writerId"], observed)
            for observed in seen_writers.values():
                self._observe(db, observed)
            observations = []
            eligible = {row[0] for row in db.execute('SELECT DISTINCT writer_id FROM source_file')} | {entry[4] for entry in commits}
            for stored in db.execute("SELECT o.writer_id,o.observation_json,a.digest FROM source_observation o LEFT JOIN source_observation_ack a ON a.writer_id=o.writer_id ORDER BY o.writer_id"):
                if stored[0] in eligible and hashlib.sha256(stored[1].encode()).hexdigest() != stored[2]:
                    observations.append(json.loads(stored[1]))
                if len(observations) >= 64:
                    break
            payload = {"schemaVersion": "1", "profileId": PROFILE, "batchId": str(uuid.uuid4()), "records": records, "writerObservations": observations}
            known_observation = {row[0] for row in db.execute('SELECT writer_id FROM source_observation_ack')} | {o['writerId'] for o in observations}
            evidence = self._evidence(db, eligible & known_observation, seen_writers)
            for kind, values in evidence.items():
                if values:
                    payload[kind] = values
            if not records and not observations and not any(evidence.values()):
                return None
            if len(canonical(payload).encode("utf-8")) > MAX_BATCH:
                raise ValueError("body I/O batch/observation limit; cursors retained")
            changes = {"files": commits, "observations": [[o["writerId"], hashlib.sha256(canonical(o).encode()).hexdigest()] for o in observations], 'controls': controls, 'evidence': [[kind, self._evidence_id(kind, value), hashlib.sha256(canonical(value).encode()).hexdigest()] for kind, values in evidence.items() for value in values]}
            db.execute("INSERT INTO source_pending VALUES(1,?,?)", (canonical(payload), canonical(changes)))
            return payload

    def acknowledge(self, acknowledgement):
        with self.connect() as db:
            db.execute("BEGIN IMMEDIATE")
            row = db.execute("SELECT payload_json,commit_json FROM source_pending WHERE singleton=1").fetchone()
            if not row:
                raise ValueError("body I/O no pending batch")
            payload, changes = json.loads(row[0]), json.loads(row[1])
            commits = changes["files"]
            if not isinstance(acknowledgement, dict) or set(acknowledgement) != {'batchId','stored','writers'} or acknowledgement.get("batchId") != payload["batchId"] or acknowledgement.get("stored") is not True:
                raise ValueError("body I/O durable acknowledgement identity missing; cursors retained")
            heads = acknowledgement.get("writers")
            if not isinstance(heads, list) or any(not isinstance(head,dict) or set(head) != {'writerId','seq','hash'} or not isinstance(head['seq'],str) or not DECIMAL.fullmatch(head['seq']) or not isinstance(head['hash'],str) or not HEX.fullmatch(head['hash']) for head in heads) or len({head.get("writerId") for head in heads}) != len(heads):
                raise ValueError("body I/O ambiguous acknowledgement heads")
            expected = {entry[4]: (str(entry[5]), entry[6]) for entry in commits}
            received = {entry.get("writerId"): (str(entry.get("seq")), entry.get("hash")) for entry in heads}
            if received != expected:
                raise ValueError("body I/O acknowledgement did not bind exact writer heads; cursors retained")
            for entry in commits:
                db.execute("INSERT OR REPLACE INTO source_file VALUES(?,?,?,?,?,?,?)", entry)
            for entry in changes["observations"]:
                db.execute("INSERT OR REPLACE INTO source_observation_ack VALUES(?,?)", entry)
            for record in changes.get('controls', []):
                db.execute('INSERT OR IGNORE INTO source_control VALUES(?,?,?,?)', (record['writerId'],int(record['seq']),record['type'],canonical(record)))
            for entry in changes.get('evidence', []):
                db.execute('INSERT OR REPLACE INTO source_evidence_ack VALUES(?,?,?)', entry)
            self._persist_cohort_links(db,payload)
            db.execute("DELETE FROM source_pending WHERE singleton=1")

    def report(self, config, api_request):
        self.observe_live()
        payload = self.prepare()
        if payload is None:
            return
        acknowledgement = api_request(config, "POST", "/api/self-hosted/agent/body-io", payload)
        self.acknowledge(acknowledgement)


def start_reporter(config, api_request, spool=None, interval=1.0):
    """Independent single-flight collector thread. Network failure retains exact pending packet and all journals."""
    spool = spool or BodyIoSpool()
    stop = threading.Event()
    def work():
        last_error = 0
        while not stop.is_set():
            started = time.monotonic()
            try:
                spool.report(config, api_request)
            except Exception as error:
                with spool.connect() as db:
                    db.execute('INSERT OR REPLACE INTO source_health VALUES(1,?,?)',(spool.now(),type(error).__name__+': '+str(error)[:350]))
                if time.monotonic()-last_error>=60:
                    print('body I/O evidence remains pending: '+type(error).__name__,file=sys.stderr,flush=True)
                    last_error=time.monotonic()
            stop.wait(max(0.05,interval-(time.monotonic()-started)))
    thread = threading.Thread(target=work,name='kuocai-body-io-spool',daemon=True)
    thread.start()
    return stop,thread


if __name__ == '__main__' and sys.argv[1:] == ['--version']:
    print(VERSION)
