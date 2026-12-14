#ifndef KC_IO_SPANS_H
#define KC_IO_SPANS_H
#include <stddef.h>
typedef struct kc_io_span kc_io_span;
struct kc_io_span {kc_io_span *next;void *owner;size_t bytes;};
typedef struct {kc_io_span *first,**last;} kc_io_queue;
typedef void (*kc_span_accepted)(void *opaque,void *owner,size_t n);
typedef void (*kc_span_dispose)(void *opaque,kc_io_span *span);
/* Returns an unmapped positive suffix. The owner must mark coverage invalid if nonzero. */
size_t kc_io_consume(kc_io_queue *queue,size_t accepted,void *opaque,
                     kc_span_accepted emit,kc_span_dispose dispose);
#endif
