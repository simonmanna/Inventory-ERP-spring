#!/bin/sh
# The second disk, seen from inside a PostgreSQL container. Called by compose.yml and `axen-shop`.
#
#   $DISK/shop-id            whose disk this is; without it nothing is written (the disk is not plugged in)
#   $DISK/current            the chain in use
#   $DISK/chain-<time>/log   every change, written as it happens
#   $DISK/chain-<time>/full-<time>   a full copy of the database
#
# A chain is one unbroken history: a full copy plus the log after it gives any later moment. A restore or an undone
# update starts a new history, and so a new chain.
set -eu
SLOT=shop_log
say() { echo "$(date -u +%FT%TZ) $*"; }
present() { [ "$(cat "$DISK/shop-id" 2>/dev/null)" = "$SHOP_ID" ]; }
need() { present || { say "the second disk is not connected"; exit 3; }; }
# the newest full copies last, over all chains
copies() { ls -d "$DISK"/chain-*/full-*Z 2>/dev/null | awk -F/ '{print $NF, $0}' | sort | cut -d' ' -f2; }
pick() {  # the newest full copy from before a moment (UTC), or the newest of all
  limit=$(echo "$1" | tr -d ' :-' | sed 's/^\(.\{8\}\)\(.*\)/\1T\2Z/')
  copies | while read -r d; do n=${d##*/full-}
    if [ -z "$1" ] || [ "$(printf '%s\n%s\n' "$n" "$limit" | sort | head -1)" = "$n" ]; then echo "$d"; fi; done | tail -1
}

case "${1:-}" in
follow)
  trap 'kill $(jobs -p) 2>/dev/null; exit 0' TERM INT
  while :; do
    if present && [ -s "$DISK/current" ]; then
      to="$DISK/$(cat "$DISK/current")/log"
      pg_receivewal -D "$to" --slot="$SLOT" --create-slot --if-not-exists &&
        say "writing the log to $to" && { pg_receivewal -D "$to" --slot="$SLOT" --synchronous --no-loop & wait $! || true; }
    fi
    sleep 5 & wait $! || true
  done ;;

new-chain)   # the `log` container must be stopped
  need
  c=chain-$(date -u +%Y%m%dT%H%M%SZ)
  mkdir -p "$DISK/$c/log"
  pg_receivewal --slot="$SLOT" --drop-slot 2>/dev/null || true
  pg_receivewal --slot="$SLOT" --create-slot
  echo "$c" > "$DISK/current.part"; sync; mv "$DISK/current.part" "$DISK/current"
  say "new chain $c" ;;

full)
  need
  chain="$DISK/$(cat "$DISK/current")"
  rm -rf "$chain"/full-*.part
  p="$chain/full-new.part"
  pg_basebackup -D "$p" -Ft -z -X stream -c fast --no-password
  for f in "$p"/*.tar.gz; do gzip -t "$f"; done
  # Named after the moment it was complete: it can be used for any moment from then on.
  t="$chain/full-$(date -u +%Y%m%dT%H%M%SZ)"
  sync; mv "$p" "$t"; touch "$t"; sync
  say "full copy $t ($(du -sh "$t" | cut -f1))"
  # Keep the newest copies of this chain and the log from the oldest of them. Older chains go when this one is complete.
  n=$(ls -d "$chain"/full-* | wc -l)
  if [ "$n" -ge "$KEEP_COPIES" ]; then
    ls -d "$chain"/full-* | head -n $((n - KEEP_COPIES)) | while read -r d; do rm -rf "$d"; done
    oldest=$(ls -d "$chain"/full-* | head -1)
    first=$(tar -xOzf "$oldest/base.tar.gz" backup_label | sed -n 's/^START WAL LOCATION: .*(file \([0-9A-F]*\)).*/\1/p')
    [ -n "$first" ] && pg_archivecleanup "$chain/log" "$first"
    for d in "$DISK"/chain-*; do [ "$d" = "$chain" ] || rm -rf "$d"; done
  fi ;;

age)   # seconds since the newest full copy
  need
  last=$(copies | tail -1)
  [ -n "$last" ] || { echo 999999999; exit 0; }
  echo $(( $(date +%s) - $(stat -c %Y "$last") )) ;;

pick) need; pick "${2:-}" ;;

restore)   # /new: an empty directory; $2: a moment (UTC, 2027-01-02 15:04:05) or nothing for the last one
  need
  at=${2:-}
  from=$(pick "$at")
  [ -n "$from" ] || { say "there is no full copy from before that moment"; exit 4; }
  say "restoring from $from"
  tar -xzf "$from/base.tar.gz" -C /new
  tar -xzf "$from/pg_wal.tar.gz" -C /new/pg_wal
  rm -rf /new/shop-restore; mkdir /new/shop-restore
  first=$(sed -n 's/^START WAL LOCATION: .*(file \([0-9A-F]*\)).*/\1/p' /new/backup_label)
  for f in "${from%/*}"/log/*; do
    [ -f "$f" ] || continue
    [ "$(printf '%s\n%s\n' "$first" "${f##*/}" | sort | head -1)" = "$first" ] && cp "$f" /new/shop-restore/
  done
  sed -i '/^restore_command\|^recovery_target/d' /new/postgresql.auto.conf
  {
    # the last piece of the log is unfinished and is called .partial
    echo "restore_command = 'cp \"shop-restore/%f\" \"%p\" 2>/dev/null || cp \"shop-restore/%f.partial\" \"%p\" 2>/dev/null'"
    echo "recovery_target_timeline = 'current'"
    if [ -n "$at" ]; then
      echo "recovery_target_time = '$at+00'"
      echo "recovery_target_action = 'promote'"
    fi
  } >> /new/postgresql.auto.conf
  touch /new/recovery.signal
  chmod 700 /new
  sync ;;
*) echo "follow | new-chain | full | age | pick [moment] | restore [moment]"; exit 2 ;;
esac
