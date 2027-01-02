#!/usr/bin/env bash
# Sets up a shop's own server on one computer (Ubuntu 24.04 or Debian 12/13, 64 bit). Run it from the unpacked package.
#
#   sudo ./install.sh --address 192.168.1.10 --disk /mnt/axen/second --timezone Africa/Juba [--name shop.example.com]
#   sudo ./install.sh --restore /mnt/axen/second          a new computer, from the second disk of the old one
#
#   --address   the fixed address of this computer in the shop network
#   --disk      where the second disk is mounted: a folder of its own inside a folder that always exists
#   --dir       where everything is kept (default /srv/axen-shop)
#   --features  the program's ENABLE_* switches, one file with lines NAME=value (optional)
# Testing only: --same-disk, --no-timer, --http-port, --https-port, --api-port, --bind, --project
set -euo pipefail
cd "$(dirname "$(readlink -f "$0")")"
say() { echo "== $*"; }
die() { echo "STOPPED: $*" >&2; exit 1; }
DIR=/srv/axen-shop ADDRESS='' NAME='' DISK='' ZONE='' RESTORE='' SAME=no TIMER=yes HTTP=80 HTTPS=443 API=3001 BIND=0.0.0.0
PROJECT=axen-shop FEATURES=''
while [ $# -gt 0 ]; do
  case "$1" in
    --address) ADDRESS=$2; shift ;; --name) NAME=$2; shift ;; --disk) DISK=$2; shift ;; --timezone) ZONE=$2; shift ;;
    --dir) DIR=$2; shift ;; --features) FEATURES=$2; shift ;; --restore) RESTORE=yes; DISK=$2; shift ;;
    --http-port) HTTP=$2; shift ;; --https-port) HTTPS=$2; shift ;; --api-port) API=$2; shift ;; --bind) BIND=$2; shift ;;
    --project) PROJECT=$2; shift ;; --same-disk) SAME=yes ;; --no-timer) TIMER=no ;;
    *) sed -n '2,12p' "$0" | sed 's/^# \{0,1\}//'; exit 2 ;;
  esac; shift
done

say "checking this computer"
[ "$(id -u)" = 0 ] || die "run this with sudo"
[ "$(uname -m)" = x86_64 ] || die "this package is for 64-bit Intel/AMD computers"
for c in docker openssl curl flock; do command -v $c >/dev/null || die "$c is missing"; done
docker compose version --short | awk -F. '{sub(/^v/,"",$1); exit !($1>2 || ($1==2 && $2>=20))}' || die "docker compose 2.20 or newer is needed"
[ ! -e "$DIR/shop.env" ] || die "$DIR is already set up; for a new version use: axen-shop update"
[ ! -d "$DIR" ] || [ -z "$(ls -A "$DIR")" ] || die "$DIR is not empty"
RAM=$(awk '/MemTotal/{print int($2/1024)}' /proc/meminfo)
[ "$RAM" -ge 7500 ] || die "8 GB of memory is the minimum, this computer has $RAM MB"
[ "$RAM" -ge 15000 ] || say "WARNING: 16 GB of memory is recommended, this computer has $RAM MB"
[ -n "$DISK" ] || die "--disk is missing"
DISK=$(realpath -m "$DISK"); PARENT=$(dirname "$DISK"); [ "$PARENT" != / ] || die "--disk needs a folder inside a folder, for example /mnt/axen/second"
mkdir -p "$(dirname "$DIR")"
if [ $SAME = no ]; then
  mountpoint -q "$DISK" || die "$DISK is not a mounted disk"
  [ "$(stat -c %d "$DISK")" != "$(stat -c %d "$(dirname "$DIR")")" ] || die "$DISK is on the same disk as $DIR"
fi
[ "$(df --output=avail -m "$(dirname "$DIR")" | tail -1)" -gt 15000 ] || [ $SAME = yes ] || die "15 GB of free room is needed"
[ "$(date +%Y)" -ge 2027 ] || die "the clock of this computer is wrong: $(date)"
for p in "$HTTP" "$HTTPS" "$API"; do [ -z "$(ss -ltnH "sport = :$p")" ] || die "port $p is already in use"; done
say "checking the package"
sha256sum -c --quiet SHA256SUMS || die "the package is damaged"
VERSION=$(cat VERSION)

umask 077
if [ -n "$RESTORE" ]; then
  [ -s "$DISK/axen-shop/settings.enc" ] || die "no shop server was saved on $DISK"
  if [ -z "${RECOVERY:-}" ]; then read -r -s -p "Recovery password (on paper, from the first installation): " RECOVERY; echo; fi
  export RECOVERY; mkdir -p "$DIR"
  openssl enc -d -aes-256-cbc -pbkdf2 -iter 600000 -pass env:RECOVERY -in "$DISK/axen-shop/settings.enc" 2>/dev/null | tar -xz -C "$DIR" 2>/dev/null ||
    { rm -rf "$DIR"; die "the recovery password is not right"; }
  OLD=$(sed -n 's/^VERSION=//p' "$DIR/shop.env")
  [ "$OLD" = "$VERSION" ] || { rm -rf "$DIR"; die "the saved server had version $OLD: run $DISK/axen-shop/version/$OLD/install.sh"; }
  sed -i "s#^SHOP_DIR=.*#SHOP_DIR=$DIR#; s#^BACKUP_PARENT=.*#BACKUP_PARENT=$PARENT#; s#^BACKUP_NAME=.*#BACKUP_NAME=$(basename "$DISK")#
    s#^VERSION_BEFORE=.*#VERSION_BEFORE=#; s#^HTTP_PORT=.*#HTTP_PORT=$HTTP#; s#^HTTPS_PORT=.*#HTTPS_PORT=$HTTPS#; s#^API_PORT=.*#API_PORT=$API#
    s#^SHOP_PROJECT=.*#SHOP_PROJECT=$PROJECT#; s#^BIND=.*#BIND=$BIND#; s#^SAME_DISK=.*#SAME_DISK=$SAME#
    s#^HTTPS_SUFFIX=.*#HTTPS_SUFFIX=$([ "$HTTPS" = 443 ] || echo ":$HTTPS")#
    s#^DB_MEMORY=.*#DB_MEMORY=${DB_MEMORY:-$((RAM / 8))MB}#; s#^API_MEMORY=.*#API_MEMORY=${API_MEMORY:-$((RAM * 45 / 100))m}#" "$DIR/shop.env"
  ADDRESS=$(sed -n 's/^SHOP_ADDRESS=//p' "$DIR/shop.env")
  [ "$BIND" != 0.0.0.0 ] || [[ "$(ip -o addr)" == *"inet $ADDRESS/"* ]] ||
    { rm -rf "$DIR"; die "give this computer the address of the old one first: $ADDRESS"; }
else
  [[ $ADDRESS =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]] || die "--address is missing"
  [ "$BIND" != 0.0.0.0 ] || [[ "$(ip -o addr)" == *"inet $ADDRESS/"* ]] || die "$ADDRESS is not an address of this computer"
  [ -n "$ZONE" ] && [ -e "/usr/share/zoneinfo/$ZONE" ] || die "--timezone is missing or unknown"
  [ ! -e "$DISK/axen-shop/shop-id" ] || die "$DISK already holds a shop server; to bring it back use --restore"
  NAME=${NAME:-axen-shop.internal}
  secret() { openssl rand -hex "$1"; }
  RECOVERY=$(openssl rand -hex 16 | sed 's/..../&-/g; s/-$//')
  mkdir -p "$DIR"
  cat > "$DIR/shop.env" <<S
# Settings of this shop server. Secret: keep it on this computer. Used by axen-shop and by the program.
SHOP_ID=$(cat /proc/sys/kernel/random/uuid)
SHOP_PROJECT=$PROJECT
SHOP_DIR=$DIR
SHOP_ADDRESS=$ADDRESS
SHOP_NAME=$NAME
VERSION=$VERSION
VERSION_BEFORE=
BACKUP_PARENT=$PARENT
BACKUP_NAME=$(basename "$DISK")
SAME_DISK=$SAME
# full copies kept on the second disk, and how much log may wait on the main disk while the second one is missing
KEEP_COPIES=7
LOG_WAIT_LIMIT=20GB
# shop = certificate of the shop's own authority, renewed by itself; own = axen-shop certificate
CERTIFICATE=shop
# on: the Android app may use http://$ADDRESS inside the shop; off: https only
PLAIN_API=on
# online server: set by axen-shop connect
CONNECTED=no
ONLINE_COPY_CLOCK=false
# encrypted backups there: an rclone remote of type crypt in $DIR/rclone.conf
ONLINE=
BIND=$BIND
HTTP_PORT=$HTTP
HTTPS_PORT=$HTTPS
HTTPS_SUFFIX=$([ "$HTTPS" = 443 ] || echo ":$HTTPS")
API_PORT=$API
DB_MEMORY=${DB_MEMORY:-$((RAM / 8))MB}
API_MEMORY=${API_MEMORY:-$((RAM * 45 / 100))m}
# database logins: owner (changes of the structure), program, log
FLYWAY_USER=erp
FLYWAY_PASSWORD=$(secret 24)
DB_USER=erp_app
DB_PASSWORD=$(secret 24)
LOG_PASSWORD=$(secret 24)
JWT_ACCESS_SECRET=$(secret 48)
JWT_REFRESH_SECRET=$(secret 48)
JWT_POS_SECRET=$(secret 48)
APP_ENCRYPTION_KEY=$(openssl rand -base64 32)
LP_EVIDENCE_KEY=$(secret 32)
METRICS_TOKEN=$(secret 24)
# the recovery password: opens the backups and the saved settings
BACKUP_ENCRYPTION_PASSWORD=$RECOVERY
APP_TIMEZONE=$ZONE
S
  [ -z "$FEATURES" ] || grep -E '^[A-Z_]+=' "$FEATURES" >> "$DIR/shop.env"
fi
cp -R program install.sh "$DIR/"
chmod 755 "$DIR"; chmod -R u=rwX,go=rX "$DIR/program"; chmod 755 "$DIR/program/axen-shop"; chmod 600 "$DIR/shop.env"
umask 022
say "loading the program (a few minutes)"
gzip -dc images.tar.gz | docker load >/dev/null

# The command also works when a power cut came in the middle of an update.
cat > "$DIR/axen-shop" <<S
#!/bin/sh
for d in program program.before; do [ ! -x "$DIR/\$d/axen-shop" ] || exec "$DIR/\$d/axen-shop" "\$@"; done
S
chmod 755 "$DIR/axen-shop"
say "first start (up to ten minutes)"
if [ -n "$RESTORE" ]; then "$DIR/axen-shop" _restore-start; else "$DIR/axen-shop" _first-start; fi

if [ $TIMER = yes ]; then
  ln -sf "$DIR/axen-shop" /usr/local/bin/axen-shop
  sed "s#@DIR@#$DIR#" program/axen-shop-watch.service > /etc/systemd/system/axen-shop-watch.service
  cp program/axen-shop-watch.timer /etc/systemd/system/
  systemctl daemon-reload; systemctl enable --now docker axen-shop-watch.timer
fi
say "ready: https://$ADDRESS   state: http://$ADDRESS/status"
if [ -z "$RESTORE" ]; then
  echo; echo "RECOVERY PASSWORD: $RECOVERY"
  echo "Write it on paper and keep it outside the shop. Without it a broken computer cannot be replaced."
fi
