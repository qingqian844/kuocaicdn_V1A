# Pinned Nginx body I/O producer candidate

This directory contains actual producer C source and an exact patch against the bundled official Nginx 1.28.0 archive. It is **not a verified Linux binary or a deployment**. The portable response-framing parser and accepted-prefix queue can be compiled independently; passing those units does not prove Nginx integration, OpenSSL behavior, disk durability or physical source trust.

The archive is `https://nginx.org/download/nginx-1.28.0.tar.gz`, 1,280,111 bytes, SHA256 `c6b5c6b086c0df9d3ca3ff5e084c1d0ef909e6038279c71c1c3e985f576ff76a`. Its original license is retained inside the archive. HTTPS download and byte pin were checked; an upstream detached signature was not independently verified. The patch refuses every changed or already-patched input, using the exact per-file hashes in `patch-inputs.json`.

## Actual observation paths

- Linux `ngx_writev_chain` and `ngx_linux_sendfile_chain` distribute only the positive returned prefix across the exact buffers before their positions move. A partial successful write remains counted if a later write fails or the client cancels. Threaded sendfile/file-AIO are outside this fixed build profile, so an event-loop completion cannot be mislabeled as an earlier worker-thread I/O observation.
- Final HTTP write-filter input carries request ownership after gzip/range/entity-body transforms. The original HTTP header buffer and the chunked filter's three framing buffers are explicitly excluded. HTTP/2 DATA shadows inherit body ownership; the nine-byte DATA header is excluded. HEADERS/CONTINUATION/trailer payload buffers are unowned framing. The existing HTTP/2 scheduler can combine several streams; each accepted chain prefix still retains its request owner.
- The OpenSSL 16K copy buffer has a separate ordered ownership queue. Copying or advancing the original chain emits no body event. Hooks directly after positive `SSL_write`/`SSL_sendfile` returns consume only that accepted plaintext prefix. The early-data API uses its `written` out parameter; its Boolean return is never a byte count. Retained heap metadata survives request-pool cleanup, and unaccepted spans are discarded on close. This measures accepted plaintext entity body, excluding TLS/TCP/NIC bytes and client ACKs.
- Every actual upstream attempt attaches a fresh parser to its original peer connection. Positive `recv`, `readv` and `SSL_read` results are parsed immediately, before Nginx buffering, temporary-file writes, retry selection or downstream forwarding. The strict HTTP/1 response-framing parser excludes status/headers/chunk syntax/trailers and preserves accepted partial body prefixes. It handles Content-Length, close-delimited bodies, chunked bodies, informational responses and HEAD/204/304. Ambiguous framing emits a source gap. HTTP 101/Upgrade remains an explicit source gap because this versioned profile defines HTTP entity bodies; WebSocket/tunnel bytes cannot be relabeled as entity body. This is the actual HTTP/1 protocol of Nginx 1.28's `proxy_pass` upstream; client HTTP/2 is handled separately.
- Attempt IDs, actual resolved peer, cache-peer role, slice range and subrequest/main IDs remain separate. No origin byte estimate is derived from MISS/BYPASS downstream bytes. Controlled relay locations use `kc_body_io_peer_role cache-peer`; optional literal peer allowlists fail to UNKNOWN/source-gap when the actual peer does not match.

Only main requests count once. Body rows await a stable main cache classification. The hit set is HIT, STALE, UPDATING and REVALIDATED, regardless of child slice classifications. Earlier positive body events keep their own timestamps; a later classification joins their request IDs and never replaces them with a terminal total or compressed-byte ratio. A missing/unknown classification remains incomplete.

The original optimized access-log `ngx_http_log_msec` function copies its actual `ngx_timeofday()` seconds/milliseconds once, prepares the unchanged `$msec` bytes, then saves that exact value (`sec*1000+msec`) as `originalLogUtcMs`. The module does not update that clock. Requests/hits use this actual original terminal billing-window time; a missing observation or conflicting multiple log outputs produces a source gap. Separately, `terminalObservedUtcNs`/UTC milliseconds/monotonic/error/clockEpoch preserve an actual module log-phase sample. A deferred terminal row retains both the old count time and the real later emission time. Subrequests normally have log_subrequest off; their non-counting request-end may have zero terminal fields while still closing exact source counters. Only main classification/count events require that terminal tuple. The independent original access-log oracle remains a required Linux check.

## Controlled configuration

```nginx
http {
    kc_body_io_journal /var/lib/kuocai-edge/body-io;
    server {
        # All six values come from the host assignment owner, never a request/header/plugin.
        kc_body_io_scope GENERATION ASSIGNMENT STREAM HOST_EPOCH 1 1;
        # Only for the controlled shared-cache relay location/group:
        # kc_body_io_peer_role cache-peer;
        # Optional mixed-peer strict address allowlist (unmatched => source gap):
        # kc_body_io_cache_peer 192.0.2.10:80;
    }
}
```

The journal directory must already exist, be owned appropriately for the Nginx worker and have no group/other write bits. The module refuses symlinks at the final directory/file, uses a per-worker O_EXCL 0600 file, and does not rotate, truncate or reopen that live file. Root/agent owns retention after durable upload/ACK. No certificate, key, authorization header, body content, URI query or credential is recorded.

Each worker opens every actually-loaded scope before its `worker-ready`, including zero-request scopes. Sorted six-field scope inventory, count and digest accompany every row. A 250ms cancelable checkpoint timer flushes prior rows, emits the checkpoint and flushes its own row. Normal exit requires all request/origin/span references closed, writes and flushes every scope-close, then writes and flushes worker-exit. An independently fsynced and atomically renamed `.closed` sidecar points at its final hash/sequence. Crash, SIGKILL, missing checkpoint or failed journal I/O cannot manufacture a terminal record.

The agent must independently have observed the exact live Linux boot ID/PID/proc start ticks and executable SHA, then prove that identity has gone. A SIGQUIT, module exit row, EOF or `.closed` file by itself is not drain finality. Neither this module nor its local verifier can grant HOST_OBSERVED, a financial ACK, cleanup release or verified status.

## Reproduce the source/build

Use a **new** output directory. `build.py` never installs or starts Nginx and never contacts a package registry. Source proof works offline from the archive:

```sh
python3 build.py --source-proof-only --output /absolute/new/source-proof
```

An actual Linux x86_64 host needs its reviewed C compiler, make, Python 3.12+, OpenSSL development files, PCRE2 development files and zlib development files already present:

```sh
python3 build.py --output /absolute/new/linux-build
```

`build-profile.json` fixes Nginx features and excludes threaded/file-AIO/HTTP3/unreviewed modules. The script records the actual compiler, OpenSSL version, configure arguments, linked libraries and executable SHA. Different host toolchains/libraries are not promised to produce identical binaries. `producerBuildSha` hashes the source/build-input manifest; it is **not** `producerBinarySha`. The agent must attest the real executable independently.

Do not load this as a dynamic module into a distro binary: the patch adds core/request/buffer metadata and requires a complete matching Nginx build. Existing Nginx, configuration, old logs and original agent are untouched by these scripts. Agent integration and an explicitly authorized isolated Linux stage belong to their original owners.

## Required actual Linux acceptance

Still NOT_RUN: full Nginx configure/compile; HTTP1/HTTP2 and TLS body-vs-framing oracle; plain and kTLS sendfile; slow stream and buffering across seconds; gzip/range; simultaneous streams; positive prefixes followed by error/cancel; retry/slice/cache-peer origin accounting; worker reload/cohort inventory; real process exit/fsync/last upload ACK; rotation/truncation/restart/clock steps and external trusted clock bounds. A local C parser/queue, a protocol fixture or SQL flag cannot satisfy these checks.

For `[a,b)`, select actual accepted-body observation events by their `utcMs`, bucket with `floor(utcMs/1000)`, sum the same canonical scope's fixed nodes in each bucket, then take `max(bytes*8)` with a fixed 1000ms denominator. Partial windows do not prorate. A syscall crossing a boundary belongs to its return observation. This is the approved observation rule, not an assertion of per-byte wire timing.

Primary source references: [Nginx build switches](https://nginx.org/en/docs/configure.html), [cache status variable](https://nginx.org/en/docs/http/ngx_http_upstream_module.html#var_upstream_cache_status), [official pinned source](https://github.com/nginx/nginx/tree/release-1.28.0). `protocol-v1.json` is this implementation's finite internal wire definition; the root owns any public contract intake.

Author checks extract a new pristine reference from the pinned archive and preserve fixtures outside production resources. Set `KC_BODY_IO_CHECK_OUTPUT` to a new evidence directory (and optionally `KC_NGINX_REFERENCE` to an existing pristine extraction), then run `python3 tests/author_checks.py`. The serializer extraction compiles only its actual isolated functions, never the full Nginx module.
