#!/usr/bin/env bash
# Source this file in a dedicated shell. Caller installs EXIT/INT/TERM traps before acquire.
# The caller must supply a private, trusted parent directory; no automatic stale-lock removal.
KC_LOCK_DIR=''
KC_LOCK_ID=''
KC_LOCK_TOKEN=''
KC_LOCK_OWNED=0
kc_lock_acquire() {
  [ "$#" -eq 1 ] && [ -n "$1" ] || return 64
  [ "$KC_LOCK_OWNED" -eq 0 ] || return 64
  KC_LOCK_DIR=$1
  if ! mkdir -- "$KC_LOCK_DIR" 2>/dev/null; then
    return 23
  fi
  KC_LOCK_OWNED=1
  KC_LOCK_ID=$(stat -c '%d:%i' -- "$KC_LOCK_DIR") || return 24
  KC_LOCK_TOKEN=$(cat /proc/sys/kernel/random/uuid) || return 24
  [ -n "$KC_LOCK_TOKEN" ] || return 24
  # noclobber plus a private parent ensures this shell creates its own owner marker.
  ( umask 077; set -C; printf '%s' "$$:$KC_LOCK_TOKEN" > "$KC_LOCK_DIR/owner" ) || return 24
  return 0
}
kc_lock_release() {
  [ "$KC_LOCK_OWNED" -eq 1 ] || return 0
  [ -n "$KC_LOCK_ID" ] && [ -n "$KC_LOCK_TOKEN" ] || return 24
  [ -d "$KC_LOCK_DIR" ] && [ ! -L "$KC_LOCK_DIR" ] || return 24
  [ "$(stat -c '%d:%i' -- "$KC_LOCK_DIR" 2>/dev/null)" = "$KC_LOCK_ID" ] || return 24
  [ -f "$KC_LOCK_DIR/owner" ] && [ ! -L "$KC_LOCK_DIR/owner" ] || return 24
  [ "$(cat -- "$KC_LOCK_DIR/owner" 2>/dev/null)" = "$$:$KC_LOCK_TOKEN" ] || return 24
  rm -- "$KC_LOCK_DIR/owner" || return 24
  rmdir -- "$KC_LOCK_DIR" 2>/dev/null || return 24
  KC_LOCK_OWNED=0
}
