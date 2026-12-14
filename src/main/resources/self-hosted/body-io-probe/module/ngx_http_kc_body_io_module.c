/* Candidate instrumentation for the pinned nginx source. See protocol-v1.json and README.md. */
#include <ngx_config.h>
#include <ngx_core.h>
#include <ngx_http.h>
#include <openssl/evp.h>
#include <openssl/rand.h>
#include <sys/stat.h>
#include <sys/uio.h>
#include <fcntl.h>
#include <unistd.h>
#include <time.h>
#include <inttypes.h>
#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include "kc_body_io.h"
#include "kc_http1_parser.h"
#include "kc_io_spans.h"
#include "kc_producer_build.h"

#ifndef KC_BODY_IO_BUILD_SHA
#define KC_BODY_IO_BUILD_SHA "UNPINNED"
#endif
#define KC_TOKEN 129
#define KC_LINE 16384
#define KC_ZERO "0000000000000000000000000000000000000000000000000000000000000000"

typedef struct {
    char generation[KC_TOKEN], assignment[KC_TOKEN], stream[KC_TOKEN];
    char epoch[KC_TOKEN], revision[KC_TOKEN], node[KC_TOKEN];
    ngx_array_t *cache_peers;
    unsigned configured, peer_role;
} kc_scope;
typedef struct { ngx_str_t directory; ngx_array_t scopes; } kc_main;
typedef struct {
    uint64_t mono, utc, utc_ns, error, epoch;
    unsigned discontinuity;
} kc_time;
typedef struct kc_request kc_request;
struct kc_request {
    kc_scope *scope;
    kc_request *main;
    char id[65], main_id[65], h2_id[24], cache[24];
    kc_time terminal_time;
    char terminal_clock_epoch[196];
    uint64_t refs, edge, origin, cache_peer, attempts, original_log_utc;
    unsigned main_request, closed, terminal, cache_final, original_log_seen, original_log_conflict;
};
typedef kc_io_span kc_span;
typedef kc_io_queue kc_tls;
typedef struct {
    kc_request *request;
    kc_http1_parser parser;
    char id[65], peer[256], role[16], slice[128], cache[24];
    kc_time observed;
    const char *kind;
} kc_origin;
typedef struct {
    const char *type, *direction, *kind, *reason;
    kc_scope *scope;
    kc_request *request;
    kc_origin *origin;
    uint64_t bytes;
} kc_record;
typedef struct { const char *key, *value; unsigned raw; } kc_pair;

static ngx_int_t kc_postconfiguration(ngx_conf_t *cf);
static void *kc_create_main(ngx_conf_t *cf);
static void *kc_create_loc(ngx_conf_t *cf);
static char *kc_merge_loc(ngx_conf_t *cf,void *parent,void *child);
static char *kc_set_scope(ngx_conf_t *cf,ngx_command_t *cmd,void *conf);
static char *kc_set_peer(ngx_conf_t *cf,ngx_command_t *cmd,void *conf);
static char *kc_set_role(ngx_conf_t *cf,ngx_command_t *cmd,void *conf);
static ngx_int_t kc_init_process(ngx_cycle_t *cycle);
static void kc_exit_process(ngx_cycle_t *cycle);
static ngx_int_t kc_request_start(ngx_http_request_t *r);
static ngx_int_t kc_request_log(ngx_http_request_t *r);
static kc_request *kc_context(ngx_http_request_t *r);
static void kc_release(kc_request *ctx);
static void kc_emit(kc_record *record,kc_time *when);
static kc_time kc_now(void);

static ngx_command_t kc_commands[] = {
    { ngx_string("kc_body_io_journal"),NGX_HTTP_MAIN_CONF|NGX_CONF_TAKE1,
      ngx_conf_set_str_slot,NGX_HTTP_MAIN_CONF_OFFSET,offsetof(kc_main,directory),NULL },
    { ngx_string("kc_body_io_scope"),NGX_HTTP_SRV_CONF|NGX_HTTP_LOC_CONF|NGX_CONF_TAKE6,
      kc_set_scope,NGX_HTTP_LOC_CONF_OFFSET,0,NULL },
    { ngx_string("kc_body_io_cache_peer"),NGX_HTTP_SRV_CONF|NGX_HTTP_LOC_CONF|NGX_CONF_TAKE1,
      kc_set_peer,NGX_HTTP_LOC_CONF_OFFSET,0,NULL },
    { ngx_string("kc_body_io_peer_role"),NGX_HTTP_SRV_CONF|NGX_HTTP_LOC_CONF|NGX_CONF_TAKE1,
      kc_set_role,NGX_HTTP_LOC_CONF_OFFSET,0,NULL }, ngx_null_command
};
static ngx_http_module_t kc_module_context = {
    NULL,kc_postconfiguration,kc_create_main,NULL,NULL,NULL,kc_create_loc,kc_merge_loc
};
ngx_module_t ngx_http_kc_body_io_module = {
    NGX_MODULE_V1,&kc_module_context,kc_commands,NGX_HTTP_MODULE,
    NULL,NULL,kc_init_process,NULL,NULL,kc_exit_process,NULL,NGX_MODULE_V1_PADDING
};

static int kc_fd=-1,kc_directory_fd=-1,kc_failed;
static uint64_t kc_sequence,kc_flushed_sequence,kc_clock_epoch,kc_request_sequence,kc_refs,kc_origin_refs,kc_span_refs;
static int64_t kc_offset;
static unsigned kc_clock_initialized;
static char kc_writer[160],kc_boot[64],kc_start[32],kc_filename[256],kc_previous[65]=KC_ZERO;
static char kc_inventory[65]=KC_ZERO;
static char kc_flushed_hash[65]=KC_ZERO;
static uint64_t kc_scope_count;
static kc_time kc_coverage_start;
static kc_main *kc_configuration;
static ngx_event_t kc_checkpoint_event;
static ngx_log_t *kc_log;

static void kc_failure(void) {
    if(!kc_failed)ngx_log_error(NGX_LOG_CRIT,kc_log,ngx_errno,
        "body I/O journal failed; source coverage is incomplete");
    kc_failed=1;
}
static int kc_hash(const unsigned char *bytes,size_t n,char out[65]) {
    unsigned char digest[EVP_MAX_MD_SIZE];unsigned len=0;size_t i;
    static const char hex[]="0123456789abcdef";
    if(!EVP_Digest(bytes,n,digest,&len,EVP_sha256(),NULL)||len!=32)return -1;
    for(i=0;i<32;i++){out[i*2]=hex[digest[i]>>4];out[i*2+1]=hex[digest[i]&15];}out[64]=0;return 0;
}
static int kc_append(char *out,size_t *n,const char *data,size_t length) {
    if(*n+length>=KC_LINE)return -1;memcpy(out+*n,data,length);*n+=length;return 0;
}
static int kc_quote(char *out,size_t *n,const char *text) {
    const unsigned char *p=(const unsigned char *)text;char escape[7];
    if(kc_append(out,n,"\"",1))return -1;
    for(;*p;p++){
        if(*p=='"'||*p=='\\'){escape[0]='\\';escape[1]=(char)*p;if(kc_append(out,n,escape,2))return -1;}
        else if(*p=='\b'||*p=='\f'||*p=='\n'||*p=='\r'||*p=='\t'){escape[0]='\\';escape[1]=*p=='\b'?'b':*p=='\f'?'f':*p=='\n'?'n':*p=='\r'?'r':'t';if(kc_append(out,n,escape,2))return -1;}
        else if(*p<32||*p>=127){snprintf(escape,sizeof(escape),"\\u%04x",(unsigned)*p);if(kc_append(out,n,escape,6))return -1;}
        else if(kc_append(out,n,(const char *)p,1))return -1;
    }
    return kc_append(out,n,"\"",1);
}
static int kc_json(kc_pair *pairs,size_t count,char out[KC_LINE],size_t *length,int omit_hash) {
    size_t i,n=0;int first=1;
    if(kc_append(out,&n,"{",1))return -1;
    for(i=0;i<count;i++){
        if(omit_hash&&!strcmp(pairs[i].key,"hash"))continue;
        if(!first&&kc_append(out,&n,",",1))return -1;first=0;
        if(kc_quote(out,&n,pairs[i].key)||kc_append(out,&n,":",1))return -1;
        if(pairs[i].raw){if(kc_append(out,&n,pairs[i].value,strlen(pairs[i].value)))return -1;}
        else if(kc_quote(out,&n,pairs[i].value))return -1;
    }
    if(kc_append(out,&n,"}",1))return -1;out[n]=0;*length=n;return 0;
}
static int kc_write_all(int fd,const char *data,size_t n) {
    ssize_t written;while(n){written=write(fd,data,n);if(written<0&&errno==EINTR)continue;if(written<=0)return -1;data+=written;n-=(size_t)written;}return 0;
}
static int kc_sync(void) {if(kc_failed||kc_fd<0)return -1;if(fdatasync(kc_fd)){kc_failure();return -1;}kc_flushed_sequence=kc_sequence;memcpy(kc_flushed_hash,kc_previous,65);return 0;}
static kc_time kc_now(void) {
    struct timespec a,b,m;kc_time t;uint64_t an,bn;int64_t offset,difference;
    memset(&t,0,sizeof(t));
    if(clock_gettime(CLOCK_REALTIME,&a)||clock_gettime(CLOCK_MONOTONIC,&m)||clock_gettime(CLOCK_REALTIME,&b)){kc_failure();return t;}
    an=(uint64_t)a.tv_sec*1000000000+(uint64_t)a.tv_nsec;bn=(uint64_t)b.tv_sec*1000000000+(uint64_t)b.tv_nsec;
    t.mono=(uint64_t)m.tv_sec*1000000000+(uint64_t)m.tv_nsec;
    t.utc_ns=an/2+bn/2+(an%2+bn%2)/2;t.utc=t.utc_ns/1000000;t.error=bn>=an?(bn-an+1)/2:UINT64_MAX;
    offset=(int64_t)(an/2+bn/2+(an%2+bn%2)/2)-(int64_t)t.mono;
    difference=offset-kc_offset;
    if(kc_clock_initialized&&(difference>=1000000||difference<=-1000000||bn<an)){kc_clock_epoch++;t.discontinuity=1;}
    kc_offset=offset;kc_clock_initialized=1;t.epoch=kc_clock_epoch;return t;
}
static void kc_emit(kc_record *record,kc_time *supplied) {
    char bytes[32],seq[32],mono[32],utc[32],utc_ns[32],error[32],pid[24],epoch[196],count[24];
    char from_mono[32],from_utc[32],edge[32],origin[32],original_log[32],peer_bytes[32],status[24],flushed[32],terminal_utc[32],terminal_utc_ns[32],terminal_mono[32],terminal_error[32];
    char hash[65],canonical[KC_LINE],line[KC_LINE];size_t n;kc_time now;kc_scope *s;kc_request *q;kc_origin *o;
    const char *cache="PENDING",*reason;unsigned cache_final=0,terminal_record;kc_pair pairs[60];size_t k=0;
    if(kc_fd<0||kc_failed)return;
    now=supplied?*supplied:kc_now();if(kc_failed)return;
    if(now.discontinuity){kc_record step;memset(&step,0,sizeof(step));step.type="clock-discontinuity";step.reason="realtime-monotonic-offset-changed";now.discontinuity=0;kc_emit(&step,&now);}
    q=record->request;o=record->origin;s=record->scope?record->scope:(q?q->scope:NULL);
    reason=record->reason?record->reason:"";
    terminal_record=q&&(!strcmp(record->type,"cache-classified")||!strcmp(record->type,"request-end"));
    if(terminal_record){cache=q->cache;cache_final=q->cache_final;}
    snprintf(bytes,sizeof(bytes),"%" PRIu64,record->bytes);snprintf(seq,sizeof(seq),"%" PRIu64,kc_sequence+1);
    snprintf(mono,sizeof(mono),"%" PRIu64,now.mono);snprintf(utc,sizeof(utc),"%" PRIu64,now.utc);
    snprintf(utc_ns,sizeof(utc_ns),"%" PRIu64,now.utc_ns);
    snprintf(error,sizeof(error),"%" PRIu64,now.error);snprintf(pid,sizeof(pid),"%ld",(long)getpid());
    snprintf(epoch,sizeof(epoch),"%s:%" PRIu64,kc_writer,now.epoch);snprintf(count,sizeof(count),"%" PRIu64,kc_scope_count);
    snprintf(from_mono,sizeof(from_mono),"%" PRIu64,kc_coverage_start.mono);snprintf(from_utc,sizeof(from_utc),"%" PRIu64,kc_coverage_start.utc);
    snprintf(edge,sizeof(edge),"%" PRIu64,q?q->edge:0);snprintf(origin,sizeof(origin),"%" PRIu64,q?q->origin:0);
    snprintf(peer_bytes,sizeof(peer_bytes),"%" PRIu64,q?q->cache_peer:0);snprintf(status,sizeof(status),"%u",o?o->parser.status:(q?q->terminal:0));
    snprintf(flushed,sizeof(flushed),"%" PRIu64,kc_flushed_sequence);
    snprintf(terminal_utc,sizeof(terminal_utc),"%" PRIu64,terminal_record?q->terminal_time.utc:0);snprintf(terminal_utc_ns,sizeof(terminal_utc_ns),"%" PRIu64,terminal_record?q->terminal_time.utc_ns:0);snprintf(terminal_mono,sizeof(terminal_mono),"%" PRIu64,terminal_record?q->terminal_time.mono:0);snprintf(terminal_error,sizeof(terminal_error),"%" PRIu64,terminal_record?q->terminal_time.error:0);
    snprintf(original_log,sizeof(original_log),"%" PRIu64,terminal_record?q->original_log_utc:0);
#define S(name_,text_) do{pairs[k].key=(name_);pairs[k].value=(text_);pairs[k++].raw=0;}while(0)
#define R(name_,text_) do{pairs[k].key=(name_);pairs[k].value=(text_);pairs[k++].raw=1;}while(0)
    S("acceptedBytes",bytes);S("assignmentId",s?s->assignment:"");S("attemptCacheClass",o?o->cache:"PENDING");S("attemptId",o?o->id:"");
    S("bootId",kc_boot);S("cacheAttribution","main-request-class");S("cacheClass",cache);R("cacheFinal",cache_final?"true":"false");S("cachePeerBytes",peer_bytes);
    S("clockEpoch",epoch);S("clockErrorNs",error);S("configRevision",s?s->revision:"");S("coverageFromMonoNs",from_mono);R("coverageFromUtcMs",from_utc);S("coverageToMonoNs",mono);R("coverageToUtcMs",utc);
    S("direction",record->direction?record->direction:"");S("edgeBytes",edge);S("flushedThroughHash",kc_flushed_hash);S("flushedThroughSeq",flushed);S("generationId",s?s->generation:"");S("hash",hash);
    S("hostEpoch",s?s->epoch:"");S("http2StreamId",q?q->h2_id:"");S("ioKind",record->kind?record->kind:"");R("isMain",q&&q->main_request?"true":"false");S("mainRequestId",q?q->main_id:"");S("monoNs",mono);S("nodeId",s?s->node:"");S("originBytes",origin);R("originalLogUtcMs",original_log);S("peer",o?o->peer:"");S("peerRole",o?o->role:"");R("pid",pid);S("prevHash",kc_previous);
    S("producerBuildSha",KC_BODY_IO_BUILD_SHA);S("profileId","self-hosted-body-io-v1");S("reason",reason);S("requestId",q?q->id:"");S("schemaVersion","1");R("scopeCount",count);S("scopeInventorySha",kc_inventory);S("seq",seq);S("slice",o?o->slice:"");S("startTicks",kc_start);S("streamId",s?s->stream:"");S("terminalClockEpoch",terminal_record?q->terminal_clock_epoch:"");S("terminalClockErrorNs",terminal_error);S("terminalObservedMonoNs",terminal_mono);R("terminalObservedUtcMs",terminal_utc);S("terminalObservedUtcNs",terminal_utc_ns);R("terminalStatus",status);S("type",record->type);R("utcMs",utc);S("utcNs",utc_ns);S("writerId",kc_writer);
#undef S
#undef R
    if(k>sizeof(pairs)/sizeof(pairs[0])||kc_json(pairs,k,canonical,&n,1)||kc_hash((unsigned char *)canonical,n,hash)||kc_json(pairs,k,line,&n,0)||kc_append(line,&n,"\n",1)||kc_write_all(kc_fd,line,n)){kc_failure();return;}
    kc_sequence++;memcpy(kc_previous,hash,65);
}

static const char *kc_cache(ngx_http_request_t *r) {
#if (NGX_HTTP_CACHE)
    static const char *classes[]={"UNKNOWN","MISS","BYPASS","EXPIRED","STALE","UPDATING","REVALIDATED","HIT","SCARCE"};
    if(r->upstream){
        if(r->upstream->cache_status>0&&r->upstream->cache_status<sizeof(classes)/sizeof(classes[0]))return classes[r->upstream->cache_status];
        if(r->upstream->conf&&!r->upstream->conf->cache)return "NOT_APPLICABLE";
        return "UNKNOWN";
    }
#endif
    return "NOT_APPLICABLE";
}
static void kc_cleanup(void *data) {kc_request *ctx=data;ctx->closed=1;kc_release(ctx);}
static kc_request *kc_context(ngx_http_request_t *r) {
    kc_scope *scope;kc_request *ctx,*main;ngx_pool_cleanup_t *cleanup;char material[256];
    if(kc_fd<0||kc_failed)return NULL;
    scope=ngx_http_get_module_loc_conf(r,ngx_http_kc_body_io_module);
    if(!scope||!scope->configured)return NULL;
    ctx=r->kc_body_io_request;if(ctx)return ctx;
    main=r==r->main?NULL:kc_context(r->main);
    if(r!=r->main&&(!main||strcmp(main->scope->generation,scope->generation))){kc_record gap;memset(&gap,0,sizeof(gap));gap.type="source-gap";gap.scope=scope;gap.reason="subrequest-scope-mismatch";kc_emit(&gap,NULL);return NULL;}
    ctx=ngx_alloc(sizeof(*ctx),r->connection->log);if(!ctx){kc_failure();return NULL;}memset(ctx,0,sizeof(*ctx));ctx->scope=scope;ctx->refs=1;ctx->main=main;ctx->main_request=r==r->main;strcpy(ctx->cache,"UNKNOWN");
    snprintf(material,sizeof(material),"%s:%" PRIu64,kc_writer,++kc_request_sequence);
    if(kc_hash((unsigned char *)material,strlen(material),ctx->id)){ngx_free(ctx);kc_failure();return NULL;}
    strcpy(ctx->main_id,main?main->id:ctx->id);
#if (NGX_HTTP_V2)
    if(r->stream)snprintf(ctx->h2_id,sizeof(ctx->h2_id),"%" PRIu64,(uint64_t)r->stream->node->id);
#endif
    cleanup=ngx_pool_cleanup_add(r->pool,0);if(!cleanup){ngx_free(ctx);kc_failure();return NULL;}
    cleanup->handler=kc_cleanup;cleanup->data=ctx;r->kc_body_io_request=ctx;kc_refs++;
    if(main)main->refs++;
    {kc_record record;memset(&record,0,sizeof(record));record.type="request-start";record.request=ctx;kc_emit(&record,NULL);}
    return ctx;
}
static void kc_release(kc_request *ctx) {
    kc_record record;kc_request *main;
    if(!ctx||!ctx->refs){kc_failure();return;}if(--ctx->refs)return;
    if(!ctx->closed){kc_failure();return;}
    memset(&record,0,sizeof(record));record.request=ctx;
    if(ctx->main_request){record.type="cache-classified";record.reason=!strcmp(ctx->cache,"NOT_APPLICABLE")?"actual-local-or-non-cache-path":"actual-main-upstream-cache-status";kc_emit(&record,NULL);}
    record.type="request-end";record.reason="all-retained-io-and-child-references-closed";kc_emit(&record,NULL);
    main=ctx->main;kc_refs--;ngx_free(ctx);if(main)kc_release(main);
}
static ngx_int_t kc_request_start(ngx_http_request_t *r) {kc_context(r);return NGX_DECLINED;}
static ngx_int_t kc_request_log(ngx_http_request_t *r) {
    kc_request *ctx=kc_context(r);const char *cache;if(!ctx)return NGX_OK;
    cache=kc_cache(r);strcpy(ctx->cache,cache);ctx->cache_final=strcmp(cache,"UNKNOWN")!=0&&!ctx->original_log_conflict&&(!ctx->main_request||ctx->original_log_seen);
    ctx->terminal=(unsigned)(r->headers_out.status?r->headers_out.status:r->err_status);
    ctx->terminal_time=kc_now();snprintf(ctx->terminal_clock_epoch,sizeof(ctx->terminal_clock_epoch),"%s:%" PRIu64,kc_writer,ctx->terminal_time.epoch);
    if(ctx->terminal_time.discontinuity){kc_record step;memset(&step,0,sizeof(step));step.type="clock-discontinuity";step.reason="log-phase-realtime-monotonic-offset-changed";ctx->terminal_time.discontinuity=0;kc_emit(&step,&ctx->terminal_time);}
    if(ctx->main_request&&!ctx->original_log_seen){kc_record gap;memset(&gap,0,sizeof(gap));gap.type="source-gap";gap.request=ctx;gap.reason="actual-original-log-msec-was-not-observed";kc_emit(&gap,NULL);}
    return NGX_OK;
}
void kc_body_io_original_log_time(void *request,time_t seconds,ngx_uint_t millis) {
    kc_request *ctx=kc_context(request);uint64_t actual;kc_record gap;if(!ctx)return;
    actual=(uint64_t)seconds*1000+millis;
    if(ctx->original_log_seen&&ctx->original_log_utc!=actual){ctx->original_log_conflict=1;memset(&gap,0,sizeof(gap));gap.type="source-gap";gap.request=ctx;gap.reason="actual-log-msec-conflicts-across-log-outputs";kc_emit(&gap,NULL);return;}
    ctx->original_log_utc=actual;ctx->original_log_seen=1;
}
void kc_body_io_mark(void *request,ngx_chain_t *chain) {
    kc_request *ctx=kc_context(request);ngx_chain_t *cl;
    for(cl=chain;cl;cl=cl->next){if(cl->buf->kc_body_io_skip)cl->buf->kc_body_io_scope=NULL;else cl->buf->kc_body_io_scope=ctx;}
}
static void kc_edge(kc_request *ctx,size_t n,const char *kind,kc_time *when) {
    kc_record record;if(!ctx||!n)return;if(UINT64_MAX-ctx->edge<n){kc_failure();return;}ctx->edge+=n;
    memset(&record,0,sizeof(record));record.type="body-event";record.direction="edge";record.kind=kind;record.request=ctx;record.bytes=n;kc_emit(&record,when);
}
void kc_body_io_accept(ngx_connection_t *c,ngx_chain_t *in,off_t accepted,const char *kind) {
    off_t size,take;kc_time observed;ngx_chain_t *cl;
    (void)c;if(accepted<=0||kc_fd<0||kc_failed)return;observed=kc_now();
    for(cl=in;cl&&accepted>0;cl=cl->next){if(ngx_buf_special(cl->buf))continue;size=ngx_buf_size(cl->buf);if(size<0){kc_failure();return;}take=accepted<size?accepted:size;if(cl->buf->kc_body_io_scope)kc_edge(cl->buf->kc_body_io_scope,(size_t)take,kind,&observed);accepted-=take;}
    if(accepted)kc_failure();
}
void kc_body_io_tls_copy(ngx_connection_t *c,ngx_buf_t *src,size_t n) {
    kc_tls *queue;kc_span *span;if(!n||kc_fd<0||kc_failed)return;
    queue=c->kc_body_io_tls;if(!queue){queue=ngx_alloc(sizeof(*queue),c->log);if(!queue){kc_failure();return;}queue->first=NULL;queue->last=&queue->first;c->kc_body_io_tls=queue;}
    span=ngx_alloc(sizeof(*span),c->log);if(!span){kc_failure();return;}span->next=NULL;span->bytes=n;span->owner=src->kc_body_io_skip?NULL:src->kc_body_io_scope;
    if(span->owner)((kc_request *)span->owner)->refs++;
    *queue->last=span;queue->last=&span->next;kc_span_refs++;
}
typedef struct {kc_time observed;const char *kind;} kc_acceptance;
static void kc_span_emit(void *opaque,void *owner,size_t n){kc_acceptance *accepted=opaque;kc_edge(owner,n,accepted->kind,&accepted->observed);}
static void kc_span_free(void *opaque,kc_io_span *span){(void)opaque;if(span->owner)kc_release(span->owner);kc_span_refs--;ngx_free(span);}
void kc_body_io_tls_accept(ngx_connection_t *c,size_t accepted,const char *kind) {
    kc_tls *queue=c->kc_body_io_tls;kc_acceptance sample;
    if(!accepted||!queue||!queue->first||kc_fd<0||kc_failed)return;sample.observed=kc_now();sample.kind=kind;
    if(kc_io_consume(queue,accepted,&sample,kc_span_emit,kc_span_free))kc_failure();
}
void kc_body_io_tls_prepare(ngx_connection_t *c,ngx_chain_t *in,size_t n) {
    kc_tls *queue=c->kc_body_io_tls;kc_span *span;ngx_chain_t *cl;size_t total=0,take,available;
    if(kc_fd<0||kc_failed)return;
    if(queue&&queue->first){for(span=queue->first;span;span=span->next){if(SIZE_MAX-total<span->bytes){kc_failure();return;}total+=span->bytes;}if(total!=n)kc_failure();return;}
    for(cl=in;cl&&n;cl=cl->next){if(ngx_buf_special(cl->buf))continue;available=(size_t)ngx_buf_size(cl->buf);take=n<available?n:available;kc_body_io_tls_copy(c,cl->buf,take);n-=take;}if(n)kc_failure();
}
void kc_body_io_origin_begin(void *request,ngx_connection_t *c,ngx_str_t *peer) {
    ngx_http_request_t *r=request;kc_request *ctx=kc_context(r);kc_origin *origin;ngx_str_t *peers;ngx_uint_t i;char material[160];ngx_str_t variable=ngx_string("slice_range");ngx_http_variable_value_t *slice;
    if(!ctx||!c)return;if(c->kc_body_io_origin)kc_body_io_origin_end(c,"replaced-before-original-attempt-ended");
    origin=ngx_alloc(sizeof(*origin),c->log);if(!origin){kc_failure();return;}memset(origin,0,sizeof(*origin));origin->request=ctx;ctx->refs++;
    snprintf(material,sizeof(material),"%s:%" PRIu64,ctx->id,++ctx->attempts);if(kc_hash((unsigned char *)material,strlen(material),origin->id)){ngx_free(origin);kc_release(ctx);kc_failure();return;}
    if(!peer||peer->len>=sizeof(origin->peer)){ngx_free(origin);kc_release(ctx);kc_failure();return;}memcpy(origin->peer,peer->data,peer->len);origin->peer[peer->len]=0;strcpy(origin->role,"origin");
    if(ctx->scope->peer_role==2)strcpy(origin->role,"cache-peer");
    else if(ctx->scope->cache_peers){strcpy(origin->role,"UNKNOWN");peers=ctx->scope->cache_peers->elts;for(i=0;i<ctx->scope->cache_peers->nelts;i++)if(peers[i].len==peer->len&&!memcmp(peers[i].data,peer->data,peer->len)){strcpy(origin->role,"cache-peer");break;}}
    strcpy(origin->cache,kc_cache(r));slice=ngx_http_get_variable(r,&variable,ngx_hash_key(variable.data,variable.len));
    if(slice&&!slice->not_found){if(slice->len>=sizeof(origin->slice)){ngx_free(origin);kc_release(ctx);kc_failure();return;}memcpy(origin->slice,slice->data,slice->len);origin->slice[slice->len]=0;}
    kc_http1_init(&origin->parser,r->method==NGX_HTTP_HEAD);c->kc_body_io_origin=origin;kc_origin_refs++;
    {kc_record record;memset(&record,0,sizeof(record));record.type="attempt-start";record.request=ctx;record.origin=origin;kc_emit(&record,NULL);}
    if(!strcmp(origin->role,"UNKNOWN")){kc_record gap;memset(&gap,0,sizeof(gap));gap.type="source-gap";gap.request=ctx;gap.origin=origin;gap.reason="declared-cache-peer-scope-has-unmatched-actual-peer";kc_emit(&gap,NULL);}
}
static void kc_origin_bytes(void *opaque,size_t n) {
    kc_origin *origin=opaque;kc_request *ctx=origin->request;kc_record record;uint64_t *counter;
    if(!n)return;counter=!strcmp(origin->role,"origin")?&ctx->origin:&ctx->cache_peer;
    if(!strcmp(origin->role,"UNKNOWN")){kc_record gap;memset(&gap,0,sizeof(gap));gap.type="source-gap";gap.request=ctx;gap.origin=origin;gap.reason="unclassified-upstream-body-not-admitted-as-origin";kc_emit(&gap,&origin->observed);return;}
    if(UINT64_MAX-*counter<n){kc_failure();return;}*counter+=n;
    memset(&record,0,sizeof(record));record.type="body-event";record.request=ctx;record.origin=origin;record.bytes=n;record.direction=origin->role;record.kind=origin->kind;kc_emit(&record,&origin->observed);
}
static void kc_origin_feed(kc_origin *origin,const u_char *data,size_t n,kc_time *when,const char *kind) {
    kc_record gap;origin->observed=*when;origin->kind=kind;
    if(kc_http1_feed(&origin->parser,data,n,kc_origin_bytes,origin)){memset(&gap,0,sizeof(gap));gap.type="source-gap";gap.request=origin->request;gap.origin=origin;gap.reason="upstream-http1-framing-invalid";kc_emit(&gap,when);}
}
void kc_body_io_origin_read(ngx_connection_t *c,const u_char *data,size_t n,const char *kind) {
    kc_origin *origin=c->kc_body_io_origin;kc_time when;if(!origin||!n||kc_failed)return;when=kc_now();kc_origin_feed(origin,data,n,&when,kind);
}
void kc_body_io_origin_readv(ngx_connection_t *c,struct iovec *iov,size_t count,size_t n) {
    kc_origin *origin=c->kc_body_io_origin;kc_time when;size_t i,take;if(!origin||!n||kc_failed)return;when=kc_now();
    for(i=0;i<count&&n;i++){take=n<iov[i].iov_len?n:iov[i].iov_len;kc_origin_feed(origin,iov[i].iov_base,take,&when,"readv");n-=take;}if(n)kc_failure();
}
void kc_body_io_origin_end(ngx_connection_t *c,const char *reason) {
    kc_origin *origin;kc_record record;if(!c||(origin=c->kc_body_io_origin)==NULL)return;c->kc_body_io_origin=NULL;
    memset(&record,0,sizeof(record));record.type="attempt-end";record.request=origin->request;record.origin=origin;record.reason=kc_http1_end(&origin->parser)?"partial-or-invalid-response-at-attempt-end":reason;kc_emit(&record,NULL);
    kc_origin_refs--;kc_release(origin->request);ngx_free(origin);
}
void kc_body_io_connection_close(ngx_connection_t *c) {
    kc_tls *queue=c->kc_body_io_tls;kc_span *span;kc_record record;kc_body_io_origin_end(c,"connection-close");
    if(!queue)return;c->kc_body_io_tls=NULL;
    while(queue->first){span=queue->first;queue->first=span->next;if(span->owner){memset(&record,0,sizeof(record));record.type="io-discard";record.request=span->owner;record.reason="tls-plaintext-not-accepted-before-close";kc_emit(&record,NULL);kc_release(span->owner);}kc_span_refs--;ngx_free(span);}ngx_free(queue);
}

static void *kc_create_main(ngx_conf_t *cf) {
    kc_main *conf=ngx_pcalloc(cf->pool,sizeof(*conf));if(!conf)return NULL;
    if(ngx_array_init(&conf->scopes,cf->pool,4,sizeof(kc_scope *))!=NGX_OK)return NULL;return conf;
}
static void *kc_create_loc(ngx_conf_t *cf) {return ngx_pcalloc(cf->pool,sizeof(kc_scope));}
static char *kc_merge_loc(ngx_conf_t *cf,void *parent,void *child) {
    kc_scope *p=parent,*c=child;(void)cf;
    if(!c->configured&&p->configured){memcpy(c->generation,p->generation,KC_TOKEN);memcpy(c->assignment,p->assignment,KC_TOKEN);memcpy(c->stream,p->stream,KC_TOKEN);memcpy(c->epoch,p->epoch,KC_TOKEN);memcpy(c->revision,p->revision,KC_TOKEN);memcpy(c->node,p->node,KC_TOKEN);c->configured=1;}
    if(!c->cache_peers)c->cache_peers=p->cache_peers;if(!c->peer_role)c->peer_role=p->peer_role;return NGX_CONF_OK;
}
static int kc_token(ngx_str_t *value,char out[KC_TOKEN],int number) {
    size_t i;if(!value->len||value->len>=KC_TOKEN)return -1;
    for(i=0;i<value->len;i++){u_char c=value->data[i];if(number?(c<'0'||c>'9'):!((c>='a'&&c<='z')||(c>='A'&&c<='Z')||(c>='0'&&c<='9')||c=='.'||c=='_'||c==':'||c=='-'))return -1;}
    if(number&&value->len>1&&value->data[0]=='0')return -1;memcpy(out,value->data,value->len);out[value->len]=0;return 0;
}
static int kc_same_scope(kc_scope *a,kc_scope *b) {return !strcmp(a->assignment,b->assignment)&&!strcmp(a->generation,b->generation)&&!strcmp(a->stream,b->stream)&&!strcmp(a->epoch,b->epoch)&&!strcmp(a->revision,b->revision)&&!strcmp(a->node,b->node);}
static char *kc_set_scope(ngx_conf_t *cf,ngx_command_t *cmd,void *conf) {
    kc_scope *scope=conf,**scopes,**slot;kc_main *main;ngx_str_t *args=cf->args->elts;ngx_uint_t i;(void)cmd;
    if(scope->configured)return "is duplicate";
    if(kc_token(&args[1],scope->generation,0)||kc_token(&args[2],scope->assignment,0)||kc_token(&args[3],scope->stream,0)||kc_token(&args[4],scope->epoch,0)||kc_token(&args[5],scope->revision,1)||kc_token(&args[6],scope->node,1))return "requires six bounded host identity tokens";
    scope->configured=1;main=ngx_http_conf_get_module_main_conf(cf,ngx_http_kc_body_io_module);scopes=main->scopes.elts;
    for(i=0;i<main->scopes.nelts;i++)if(!strcmp(scopes[i]->assignment,scope->assignment)){if(!kc_same_scope(scopes[i],scope))return "assignment identity conflicts";return NGX_CONF_OK;}
    slot=ngx_array_push(&main->scopes);if(!slot)return NGX_CONF_ERROR;*slot=scope;return NGX_CONF_OK;
}
static char *kc_set_peer(ngx_conf_t *cf,ngx_command_t *cmd,void *conf) {
    kc_scope *scope=conf;ngx_str_t *args=cf->args->elts,*slot;size_t i;ngx_addr_t address;ngx_str_t ip;u_char *colon;(void)cmd;
    if(args[1].len<3||args[1].len>255)return "requires a literal socket address";
    for(i=0;i<args[1].len;i++)if(args[1].data[i]<33||args[1].data[i]>126)return "requires an ASCII socket address";
    colon=(u_char *)ngx_strlchr(args[1].data,args[1].data+args[1].len,':');if(!colon)return "requires a port";
    if(args[1].data[0]=='['){u_char *end=ngx_strlchr(args[1].data,args[1].data+args[1].len,']');if(!end||end+1>=args[1].data+args[1].len||end[1]!=':')return "invalid IPv6 address";ip.data=args[1].data+1;ip.len=(size_t)(end-ip.data);colon=end+1;}
    else{ip.data=args[1].data;ip.len=(size_t)(colon-ip.data);}
    if(ngx_parse_addr(cf->pool,&address,ip.data,ip.len)!=NGX_OK||ngx_atoi(colon+1,args[1].data+args[1].len-colon-1)<1||ngx_atoi(colon+1,args[1].data+args[1].len-colon-1)>65535)return "invalid literal address or port";
    if(!scope->cache_peers){scope->cache_peers=ngx_array_create(cf->pool,2,sizeof(ngx_str_t));if(!scope->cache_peers)return NGX_CONF_ERROR;}
    slot=ngx_array_push(scope->cache_peers);if(!slot)return NGX_CONF_ERROR;*slot=args[1];return NGX_CONF_OK;
}
static char *kc_set_role(ngx_conf_t *cf,ngx_command_t *cmd,void *conf) {
    kc_scope *scope=conf;ngx_str_t *args=cf->args->elts;(void)cmd;if(scope->peer_role)return "is duplicate";
    if(args[1].len==10&&!memcmp(args[1].data,"cache-peer",10))scope->peer_role=2;
    else if(args[1].len==6&&!memcmp(args[1].data,"origin",6))scope->peer_role=1;
    else return "requires origin or cache-peer";return NGX_CONF_OK;
}
static ngx_int_t kc_postconfiguration(ngx_conf_t *cf) {
    ngx_http_core_main_conf_t *main;ngx_http_handler_pt *handler;kc_main *configuration;
    configuration=ngx_http_conf_get_module_main_conf(cf,ngx_http_kc_body_io_module);
    if(configuration->scopes.nelts&&!configuration->directory.len){ngx_conf_log_error(NGX_LOG_EMERG,cf,0,"body I/O scopes require kc_body_io_journal");return NGX_ERROR;}
    if(configuration->directory.len&&(strlen(KC_BODY_IO_BUILD_SHA)!=64||strspn(KC_BODY_IO_BUILD_SHA,"0123456789abcdef")!=64)){ngx_conf_log_error(NGX_LOG_EMERG,cf,0,"body I/O producer build SHA must be pinned");return NGX_ERROR;}
    main=ngx_http_conf_get_module_main_conf(cf,ngx_http_core_module);
    handler=ngx_array_push(&main->phases[NGX_HTTP_PREACCESS_PHASE].handlers);if(!handler)return NGX_ERROR;*handler=kc_request_start;
    handler=ngx_array_push(&main->phases[NGX_HTTP_LOG_PHASE].handlers);if(!handler)return NGX_ERROR;*handler=kc_request_log;return NGX_OK;
}
static int kc_proc_identity(void) {
    char stat[4096],*p,*save,*token;FILE *in;unsigned field;
    in=fopen("/proc/sys/kernel/random/boot_id","r");if(!in)return -1;
    if(!fgets(kc_boot,sizeof(kc_boot),in)){fclose(in);return -1;}fclose(in);kc_boot[strcspn(kc_boot,"\r\n")]=0;
    if(strlen(kc_boot)!=36||strspn(kc_boot,"0123456789abcdef-")!=36)return -1;
    in=fopen("/proc/self/stat","r");if(!in)return -1;if(!fgets(stat,sizeof(stat),in)){fclose(in);return -1;}fclose(in);
    p=strrchr(stat,')');if(!p)return -1;p++;
    save=NULL;for(field=3,token=strtok_r(p," \t\r\n",&save);token;field++,token=strtok_r(NULL," \t\r\n",&save))if(field==22){if(!*token||strlen(token)>=sizeof(kc_start)||strspn(token,"0123456789")!=strlen(token))return -1;strcpy(kc_start,token);return 0;}return -1;
}
static int kc_scope_order(const void *left,const void *right) {return strcmp((*(kc_scope *const *)left)->assignment,(*(kc_scope *const *)right)->assignment);}
static int kc_scope_inventory(void) {
    kc_scope **scopes=kc_configuration->scopes.elts;char object[KC_LINE];size_t length;ngx_uint_t i;kc_pair pairs[6];EVP_MD_CTX *digest;unsigned char bytes[EVP_MAX_MD_SIZE];unsigned size=0;
    qsort(scopes,kc_configuration->scopes.nelts,sizeof(kc_scope *),kc_scope_order);
    digest=EVP_MD_CTX_new();if(!digest)return -1;
    if(!EVP_DigestInit_ex(digest,EVP_sha256(),NULL)||!EVP_DigestUpdate(digest,"[",1))goto failed;
    for(i=0;i<kc_configuration->scopes.nelts;i++){
        kc_scope *scope=scopes[i];pairs[0]=(kc_pair){"assignmentId",scope->assignment,0};pairs[1]=(kc_pair){"configRevision",scope->revision,0};pairs[2]=(kc_pair){"generationId",scope->generation,0};pairs[3]=(kc_pair){"hostEpoch",scope->epoch,0};pairs[4]=(kc_pair){"nodeId",scope->node,0};pairs[5]=(kc_pair){"streamId",scope->stream,0};
        if(kc_json(pairs,6,object,&length,0)||(i&&!EVP_DigestUpdate(digest,",",1))||!EVP_DigestUpdate(digest,object,length))goto failed;
    }
    if(!EVP_DigestUpdate(digest,"]",1)||!EVP_DigestFinal_ex(digest,bytes,&size)||size!=32)goto failed;
    EVP_MD_CTX_free(digest);for(i=0;i<32;i++)snprintf(kc_inventory+i*2,3,"%02x",bytes[i]);kc_inventory[64]=0;kc_scope_count=kc_configuration->scopes.nelts;return 0;
failed:EVP_MD_CTX_free(digest);return -1;
}
static void kc_checkpoint(ngx_event_t *event) {
    kc_record record;(void)event;if(kc_fd<0||kc_failed)return;
    if(kc_sync())return;memset(&record,0,sizeof(record));record.type="checkpoint";kc_emit(&record,NULL);if(kc_sync())return;
    ngx_add_timer(&kc_checkpoint_event,250);
}
static ngx_int_t kc_init_process(ngx_cycle_t *cycle) {
    char directory[4096],nonce[33];unsigned char random[16];size_t i;struct stat st;kc_scope **scopes;kc_record record;
    if(ngx_process!=NGX_PROCESS_WORKER&&ngx_process!=NGX_PROCESS_SINGLE)return NGX_OK;
    kc_log=cycle->log;kc_configuration=ngx_http_cycle_get_module_main_conf(cycle,ngx_http_kc_body_io_module);
    if(!kc_configuration||!kc_configuration->directory.len)return NGX_OK;
    if(kc_configuration->directory.len>=sizeof(directory)||kc_proc_identity()||RAND_bytes(random,sizeof(random))!=1)return NGX_ERROR;
    memcpy(directory,kc_configuration->directory.data,kc_configuration->directory.len);directory[kc_configuration->directory.len]=0;
    if(directory[0]!='/'||lstat(directory,&st)||!S_ISDIR(st.st_mode)||(st.st_mode&0022))return NGX_ERROR;
    kc_directory_fd=open(directory,O_RDONLY|O_DIRECTORY|O_NOFOLLOW|O_CLOEXEC);if(kc_directory_fd<0)return NGX_ERROR;
    for(i=0;i<sizeof(random);i++)snprintf(nonce+i*2,3,"%02x",random[i]);nonce[32]=0;
    snprintf(kc_writer,sizeof(kc_writer),"%s:%ld:%s:%s",kc_boot,(long)getpid(),kc_start,nonce);
    snprintf(kc_filename,sizeof(kc_filename),"body-io.%ld.%s.%s.jsonl",(long)getpid(),kc_start,nonce);
    kc_fd=openat(kc_directory_fd,kc_filename,O_WRONLY|O_CREAT|O_EXCL|O_APPEND|O_NOFOLLOW|O_CLOEXEC,0600);
    if(kc_fd<0||kc_scope_inventory())return NGX_ERROR;
    memset(&record,0,sizeof(record));record.type="worker-start";kc_emit(&record,NULL);scopes=kc_configuration->scopes.elts;
    for(i=0;i<kc_configuration->scopes.nelts;i++){record.type="scope-open";record.scope=scopes[i];kc_emit(&record,NULL);}
    record.scope=NULL;record.type="worker-ready";kc_coverage_start=kc_now();kc_emit(&record,&kc_coverage_start);
    if(kc_sync()||fsync(kc_directory_fd))return NGX_ERROR;
    memset(&kc_checkpoint_event,0,sizeof(kc_checkpoint_event));kc_checkpoint_event.handler=kc_checkpoint;kc_checkpoint_event.log=cycle->log;kc_checkpoint_event.cancelable=1;ngx_add_timer(&kc_checkpoint_event,250);return NGX_OK;
}
static void kc_exit_process(ngx_cycle_t *cycle) {
    kc_record record;kc_scope **scopes;ngx_uint_t i;char temp[280],closed[280],body[1024],seq[32],count[32];kc_pair pairs[5];size_t n;int fd;
    (void)cycle;if(kc_fd<0)return;if(kc_checkpoint_event.timer_set)ngx_del_timer(&kc_checkpoint_event);
    if(kc_refs||kc_origin_refs||kc_span_refs){memset(&record,0,sizeof(record));record.type="source-gap";record.reason="worker-exit-with-live-source-references";kc_emit(&record,NULL);kc_sync();close(kc_fd);kc_fd=-1;return;}
    if(kc_sync())return;memset(&record,0,sizeof(record));scopes=kc_configuration->scopes.elts;
    for(i=0;i<kc_configuration->scopes.nelts;i++){record.type="scope-close";record.scope=scopes[i];record.reason="worker-normal-exit-all-source-references-closed";kc_emit(&record,NULL);if(kc_sync())return;}
    record.scope=NULL;record.type="worker-exit";kc_emit(&record,NULL);if(kc_sync())return;
    snprintf(seq,sizeof(seq),"%" PRIu64,kc_sequence);snprintf(count,sizeof(count),"%" PRIu64,kc_scope_count);
    pairs[0]=(kc_pair){"finalHash",kc_previous,0};pairs[1]=(kc_pair){"finalSeq",seq,0};pairs[2]=(kc_pair){"scopeCount",count,1};pairs[3]=(kc_pair){"scopeInventorySha",kc_inventory,0};pairs[4]=(kc_pair){"writerId",kc_writer,0};
    {char full[KC_LINE];if(kc_json(pairs,5,full,&n,0)||n>=sizeof(body)){kc_failure();return;}memcpy(body,full,n);}
    snprintf(temp,sizeof(temp),"%s.closed.tmp",kc_filename);snprintf(closed,sizeof(closed),"%s.closed",kc_filename);
    fd=openat(kc_directory_fd,temp,O_WRONLY|O_CREAT|O_EXCL|O_NOFOLLOW|O_CLOEXEC,0600);if(fd<0){kc_failure();return;}
    if(kc_write_all(fd,body,n)||fsync(fd)||close(fd)||renameat(kc_directory_fd,temp,kc_directory_fd,closed)||fsync(kc_directory_fd)){kc_failure();return;}
    close(kc_fd);kc_fd=-1;close(kc_directory_fd);kc_directory_fd=-1;
}
