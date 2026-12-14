#!/usr/bin/env python3
"""Exact, idempotence-refusing source patch for the archived official nginx 1.28.0 tarball."""
import argparse
import difflib
import hashlib
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parent
EDITS = {}

def replace(path, old, new, count=1):
    EDITS.setdefault(path, []).append((old, new, count))

replace('src/core/ngx_buf.h', '    /* the buf\'s content could be changed */',
        '    void            *kc_body_io_scope;\n    unsigned         kc_body_io_skip:1;\n\n    /* the buf\'s content could be changed */')
replace('src/core/ngx_connection.h', 'struct ngx_connection_s {\n    void               *data;',
        'struct ngx_connection_s {\n    void               *data;\n    void               *kc_body_io_tls;\n    void               *kc_body_io_origin;')
replace('src/http/ngx_http_request.h', '    void                            **ctx;',
        '    void                            **ctx;\n    void                             *kc_body_io_request;')
replace('src/http/ngx_http_write_filter_module.c', '    c = r->connection;\n',
        '    c = r->connection;\n\n    kc_body_io_mark(r, in);\n')
replace('src/http/ngx_http_header_filter_module.c', '    out.buf = b;',
        '    b->kc_body_io_skip = 1;\n    b->kc_body_io_scope = NULL;\n    out.buf = b;')
replace('src/http/modules/ngx_http_log_module.c',
        'ngx_http_log_msec(ngx_http_request_t *r, u_char *buf, ngx_http_log_op_t *op)\n{\n    ngx_time_t  *tp;\n\n    tp = ngx_timeofday();\n\n    return ngx_sprintf(buf, "%T.%03M", tp->sec, tp->msec);\n}',
        'ngx_http_log_msec(ngx_http_request_t *r, u_char *buf, ngx_http_log_op_t *op)\n{\n    ngx_time_t  *tp;\n    time_t      seconds;\n    ngx_msec_t  millis;\n    u_char     *end;\n\n    tp = ngx_timeofday();\n    seconds = tp->sec;\n    millis = tp->msec;\n    end = ngx_sprintf(buf, "%T.%03M", seconds, millis);\n    kc_body_io_original_log_time(r, seconds, millis);\n    return end;\n}')
replace('src/http/modules/ngx_http_chunked_filter_module.c',
        '    b->tag = (ngx_buf_tag_t) &ngx_http_chunked_filter_module;',
        '    b->kc_body_io_skip = 1;\n    b->kc_body_io_scope = NULL;\n    b->tag = (ngx_buf_tag_t) &ngx_http_chunked_filter_module;',3)
replace('src/http/v2/ngx_http_v2_filter_module.c', '    cl->next = first;\n    first = cl;',
        '    buf->kc_body_io_skip = 1;\n    buf->kc_body_io_scope = NULL;\n    cl->next = first;\n    first = cl;')
replace('src/core/ngx_output_chain.c', '    sendfile = ctx->sendfile && !ctx->directio;',
        '    dst->kc_body_io_scope = src->kc_body_io_scope;\n    dst->kc_body_io_skip = src->kc_body_io_skip;\n\n    sendfile = ctx->sendfile && !ctx->directio;')
replace('src/os/unix/ngx_writev_chain.c', '        in = ngx_chain_update_sent(in, sent);',
        '        kc_body_io_accept(c, in, sent, "writev");\n        in = ngx_chain_update_sent(in, sent);')
replace('src/os/unix/ngx_linux_sendfile_chain.c', '        in = ngx_chain_update_sent(in, sent);',
        '        kc_body_io_accept(c, in, sent, header.count == 0 ? "sendfile" : "writev");\n        in = ngx_chain_update_sent(in, sent);')
# SSL buffer copies carry ownership, but deliberately emit NO accepted bytes.
replace('src/event/ngx_event_openssl.c', '            n = ngx_ssl_write(c, in->buf->pos, in->buf->last - in->buf->pos);',
        '            kc_body_io_tls_prepare(c, in, in->buf->last - in->buf->pos);\n            n = ngx_ssl_write(c, in->buf->pos, in->buf->last - in->buf->pos);')
replace('src/event/ngx_event_openssl.c', '            ngx_memcpy(buf->last, in->buf->pos, size);',
        '            kc_body_io_tls_copy(c, in->buf, size);\n            ngx_memcpy(buf->last, in->buf->pos, size);')
replace('src/event/ngx_event_openssl.c', '                n = ngx_ssl_sendfile(c, in->buf, file_size);',
        '                kc_body_io_tls_prepare(c, in, file_size);\n                n = ngx_ssl_sendfile(c, in->buf, file_size);')
# Hook immediately after actual positive OpenSSL return, before later wrapper bookkeeping can fail.
replace('src/event/ngx_event_openssl.c', '    n = SSL_write(c->ssl->connection, data, size);',
        '    n = SSL_write(c->ssl->connection, data, size);\n    if (n > 0) kc_body_io_tls_accept(c, (size_t) n, "ssl_write");')
replace('src/event/ngx_event_openssl.c', '    n = SSL_write_early_data(c->ssl->connection, data, size, &written);',
        '    n = SSL_write_early_data(c->ssl->connection, data, size, &written);\n    if (n > 0 && written > 0) kc_body_io_tls_accept(c, written, "ssl_write");')
replace('src/event/ngx_event_openssl.c',
        '    n = SSL_sendfile(c->ssl->connection, file->file->fd, file->file_pos,\n                     size, flags);',
        '    n = SSL_sendfile(c->ssl->connection, file->file->fd, file->file_pos,\n                     size, flags);\n    if (n > 0) kc_body_io_tls_accept(c, (size_t) n, "ssl_sendfile");')
replace('src/event/ngx_event_openssl.c', '        n = SSL_read(c->ssl->connection, buf, size);',
        '        n = SSL_read(c->ssl->connection, buf, size);\n        if (n > 0) kc_body_io_origin_read(c, buf, (size_t) n, "ssl_read");')
replace('src/os/unix/ngx_recv.c', '        n = recv(c->fd, buf, size, 0);',
        '        n = recv(c->fd, buf, size, 0);\n        if (n > 0) kc_body_io_origin_read(c, buf, (size_t) n, "recv");')
replace('src/os/unix/ngx_readv_chain.c', '        n = readv(c->fd, (struct iovec *) vec.elts, vec.nelts);',
        '        n = readv(c->fd, (struct iovec *) vec.elts, vec.nelts);\n        if (n > 0) kc_body_io_origin_readv(c, vec.elts, vec.nelts, (size_t) n);')
replace('src/http/ngx_http_upstream.c', '    c = u->peer.connection;\n\n    c->requests++;',
        '    c = u->peer.connection;\n    kc_body_io_origin_begin(r, c, u->peer.name);\n\n    c->requests++;')
replace('src/http/ngx_http_upstream.c',
        '    ngx_log_debug1(NGX_LOG_DEBUG_HTTP, r->connection->log, 0,\n                   "http next upstream, %xi", ft_type);',
        '    kc_body_io_origin_end(u->peer.connection, "upstream-retry");\n    ngx_log_debug1(NGX_LOG_DEBUG_HTTP, r->connection->log, 0,\n                   "http next upstream, %xi", ft_type);')
replace('src/http/ngx_http_upstream.c',
        '    ngx_log_debug1(NGX_LOG_DEBUG_HTTP, r->connection->log, 0,\n                   "finalize http upstream request: %i", rc);',
        '    kc_body_io_origin_end(u->peer.connection, "upstream-finalize");\n    ngx_log_debug1(NGX_LOG_DEBUG_HTTP, r->connection->log, 0,\n                   "finalize http upstream request: %i", rc);')
replace('src/core/ngx_connection.c', '    if (c->read->timer_set) {\n        ngx_del_timer(c->read);',
        '    kc_body_io_connection_close(c);\n\n    if (c->read->timer_set) {\n        ngx_del_timer(c->read);')

def patched(source):
    result = {}
    inputs = json.loads((ROOT/'patch-inputs.json').read_text())
    for name, edits in EDITS.items():
        original = (source/name).read_bytes()
        if hashlib.sha256(original).hexdigest() != inputs[name]:
            raise ValueError('pinned pristine source mismatch: '+name)
        text = original.decode('utf-8')
        for old, new, count in edits:
            if text.count(old) != count:
                raise ValueError('patch anchor count mismatch: '+name+' '+repr(old[:75]))
            text = text.replace(old, new)
        if name.endswith('.c'):
            needle = '#include <ngx_core.h>'
            if text.count(needle) != 1:
                raise ValueError('include anchor mismatch: '+name)
            text = text.replace(needle, needle+'\n#include <kc_body_io.h>')
        result[name] = (original, text.encode('utf-8'))
    return result

def main():
    parser=argparse.ArgumentParser()
    parser.add_argument('--source',type=Path,required=True)
    parser.add_argument('--apply',action='store_true')
    parser.add_argument('--diff',type=Path)
    args=parser.parse_args()
    changes=patched(args.source)
    if args.diff:
        diff=''.join(''.join(difflib.unified_diff(before.decode().splitlines(True),after.decode().splitlines(True),fromfile='a/'+name,tofile='b/'+name)) for name,(before,after) in sorted(changes.items()))
        args.diff.write_text(diff,encoding='utf-8',newline='\n')
    if args.apply:
        for name,(_,after) in changes.items():
            (args.source/name).write_bytes(after)
    print(json.dumps({'pinnedFiles':len(changes),'applied':args.apply,'sha256':{name:hashlib.sha256(after).hexdigest() for name,(_,after) in sorted(changes.items())}},sort_keys=True))

if __name__=='__main__':main()
