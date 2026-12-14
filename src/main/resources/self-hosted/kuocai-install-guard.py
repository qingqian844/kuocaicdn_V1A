"""Node half of the pinned Kuocai installer protocol.

Invoked only over the already verified deployment channel. Accepts no command,
path or executable name from the wire. There is a single fixed package manifest.
A durable intent and a per-boot lock survive a lost channel. No time-based unlock.
"""
import fcntl
import hashlib
import json
import os
import re
import signal
import stat
import subprocess
import sys
import time
from pathlib import Path

LOCK = Path('/run/kuocai-edge-install.lock')
STATE = Path('/var/lib/kuocai-edge-install')
INTENT = STATE / 'active'
RECEIPT = STATE / 'installed.json'
SERVICE = 'kuocai-edge-agent.service'
CONFIG = Path('/etc/kuocai-edge/agent.json')
UNIT = Path('/etc/systemd/system') / SERVICE
PROGRAM = Path('/opt/kuocai-edge/agent.py')
COMPANION = PROGRAM.parent / 'kuocai-body-io-agent.py'
TARGETS = [PROGRAM, COMPANION, CONFIG, UNIT]
FILES = ['kuocai-edge-agent.py', 'kuocai-body-io-agent.py', 'kuocai-edge-agent.json',
         SERVICE, 'install.sh', 'guard.py']
VERSION = '1.7.0'
ZERO = '0' * 64
CG = Path('/sys/fs/cgroup')
ENV = dict(PATH='/usr/sbin:/usr/bin:/sbin:/bin', LANG='C.UTF-8', LC_ALL='C.UTF-8',
           DEBIAN_FRONTEND='noninteractive', HOME='/root')
STAGE = Path(__file__).absolute().parent
NONCE = STAGE.name[6:]
os.umask(0o077)

def must(ok):
    if not ok:
        raise RuntimeError('unverified target state')

def hex64(value):
    return isinstance(value, str) and re.fullmatch('[a-f0-9]{64}', value) is not None

def digest(value):
    if isinstance(value, str):
        value = value.encode()
    return hashlib.sha256(value).hexdigest()

def exists(path):
    return os.path.lexists(path)

def owner(path, directory=False, mode=None):
    st = path.lstat()
    must(path.resolve(strict=True) == path and st.st_uid == 0 and
         (stat.S_ISDIR(st.st_mode) if directory else stat.S_ISREG(st.st_mode) and st.st_nlink == 1))
    must(not (st.st_mode & 0o022))
    if mode is not None:
        must(stat.S_IMODE(st.st_mode) == mode)
    return '%d:%d' % (st.st_dev, st.st_ino)

def read(path, mode=None):
    owner(path, mode=mode)
    must(0 < path.stat().st_size <= 524288)
    return path.read_bytes()

def encode(value):
    return (json.dumps(value, sort_keys=True, separators=(',', ':')) + '\n').encode()

def sync(folder):
    fd = os.open(str(folder), os.O_DIRECTORY | os.O_RDONLY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)

def create(path, data):
    with path.open('xb') as fp:
        fp.write(data)
        fp.flush()
        os.fsync(fp.fileno())
    sync(path.parent)

def replace(path, data):
    temp = path.parent / ('.kuocai-' + NONCE)
    create(temp, data)
    os.replace(temp, path)
    sync(path.parent)

def call(args, timeout=12, capture=False):
    p = subprocess.run(args, cwd='/', stdin=subprocess.DEVNULL, check=True, env=ENV, timeout=timeout,
                       stdout=subprocess.PIPE if capture else subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    return p.stdout.strip() if capture else None

def boot():
    val = Path('/proc/sys/kernel/random/boot_id').read_text().strip().replace('-', '')
    must(re.fullmatch('[a-f0-9]{32}', val))
    return val

def machine():
    value = Path('/etc/machine-id').read_text().strip()
    must(re.fullmatch('[a-f0-9]{32}', value) and value != '0' * 32)
    return digest(value)

def request(count):
    # A silent client must not keep a process forever. Expiry never removes the durable intent.
    signal.alarm(180)
    try:
        line = sys.stdin.buffer.readline(2049)
    finally:
        signal.alarm(0)
    must(0 < len(line) <= 2048 and line.endswith(b'\n'))
    fields = line[:-1].decode('ascii').split(' ')
    must(len(fields) == count and all(re.fullmatch('[A-Za-z0-9_-]{1,80}', x) for x in fields))
    return fields

def emit(*values):
    print(' '.join(values), flush=True)

def check_lock(record):
    must(record['boot'] == boot() and record['machine'] == machine())
    must(record['lock'] == owner(LOCK, True, 0o700) and record['stage'] == owner(STAGE, True, 0o700))
    must(record['owner'] == digest(read(LOCK / 'owner', 0o600)))
    must(record['persistent'] == owner(STATE, True, 0o700))
    must(record['active'] == owner(INTENT, True, 0o700))
    must(read(INTENT / 'intent.json', 0o600) == encode(record))

def config_fields(raw):
    v = json.loads(raw)
    must(set(v) == {'nodeId', 'controlPlane', 'token', 'pollIntervalSeconds'} and v['pollIntervalSeconds'] == 30)
    must(isinstance(v['nodeId'], int) and 0 < v['nodeId'] < 2**63 and
         re.fullmatch(r'https://[a-z0-9.-]+(?::[0-9]{1,5})?', v['controlPlane']) and
         re.fullmatch('[A-Za-z0-9_-]{48}', v['token']))
    return v

def active(record, expected):
    must(digest(read(PROGRAM, 0o700)) == record['files'][0])
    must(digest(read(COMPANION, 0o700)) == record['files'][1])
    must(digest(read(UNIT, 0o644)) == record['files'][3])
    cfg = config_fields(read(CONFIG, 0o600))
    must(digest(cfg['token']) == expected and str(cfg['nodeId']) == record['node']
         and cfg['controlPlane'] == record['control'])
    for name in ('nginx.service', SERVICE):
        call(['/usr/bin/systemctl', 'is-active', '--quiet', name])
        call(['/usr/bin/systemctl', 'is-enabled', '--quiet', name])
    call(['/usr/sbin/nginx', '-t'])
    for path in (PROGRAM, COMPANION):
        must(call(['/usr/bin/python3', str(path), '--version'], capture=True) == VERSION.encode())

def vacant():
    # No shared Nginx, old unit, pre-existing release, legacy lock, cache or previous receipt.
    names = ['/opt/kuocai-edge', '/etc/kuocai-edge', '/etc/nginx', '/var/lib/kuocai-edge',
             '/var/cache/kuocai-cdn', '/usr/sbin/nginx', '/var/log/nginx']
    if any(exists(Path(n)) for n in names) or exists(RECEIPT) or exists(UNIT):
        return False
    for unit in ('nginx.service', SERVICE):
        if call(['/usr/bin/systemctl', 'show', '--property=LoadState', '--value', unit], capture=True) != b'not-found':
            return False
    return True

def staged(record):
    for name, value in zip(FILES, record['files']):
        must(digest(read(STAGE / name, 0o600)) == value)
    raw = read(STAGE / FILES[2], 0o600)
    config = config_fields(raw)
    must(str(config['nodeId']) == record['node'] and digest(config['token']) == record['new'])
    must(record['control'] == config['controlPlane'] and record['old'] != record['new'])
    return raw

def supported():
    must(os.geteuid() == 0 and Path('/proc/1/comm').read_text().strip() == 'systemd')
    must(CG.joinpath('cgroup.controllers').is_file() and sys.version_info >= (3, 9))
    version = call(['/usr/bin/systemctl', '--version'], capture=True).split()
    must(version[0] == b'systemd' and int(version[1]) >= 250)
    must(Path('/usr/bin/apt-get').is_file())
    must(not call(['/usr/bin/dpkg', '--audit'],timeout=15,capture=True))
    for folder in (Path('/run'), Path('/var/lib'), Path('/etc'), Path('/opt'), Path('/etc/systemd/system')):
        owner(folder, True)

def installation(record, binding):
    return dict(binding=binding, node=record['node'], control=record['control'], revision=record['revision'],
                machine=record['machine'], endpoint=record['endpoint'], version=VERSION)

def inspect_target(record):
    supported()
    staged(record)
    if record['old'] == ZERO:
        must(vacant())
    else:
        must(json.loads(read(RECEIPT, 0o600)) == installation(record, record['previous']))
        for directory in (PROGRAM.parent, CONFIG.parent):
            owner(directory, True, 0o700)
        active(record, record['old'])

def applied(version):
    # Cross-check the control plane's locked desired/applied version with the live target.
    must(re.fullmatch('[1-9][0-9]{0,18}', version))
    root = CONFIG.parent / 'releases'
    owner(root, True, 0o700)
    selected = None
    for name, kind in [('kuocai-edge', 'http'), ('kuocai-edge-stream', 'stream')]:
        link = Path('/etc/nginx') / name
        if kind == 'stream' and not exists(link):
            continue
        must(link.is_symlink())
        target = link.resolve(strict=True)
        must(target.name == kind and target.parent.parent == root)
        must(re.fullmatch(version + r'(?:\.[0-9a-f]{24})?', target.parent.name))
        owner(target.parent, True, 0o700)
        owner(target, True, 0o700)
        if selected is not None:
            must(selected == target.parent)
        selected = target.parent

def services_ready(record, state):
    if state == 'INSTALLED':
        active(record, record['new'])
        must(digest(read(CONFIG, 0o600)) == record['files'][2])
    elif state == 'RESTORED':
        must(record['old'] != ZERO)
        active(record, record['old'])
        must(read(CONFIG, 0o600) == read(INTENT / 'previous.json', 0o600))
    else:
        must(state == 'UNCHANGED' and record['old'] == ZERO and vacant())

def worker(action):
    record = json.loads(read(INTENT / 'intent.json', 0o600))
    check_lock(record)
    must(action == 'apply' or action == 'restore' and record['old'] != ZERO)
    name = 'kuocai-install-' + NONCE + '-' + action + '.service'
    relative = '/system.slice/' + name
    group = CG / relative[1:]
    invocation = os.environ.get('INVOCATION_ID', '')
    must(re.fullmatch('[a-f0-9]{32}', invocation))
    must(Path('/proc/self/cgroup').read_text().strip() == '0::' + relative)
    must(str(os.getpid()) in (group/'cgroup.procs').read_text().split())
    evidence = dict(binding=record['binding'], boot=record['boot'], invocation=invocation,
                    unit=name, group=relative, inode=group.stat().st_ino, action=action)
    create(INTENT/(action+'.start'), encode(evidence))
    outcome = 'INSTALLED'
    if action == 'restore':
        must(digest(config_fields(read(CONFIG, 0o600))['token']) == record['new'])
        previous = read(INTENT / 'previous.json', 0o600)
        must(digest(config_fields(previous)['token']) == record['old'])
        replace(CONFIG, previous)
        call(['/usr/bin/systemctl', 'restart', SERVICE], timeout=60)
        outcome = 'RESTORED'
    elif record['old'] == ZERO:
        inspect_target(record)
        # A failed package transaction can leave partial OS changes even if no program is visible.
        # Only a pre-start refusal qualifies as UNCHANGED.
        try:
            call(['/usr/bin/apt-get', 'update', '-y'], timeout=95)
            call(['/usr/bin/apt-get', '-s', 'install', '-y', 'python3', 'nginx', 'ca-certificates', 'curl'], timeout=25)
        except subprocess.CalledProcessError:
            must(vacant() and not call(['/usr/bin/dpkg', '--audit'],timeout=15,capture=True))
            outcome = 'UNCHANGED'
        if outcome == 'INSTALLED':
            call(['/bin/bash', str(STAGE/'install.sh')], timeout=650)
    else:
        inspect_target(record)
        previous = read(CONFIG, 0o600)
        must(previous == read(INTENT / 'previous.json', 0o600))
        fresh = staged(record)
        try:
            # The exact same package never rewrites executables, Nginx, caches or releases.
            replace(CONFIG, fresh)
            call(['/usr/bin/systemctl', 'restart', SERVICE], timeout=60)
            active(record, record['new'])
        except (OSError, RuntimeError, subprocess.CalledProcessError):
            must(read(CONFIG, 0o600) in (fresh, previous))
            replace(CONFIG, previous)
            call(['/usr/bin/systemctl', 'restart', SERVICE], timeout=60)
            outcome = 'RESTORED'
    check_lock(record)
    services_ready(record, outcome)
    create(INTENT/(action+'.end'), encode(dict(evidence, outcome=outcome)))

def empty_group(evidence):
    group = CG / evidence['group'][1:]
    if group.exists():
        must(group.stat().st_ino == evidence['inode'])
        must('populated 0' in (group/'cgroup.events').read_text().splitlines())
        must(not (group/'cgroup.procs').read_text().strip())
    loaded = call(['/usr/bin/systemctl', 'show', '--property=LoadState', '--value', evidence['unit']], capture=True)
    must(loaded == b'not-found')

def launch(record, action):
    check_lock(record)
    name = 'kuocai-install-' + NONCE + '-' + action + '.service'
    args = ['/usr/bin/systemd-run', '--quiet', '--wait', '--pipe', '--collect', '--unit=' + name,
            '--slice=system.slice', '-p', 'Type=exec', '-p', 'ExitType=cgroup', '-p', 'UMask=0077',
            '-p', 'KillMode=control-group', '-p', 'RuntimeMaxSec=810', '-p', 'TimeoutStopSec=20',
            '-p', 'PrivateTmp=yes', '-p', 'NoNewPrivileges=yes', '/usr/bin/python3', '-I', '-B',
            str(STAGE/'guard.py'), action]
    call(args, timeout=845)
    check_lock(record)
    began = json.loads(read(INTENT/(action+'.start'), 0o600))
    ended = json.loads(read(INTENT/(action+'.end'), 0o600))
    state = ended.pop('outcome')
    must(began == ended and began['binding'] == record['binding'] and began['boot'] == boot())
    must(began['unit'] == name and began['group'] == '/system.slice/' + name and began['action'] == action)
    must(re.fullmatch('[a-f0-9]{32}', began['invocation']) and began['inode'] > 0)
    # --wait plus ExitType=cgroup prevents an early main-process exit from releasing anything.
    for _ in range(20):
        try:
            empty_group(began)
            break
        except FileNotFoundError:
            time.sleep(0.05)
        except RuntimeError:
            time.sleep(0.1)
    empty_group(began)
    services_ready(record, state)
    return began, state

def clear_directory(folder, allowed):
    owner(folder, True, 0o700)
    names = {p.name for p in folder.iterdir()}
    must(names <= set(allowed))
    for n in names:
        owner(folder/n)
    for n in names:
        (folder/n).unlink()
    folder.rmdir()

def unlock(stamp, record=None):
    must(owner(LOCK, True, 0o700) == stamp[0] and owner(STAGE, True, 0o700) == stamp[1])
    must(digest(read(LOCK/'owner', 0o600)) == stamp[2])
    if record is not None:
        check_lock(record)
        clear_directory(INTENT, ['intent.json', 'previous.json', 'apply.start', 'apply.end',
                                 'restore.start', 'restore.end'])
        sync(STATE)
    clear_directory(STAGE, FILES)
    clear_directory(LOCK, ['owner'])

def control():
    # The parent shell has already validated the coordinator digest and private staging directory.
    must(STAGE.parent == LOCK and re.fullmatch('[a-f0-9]{32}', NONCE))
    stamp = (owner(LOCK, True, 0o700), owner(STAGE, True, 0o700), digest(read(LOCK/'owner', 0o600)))
    must(re.fullmatch(str(os.getpid()) + ':[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}', read(LOCK/'owner').decode()))
    fields = request(14)
    op, node, operation, endpoint, revision, old, new, previous = fields[:8]
    files = fields[8:]
    must(op == 'PREPARE' and re.fullmatch('[1-9][0-9]{0,18}', node) and all(hex64(s) for s in fields[2:]))
    must((old == ZERO) == (previous == ZERO))
    binding = digest(' '.join([NONCE] + fields[1:]))
    peer = os.environ.get('SSH_CONNECTION', '')
    must(len(peer.split()) == 4)
    config = config_fields(read(STAGE/FILES[2], 0o600))
    record = dict(binding=binding, node=node, operation=operation, endpoint=endpoint, revision=revision,
                  old=old, new=new, previous=previous, files=files, lock=stamp[0], stage=stamp[1], owner=stamp[2],
                  machine=machine(), boot=boot(), peer=digest(peer+' '+NONCE), control=config['controlPlane'])
    try:
        supported()
        if not exists(STATE):
            STATE.mkdir(mode=0o700)
            sync(STATE.parent)
        record['persistent'] = owner(STATE, True, 0o700)
        # Open the stable directory itself. A live holder cannot be replaced by deleting a lock file.
        fd = os.open(str(STATE), os.O_DIRECTORY | os.O_RDONLY | os.O_NOFOLLOW)
        fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        must(os.fstat(fd).st_ino == STATE.stat().st_ino)
        if exists(INTENT):
            # An earlier lost operation must be reconciled separately.
            emit('HOLD', binding)
            return
        inspect_target(record)
    except (OSError, RuntimeError, subprocess.SubprocessError, ValueError):
        # Nothing from this operation was activated and no database claim has been made.
        unlock(stamp)
        emit('REFUSED', binding)
        return
    INTENT.mkdir(mode=0o700)
    sync(STATE)
    record['active'] = owner(INTENT, True, 0o700)
    create(INTENT/'intent.json', encode(record))
    if old != ZERO:
        create(INTENT/'previous.json', read(CONFIG, 0o600))
    check_lock(record)
    identity = [binding, record['boot'], record['machine'], record['peer'], digest(encode(record))]
    emit('PREPARED', *identity)
    decision = request(2)
    if decision == ['CANCEL', binding]:
        unlock(stamp, record)
        emit('CANCELLED', binding)
        return
    must(decision == ['COMMIT', binding])
    ended = []
    action = 'apply'
    while True:
        proof, outcome = launch(record, action)
        ended.append(proof)
        terminal = identity + [proof['invocation'], digest(encode(ended)), outcome]
        emit('JOB', *terminal)
        decision = request(3)
        if decision == ['RESTORE', binding, '0']:
            must(action == 'apply' and outcome == 'INSTALLED' and old != ZERO)
            action = 'restore'
            continue
        must(decision[0] == 'VERIFY' and hex64(decision[1]))
        challenge = decision[1]
        break
    # Once the challenge starts, no more install or rollback commands can be accepted.
    check_lock(record)
    if outcome == 'UNCHANGED':
        must(decision[2] == '0')
    else:
        applied(decision[2])
    for operation_record in ended:
        empty_group(operation_record)
    services_ready(record, outcome)
    must(os.fstat(fd).st_ino == STATE.stat().st_ino)
    fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
    check_lock(record)
    emit('FINAL', *terminal, challenge, decision[2])
    must(request(2) == ['RELEASE', challenge])
    check_lock(record)
    if outcome in ('INSTALLED', 'RESTORED'):
        # A verified rollback is also a new generation. An old browser confirmation cannot be reused.
        replace(RECEIPT, encode(installation(record, record['binding'])))
    unlock(stamp, record)
    emit('RELEASED', binding, challenge)

if __name__ == '__main__':
    if sys.argv[1:] in (['apply'], ['restore']):
        worker(sys.argv[1])
    elif len(sys.argv) == 1:
        control()
    else:
        raise SystemExit(2)
