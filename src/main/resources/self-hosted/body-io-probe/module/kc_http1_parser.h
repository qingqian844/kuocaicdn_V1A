#ifndef KC_HTTP1_PARSER_H
#define KC_HTTP1_PARSER_H
#include <stddef.h>
#include <stdint.h>
/* Only response framing is parsed; bytes are emitted synchronously from the accepted read. */
typedef struct {
    unsigned stage, status, head, chunked, content_length_seen, trailer_bytes;
    uint64_t left, content_length, body_bytes;
    size_t used, header_bytes;
    char line[8192];
} kc_http1_parser;
typedef void (*kc_body_consumer)(void *opaque, size_t n);
void kc_http1_init(kc_http1_parser *p, int head);
int kc_http1_feed(kc_http1_parser *p, const unsigned char *data, size_t n,
                  kc_body_consumer body, void *opaque);
int kc_http1_end(kc_http1_parser *p);
#endif
