#include "kc_io_spans.h"
size_t kc_io_consume(kc_io_queue *queue,size_t accepted,void *opaque,
                     kc_span_accepted emit,kc_span_dispose dispose){
    kc_io_span *span;size_t take;
    while(accepted&&queue&&queue->first){
        span=queue->first;take=accepted<span->bytes?accepted:span->bytes;
        if(take)emit(opaque,span->owner,take);
        span->bytes-=take;accepted-=take;
        if(!span->bytes){queue->first=span->next;if(!queue->first)queue->last=&queue->first;dispose(opaque,span);}
    }
    return accepted;
}
