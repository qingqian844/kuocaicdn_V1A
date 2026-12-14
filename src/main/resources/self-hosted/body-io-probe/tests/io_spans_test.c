#include "kc_io_spans.h"
#include <assert.h>
#include <stdlib.h>
#include <stdio.h>
typedef struct {size_t bytes,refs;} owner;
static size_t disposed;
static void emit(void *opaque,void *value,size_t n){owner *source=value;(void)opaque;if(source)source->bytes+=n;}
static void dispose(void *opaque,kc_io_span *span){owner *source=span->owner;(void)opaque;if(source){assert(source->refs);source->refs--;}disposed++;free(span);}
static void append(kc_io_queue *q,owner *source,size_t n){kc_io_span *span=malloc(sizeof(*span));assert(span);span->next=NULL;span->owner=source;span->bytes=n;if(source)source->refs++;*q->last=span;q->last=&span->next;}
int main(void){kc_io_queue q={NULL,NULL};owner a={0,0},b={0,0};q.last=&q.first;
    append(&q,NULL,9);append(&q,&a,100);append(&q,NULL,9);append(&q,&b,200);
    assert(a.bytes==0&&b.bytes==0); /* Merely copying into TLS is never accepted I/O. */
    assert(kc_io_consume(&q,0,NULL,emit,dispose)==0);assert(a.bytes==0&&a.refs==1&&b.refs==1);
    assert(kc_io_consume(&q,59,NULL,emit,dispose)==0);assert(a.bytes==50&&b.bytes==0&&disposed==1);
    assert(kc_io_consume(&q,69,NULL,emit,dispose)==0);assert(a.bytes==100&&b.bytes==10&&a.refs==0&&b.refs==1);
    /* Error/cancel after successful prefixes discards the unaccepted remainder without adding bytes. */
    while(q.first){kc_io_span *span=q.first;q.first=span->next;dispose(NULL,span);}q.last=&q.first;
    assert(a.bytes==100&&b.bytes==10&&b.refs==0);
    append(&q,&a,3);assert(kc_io_consume(&q,5,NULL,emit,dispose)==2);assert(a.bytes==103&&a.refs==0&&q.first==NULL&&q.last==&q.first);
    printf("portable accepted-prefix/TLS-span unit cases passed: enqueue/AGAIN/header exclusion/partial/multistream/cancel/unmapped suffix; NOT OpenSSL/nginx runtime acceptance\n");return 0;
}
