#!/usr/bin/env python3
"""Offline, non-overwriting import of a stopped Kuocai relay 0.3.0 into K3.0.1.
No network, activation, product license or market association is supplied here.
"""
from pathlib import Path
import argparse, os, json, hashlib, hmac, sqlite3, stat, re, tempfile, shutil, sys, uuid
from contextlib import closing

def require(test):
    if not test:
        raise ValueError('input validation failed')

def private(p,folder=False):
    st=p.lstat()
    require((stat.S_ISDIR(st.st_mode) if folder else stat.S_ISREG(st.st_mode) and st.st_nlink==1)
            and not st.st_mode&0o077 and st.st_uid==os.getuid() and p.resolve()==p)

def load(p):
    private(p)
    require(p.stat().st_size<=1024*1024)
    return json.loads(p.read_bytes())

def migrate(old,dest,site):
    os.umask(0o077)
    old=old.absolute()
    dest=dest.absolute()
    private(old,True)
    require(dest.parent.is_dir() and dest.parent.resolve()==dest.parent and not os.path.lexists(dest)
            and old!=dest and old not in dest.parents and sqlite3.sqlite_version_info>=(3,37))
    config=load(old/'relay.json')
    revision=load(old/'revision.json')
    require(revision['version']=='0.3.0' and revision['scope']==config['mode']=='simulation' and config['site']==site
            and re.fullmatch(r'[a-z0-9.-]{1,253}',site))
    profile=revision['host']
    profiles={'open-k3':'open-source','open-r14':'open-source','professional':'professional',
              'channel':'channel','channel-professional':'professional'}
    require(profile==config['profile'] and profiles[profile]==config['edition'])
    master=config['master']
    require(isinstance(master,str) and re.fullmatch('[a-zA-Z0-9_-]{43}',master))
    targets=config['targets']
    require(isinstance(targets,list) and len(targets)<=64)
    for t in targets:
        require(isinstance(t,dict) and set(t)=={'base','scope','protocol','id'} and isinstance(t['base'],str)
                and re.fullmatch(r'https://[A-Za-z0-9.-]+(?::[0-9]+)?(?:/[\w.~-]+)*',t['base'])
                and re.fullmatch(r'[a-zA-Z][a-zA-Z0-9_-]{0,39}',t['id'])
                and t['protocol'] in ('openai','anthropic','mj') and t['scope'] in ('relay','direct')
                and (profile!='channel' or t['scope']=='relay'))
    source=old/'usage.sqlite'
    private(source)
    for ext in ('-wal','-shm','-journal'):
        side=Path(str(source)+ext)
        if os.path.lexists(side):private(side)
    staging=Path(tempfile.mkdtemp(prefix='.relay-import-',dir=dest.parent))
    try:
        output=staging/'usage.sqlite'
        # A stopped WAL-mode database may require writable sidecar files when opened.
        # Work on a private copy; never ask SQLite to create a file in the old instance.
        shadow=staging/'snapshot.sqlite'
        def signature(path):
            st=path.lstat()
            return st.st_dev,st.st_ino,st.st_size,st.st_mtime_ns,st.st_ctime_ns
        names=('', '-wal', '-journal')
        def stamp():
            return {ext:signature(Path(str(source)+ext)) for ext in names if os.path.lexists(str(source)+ext)}
        initial=stamp()
        for suffix in initial:
            shutil.copyfile(str(source)+suffix,str(shadow)+suffix,follow_symlinks=False)
        require(initial==stamp())
        with closing(sqlite3.connect(shadow,timeout=2)) as src, closing(sqlite3.connect(output)) as dst:
            src.execute('PRAGMA trusted_schema=OFF')
            src.execute('PRAGMA query_only=ON')
            require(src.execute('PRAGMA quick_check').fetchall()==[('ok',)])
            row=src.execute('SELECT site,masterTag,schemaVer FROM identity WHERE slot=1').fetchone()
            require(row and row[0]==site and row[2]==1)
            expected=hmac.new(master.encode(),('site:'+site).encode(),hashlib.sha256).hexdigest()
            require(hmac.compare_digest(row[1],expected))
            require(not src.execute("SELECT 1 FROM sqlite_master WHERE name='managed_targets'").fetchone())
            require(not src.execute("SELECT 1 FROM runs WHERE status='held' LIMIT 1").fetchone())
            src.backup(dst)
            dst.execute('PRAGMA trusted_schema=OFF')
            dst.execute('PRAGMA journal_mode=DELETE')
            dst.execute('CREATE TABLE managed_targets(id TEXT PRIMARY KEY, protocol TEXT NOT NULL, scope TEXT NOT NULL, base TEXT NOT NULL, UNIQUE(protocol,base)) STRICT')
            dst.executemany('INSERT INTO managed_targets VALUES(:id,:protocol,:scope,:base)',targets)
            require(not dst.execute("""SELECT 1 FROM channels AS c LEFT JOIN managed_targets AS t ON c.target=t.id
              WHERE t.id IS NULL OR c.binding<>t.protocol||'|'||t.scope||'|'||t.base LIMIT 1""").fetchone())
            dst.commit()
            require(dst.execute('PRAGMA integrity_check').fetchall()==[('ok',)] and not dst.execute('PRAGMA foreign_key_check').fetchone())
            counts={k:dst.execute('SELECT COUNT(*) FROM '+k).fetchone()[0] for k in ('channels','runs','tokens','managed_targets')}
        require(initial==stamp())
        for suffix in ('','-wal','-shm','-journal'):
            Path(str(shadow)+suffix).unlink(missing_ok=True)
        (staging/'master.key').write_text(master,encoding='ascii')
        private(staging/'master.key');private(output)
        # Remain inactive until the ordinary market binding and installation checks pass.
        (staging/'state.properties').write_text('schema=1\nversion=K3.0.1\nprofile='+('open-source' if profile.startswith('open-') else profile)+'\nsite='+site+
            '\nstate=NOT_INSTALLED\nrevision='+str(uuid.uuid4())+'\n',encoding='ascii')
        require(not os.path.lexists(dest))
        staging.rename(dest)
        return counts
    finally:
        if staging.exists():shutil.rmtree(staging)

if __name__=='__main__':
    parser=argparse.ArgumentParser(description='停机后复制旧版数据至尚不存在的新版私有目录')
    parser.add_argument('old',type=Path)
    parser.add_argument('destination',type=Path)
    parser.add_argument('--site',required=True)
    args=parser.parse_args()
    try:
        result=migrate(args.old,args.destination,args.site)
        print('已复制旧账本，原目录保留。请在新版后台关联站点并一键安装。')
        print(json.dumps(result,sort_keys=True))
    except Exception:
        sys.exit('未完成导入。请确认已停止旧服务且无待结算任务，目录归属及权限正确，版本、站点、上游配置与账本一致，目标不存在，SQLite 不低于 3.37。')
