#!/usr/bin/env python3
"""Extract the actual C serializer into a Windows BCrypt-hashed protocol fixture.

Only serialization/hash bytes are exercised. All I/O/process/timing values are
explicit author fixtures and cannot grant source verification or finality.
"""
import argparse
import hashlib
import json
from pathlib import Path

ROOT=Path(__file__).resolve().parents[1]
def c_string(value):
    return '"'+''.join('\\'+c if c in '\\"' else c if 32<=ord(c)<127 else '\\%03o'%ord(c) for c in value)+'"'
def main():
    parser=argparse.ArgumentParser();parser.add_argument('--output',type=Path,required=True);parser.add_argument('--producer-build-sha',required=True);args=parser.parse_args()
    if len(args.producer_build_sha)!=64 or any(c not in '0123456789abcdef' for c in args.producer_build_sha):raise SystemExit('exact source build SHA required')
    source=(ROOT/'module/ngx_http_kc_body_io_module.c').read_text();begin=source.index('static int kc_append(');end=source.index('static int kc_write_all(',begin);functions=source[begin:end]
    spec=json.loads((ROOT/'protocol-v1.json').read_text());keys=sorted(spec['record']['required']);defaults=[]
    for key in keys:
        rule=spec['record']['properties'][key];value=rule.get('default','');raw=rule['type']!='string';value=json.dumps(value,separators=(',',':')) if raw else value
        defaults.append('{'+c_string(key)+','+c_string(value)+','+str(int(raw))+'}')
    unit='''#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <bcrypt.h>
#include <stdio.h>
#include <string.h>
#include <stdlib.h>
#include <stdint.h>
#define KC_LINE 16384
#define KC_ZERO "0000000000000000000000000000000000000000000000000000000000000000"
typedef struct {const char *key,*value;unsigned raw;} kc_pair;
'''+functions+'\nstatic kc_pair defaults[]={'+','.join(defaults)+'};\n#define PRODUCER_SHA '+c_string(args.producer_build_sha)+r'''
static kc_pair pairs[56];static char values[56][513],previous[65]=KC_ZERO,inventory[65];
static unsigned sequence;static FILE *journal;
static const char *writer="fixture-boot:4242:123456:0123456789abcdef0123456789abcdef";
static const char *request_id="fixture-main";static int is_main=1;
static void fail(const char *why){fprintf(stderr,"fixture failure: %s\n",why);exit(1);}
static void hash_bytes(const char *bytes,size_t n,char out[65]){
    BCRYPT_ALG_HANDLE alg=NULL;BCRYPT_HASH_HANDLE hash=NULL;DWORD length=0,read=0;PUCHAR object;unsigned char digest[32];unsigned i;
    if(n>0xffffffffUL||BCryptOpenAlgorithmProvider(&alg,BCRYPT_SHA256_ALGORITHM,NULL,0)<0||BCryptGetProperty(alg,BCRYPT_OBJECT_LENGTH,(PUCHAR)&length,sizeof(length),&read,0)<0)fail("SHA setup");
    object=(PUCHAR)malloc(length);if(!object)fail("SHA allocation");
    if(BCryptCreateHash(alg,&hash,object,length,NULL,0,0)<0||BCryptHashData(hash,(PUCHAR)bytes,(ULONG)n,0)<0||BCryptFinishHash(hash,digest,sizeof(digest),0)<0)fail("SHA digest");
    for(i=0;i<32;i++)sprintf(out+i*2,"%02x",digest[i]);out[64]=0;
    BCryptDestroyHash(hash);BCryptCloseAlgorithmProvider(alg,0);free(object);
}
static void set(const char *key,const char *value){size_t i;for(i=0;i<56;i++)if(!strcmp(pairs[i].key,key)){if(strlen(value)>512)fail("value too long");strcpy(values[i],value);pairs[i].value=values[i];return;}fail("unknown key");}
static void number(const char *key,uint64_t n){char value[32];sprintf(value,"%llu",(unsigned long long)n);set(key,value);}
static void scope(void){set("assignmentId","fixture-assignment");set("configRevision","1");set("generationId","fixture-generation");set("hostEpoch","fixture-host");set("nodeId","1");set("streamId","fixture-stream");}
static void row(const char *kind,int scoped,int request){
    size_t i,n;char bytes[KC_LINE],hash[65];sequence++;
    for(i=0;i<56;i++){pairs[i]=defaults[i];strcpy(values[i],defaults[i].value);pairs[i].value=values[i];}
    set("type",kind);set("schemaVersion","1");set("profileId","self-hosted-body-io-v1");set("cacheAttribution","main-request-class");set("cacheClass","PENDING");set("attemptCacheClass","PENDING");
    set("writerId",writer);set("bootId","fixture-boot");number("pid",4242);set("startTicks","123456");set("producerBuildSha",PRODUCER_SHA);set("scopeInventorySha",inventory);number("scopeCount",1);
    set("prevHash",previous);number("seq",sequence);number("utcMs",1700000000000ULL+sequence);number("utcNs",(1700000000000ULL+sequence)*1000000ULL+321);number("monoNs",1000000000ULL+sequence*1000000ULL);set("clockEpoch","fixture-clock:0");set("clockErrorNs","100");
    number("coverageFromUtcMs",1700000000001ULL);number("coverageFromMonoNs",1001000000ULL);number("coverageToUtcMs",1700000000000ULL+sequence);number("coverageToMonoNs",1000000000ULL+sequence*1000000ULL);
    if(scoped)scope();
    if(request){set("requestId",request_id);set("mainRequestId","fixture-main");set("isMain",is_main?"true":"false");}
    if(!strcmp(kind,"attempt-start")||!strcmp(kind,"attempt-end")||(!strcmp(kind,"body-event")&&sequence==6)){set("attemptId","fixture-attempt-1");set("peer","192.0.2.1:80");set("peerRole","origin");set("attemptCacheClass","MISS");}
    if(!strcmp(kind,"body-event")){if(sequence==6){set("direction","origin");set("ioKind","recv");set("acceptedBytes","123");set("originBytes","123");}else{set("direction","edge");set("ioKind","ssl_write");set("acceptedBytes","300");set("edgeBytes","300");set("originBytes","123");}}
    if(is_main&&(!strcmp(kind,"cache-classified")||!strcmp(kind,"request-end"))){set("cacheClass","HIT");set("cacheFinal","true");set("edgeBytes","300");set("originBytes","123");number("originalLogUtcMs",1700000000008ULL);number("terminalObservedUtcMs",1700000000009ULL);number("terminalObservedUtcNs",1700000000009000321ULL);number("terminalObservedMonoNs",1009000000ULL);set("terminalClockEpoch","fixture-clock:0");set("terminalClockErrorNs","100");number("terminalStatus",200);}
    if(!strcmp(kind,"source-gap")){set("peerRole","UNKNOWN");set("peer","192.0.2.5:80");set("reason","unmatched-relay-peer");}
    if(!strcmp(kind,"checkpoint")||!strcmp(kind,"scope-close")||!strcmp(kind,"worker-exit")){number("flushedThroughSeq",sequence-1);set("flushedThroughHash",previous);}
    if(!strcmp(kind,"checkpoint"))set("reason","C serializer \"quote\" / literal \\ backslash");
    if(kc_json(pairs,56,bytes,&n,1))fail("canonical excluding hash");hash_bytes(bytes,n,hash);set("hash",hash);
    if(kc_json(pairs,56,bytes,&n,0)||fwrite(bytes,1,n,journal)!=n||fputc('\n',journal)==EOF)fail("journal output");strcpy(previous,hash);
}
int main(int argc,char **argv){
    char bytes[KC_LINE],array[KC_LINE],path[4096],final_sequence[32];size_t n;FILE *closed;
    kc_pair scoped[]={{"assignmentId","fixture-assignment",0},{"configRevision","1",0},{"generationId","fixture-generation",0},{"hostEpoch","fixture-host",0},{"nodeId","1",0},{"streamId","fixture-stream",0}};
    kc_pair sidecar[]={{"finalHash",previous,0},{"finalSeq",final_sequence,0},{"scopeCount","1",1},{"scopeInventorySha",inventory,0},{"writerId",NULL,0}};
    if((argc!=2&&argc!=3)||strlen(argv[1])>4000||(argc==3&&strcmp(argv[2],"child")&&strcmp(argv[2],"unknown")))fail("output journal argument and optional child/unknown mode");
    if(kc_json(scoped,6,bytes,&n,0)||n+2>=sizeof(array))fail("scope canonical");array[0]='[';memcpy(array+1,bytes,n);array[n+1]=']';hash_bytes(array,n+2,inventory);
    if(fopen_s(&journal,argv[1],"wb"))fail("open journal");
    row("worker-start",0,0);row("scope-open",1,0);row("worker-ready",0,0);row("request-start",1,1);row("attempt-start",1,1);row("body-event",1,1);row("attempt-end",1,1);row("body-event",1,1);
    if(argc==3&&!strcmp(argv[2],"child")){request_id="fixture-child";is_main=0;row("request-start",1,1);row("request-end",1,1);request_id="fixture-main";is_main=1;}
    if(argc==3&&!strcmp(argv[2],"unknown"))row("source-gap",1,1);
    row("cache-classified",1,1);row("request-end",1,1);row("checkpoint",0,0);row("scope-close",1,0);row("worker-exit",0,0);
    if(fclose(journal))fail("close journal");sprintf(final_sequence,"%u",sequence);sidecar[4].value=writer;
    if(kc_json(sidecar,5,bytes,&n,0))fail("sidecar canonical");sprintf(path,"%s.closed",argv[1]);if(fopen_s(&closed,path,"wb")||fwrite(bytes,1,n,closed)!=n||fclose(closed))fail("sidecar output");
    printf("actual extracted C serializer fixture: %u rows; simulated observations; no Linux/source trust\n",sequence);return 0;
}
'''
    args.output.mkdir(parents=True,exist_ok=False);(args.output/'journal-fixture.c').write_text(unit,encoding='ascii',newline='\n')
    record={'scope':'actual extracted C serializer + Windows BCrypt SHA256, fixture lifecycle only','moduleSha256':hashlib.sha256((ROOT/'module/ngx_http_kc_body_io_module.c').read_bytes()).hexdigest(),'exactFunctionBytesSha256':hashlib.sha256(functions.encode()).hexdigest(),'protocolSha256':hashlib.sha256((ROOT/'protocol-v1.json').read_bytes()).hexdigest(),'producerBuildSha':args.producer_build_sha,'linuxNginxBuild':'NOT_RUN','liveProcessAttestation':'NOT_RUN','sourceVerification':'NOT_GRANTED'}
    (args.output/'extraction.json').write_text(json.dumps(record,indent=2)+'\n');print(json.dumps(record))
if __name__=='__main__':main()
