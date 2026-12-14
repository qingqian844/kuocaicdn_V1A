#ifndef KC_BODY_IO_H
#define KC_BODY_IO_H
/* Linked only into the pinned, patched Linux build. No request body or credential is journaled. */
void kc_body_io_mark(void *request, ngx_chain_t *chain);
void kc_body_io_original_log_time(void *request, time_t seconds, ngx_uint_t millis);
void kc_body_io_accept(ngx_connection_t *c, ngx_chain_t *in, off_t n, const char *kind);
void kc_body_io_tls_copy(ngx_connection_t *c, ngx_buf_t *src, size_t n);
void kc_body_io_tls_prepare(ngx_connection_t *c, ngx_chain_t *in, size_t n);
void kc_body_io_tls_accept(ngx_connection_t *c, size_t n, const char *kind);
void kc_body_io_origin_begin(void *request, ngx_connection_t *c, ngx_str_t *peer);
void kc_body_io_origin_read(ngx_connection_t *c, const u_char *data, size_t n, const char *kind);
void kc_body_io_origin_readv(ngx_connection_t *c, struct iovec *iov, size_t count, size_t n);
void kc_body_io_origin_end(ngx_connection_t *c, const char *reason);
void kc_body_io_connection_close(ngx_connection_t *c);
#endif
