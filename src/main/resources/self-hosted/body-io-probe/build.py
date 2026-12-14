#!/usr/bin/env python3
"""Offline build from the bundled pinned official tarball. Never installs or starts nginx."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import subprocess
import sys
import tarfile

ROOT=Path(__file__).resolve().parent
def canonical(value):return json.dumps(value,sort_keys=True,separators=(',',':'),ensure_ascii=True).encode()
def source_manifest():
    names=['nginx-source-lock.json','patch-inputs.json','patch_nginx.py','nginx-1.28.0-body-io.patch','build-profile.json','protocol-v1.json','build.py']
    names+=sorted(p.relative_to(ROOT).as_posix() for p in (ROOT/'module').iterdir() if p.is_file())
    return {'profile':'nginx-body-io-producer-source-v1','inputs':{name:hashlib.sha256((ROOT/name).read_bytes()).hexdigest() for name in names}}
def main():
    parser=argparse.ArgumentParser();parser.add_argument('--output',type=Path,required=True);parser.add_argument('--source-proof-only',action='store_true');args=parser.parse_args()
    output=args.output.resolve()
    if output.exists():raise SystemExit('output must be a NEW directory; immutable prior output retained')
    output.mkdir(parents=True)
    manifest=source_manifest();build_sha=hashlib.sha256(canonical(manifest)).hexdigest();(output/'producer-source-manifest.json').write_bytes(canonical(manifest)+b'\n')
    (output/'producerBuildSha.txt').write_text(build_sha+'\n')
    archive=ROOT/'vendor/nginx-1.28.0.tar.gz';lock=json.loads((ROOT/'nginx-source-lock.json').read_text())
    if hashlib.sha256(archive.read_bytes()).hexdigest()!=lock['sha256']:raise SystemExit('official source tar SHA mismatch')
    with tarfile.open(archive) as source:source.extractall(output,filter='data')
    source=output/'nginx-1.28.0'
    with (output/'patch.log').open('w') as log:subprocess.run([sys.executable,str(ROOT/'patch_nginx.py'),'--source',str(source),'--apply'],check=True,stdout=log,stderr=subprocess.STDOUT)
    module=output/'module';shutil.copytree(ROOT/'module',module)
    (module/'kc_producer_build.h').write_text('#ifndef KC_PRODUCER_BUILD_H\n#define KC_PRODUCER_BUILD_H\n#define KC_BODY_IO_BUILD_SHA "'+build_sha+'"\n#endif\n',encoding='ascii',newline='\n')
    if args.source_proof_only:
        (output/'result.json').write_text(json.dumps({'sourcePatch':'APPLIED_TO_NEW_PRISTINE_EXTRACTION','producerBuildSha':build_sha,'linuxBuild':'NOT_RUN','nginxRuntime':'NOT_RUN'},indent=2)+'\n');print(build_sha);return
    if platform.system()!='Linux' or platform.machine() not in ('x86_64','amd64'):raise SystemExit('actual supported Linux x86_64 build host required; source proof preserved, nginx build NOT_RUN')
    profile=json.loads((ROOT/'build-profile.json').read_text());cc=os.environ.get('CC','cc')
    if any(c.isspace() for c in str(output)):raise SystemExit('Linux make build output requires a path without whitespace')
    command=['./configure','--prefix='+str(output/'runtime'),'--build=kc-body-io-v1:'+build_sha,'--add-module='+str(module),'--with-cc-opt=-Wno-misleading-indentation']+profile['configure']
    with (output/'build.log').open('wb') as log:
        for cmd in [[cc,'--version'],['openssl','version','-a'],command,['make','-j2']]:subprocess.run(cmd,cwd=source,check=True,stdout=log,stderr=subprocess.STDOUT)
    executable=source/'objs/nginx';binary=hashlib.sha256(executable.read_bytes()).hexdigest()
    with (output/'linked-libraries.txt').open('wb') as log:subprocess.run(['ldd',str(executable)],check=True,stdout=log,stderr=subprocess.STDOUT)
    record={'producerBuildSha':build_sha,'producerBinarySha':binary,'nginxVersion':'1.28.0','configure':command,'host':platform.platform(),'linuxBuild':'SUCCEEDED','nginxRuntime':'NOT_RUN','installed':False,'started':False}
    (output/'result.json').write_text(json.dumps(record,indent=2)+'\n');print(json.dumps(record))
if __name__=='__main__':main()
