"""Prepare the optional, redistributable Linux x86_64 engine entirely offline."""
import hashlib, gzip, tarfile, sys, os
from pathlib import Path
ARCHIVE='node-v24.24.0-linux-x64.tar.xz'
PIN='e18f625c59096773a08eabc889e41a9b44a265478ca3ad36441b66f8216dde17'
TOP=ARCHIVE[:-7]+'/'
def prepare(archive,dest):
    if hashlib.sha256(archive.read_bytes()).hexdigest()!=PIN:
        raise ValueError('Node archive digest mismatch')
    dest.mkdir(exist_ok=True,parents=True)
    with tarfile.open(archive,'r|xz') as src:
        members={}
        for i in src:
            if i.name in {TOP+'bin/node',TOP+'LICENSE'}:
                assert i.isfile() and i.size<200000000
                members[i.name]=src.extractfile(i).read()
    data=members[TOP+'bin/node']
    assert data[:4]==b'\x7fELF' and data[18:20]==b'>\0'
    digest=hashlib.sha256(data).hexdigest()
    (dest/'node-linux-x64.sha256').write_text(digest+'\n')
    (dest/'LICENSE-node.txt').write_bytes(members[TOP+'LICENSE'])
    with (dest/'node-linux-x64.gz').open('wb') as f:
        with gzip.GzipFile(fileobj=f,filename='',mode='wb',mtime=0,compresslevel=6) as gz:
            gz.write(data)
    print('Linux x64',len(data),digest)
if __name__=='__main__':
    prepare(Path(sys.argv[1]),Path(sys.argv[2]) if len(sys.argv)>2 else Path(__file__).resolve().parents[1]/'src/main/resources/kuocai-relay-runtime')
