#!/bin/sh
# /tunnel/wg.conf: keys and peer (wg setconf); TUNNEL_ADDRESS: this side, for example 10.77.1.2/30;
# PEER and ENDPOINT only on the shop's side, which opens the line.
set -u
ip link del wg0 2>/dev/null
ip link add wg0 type wireguard && wg setconf wg0 /tunnel/wg.conf && ip addr add "$TUNNEL_ADDRESS" dev wg0 &&
  ip link set wg0 mtu 1380 up || { echo "the line could not be set up (WireGuard missing in this system?)"; sleep 30; exit 1; }
if [ -n "${ENDPOINT:-}" ]; then
  # The name is looked up again while the line is down: the shop may start without internet, addresses may change.
  ( while :; do
      last=$(wg show wg0 latest-handshakes | awk '{print $2}')
      [ $(( $(date +%s) - ${last:-0} )) -lt 180 ] ||
        wg set wg0 peer "$PEER" endpoint "$ENDPOINT" persistent-keepalive 25 2>/dev/null
      sleep 20
    done ) &
fi
exec nginx -g 'daemon off;'
