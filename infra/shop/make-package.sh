#!/usr/bin/env bash
# Packs one version for a USB stick or a download: make-package.sh <version> <api image> <web image> <new folder>
# The images come from the release (.github/workflows/release.yml); the web image must be built with the VITE_ENABLE_*
# switches that match the ENABLE_* switches of the shops that get it.
set -euo pipefail
V=${1:?version}; API=${2:?api image}; WEB=${3:?web image}; OUT=${4:?folder}; HERE=$(dirname "$(readlink -f "$0")")
DB=${DB_IMAGE:-postgres:16-alpine}
[[ $V =~ ^[A-Za-z0-9._-]+$ ]] || { echo "the version may hold letters, digits, dot, dash"; exit 1; }
[ ! -e "$OUT" ] || { echo "$OUT exists already"; exit 1; }
mkdir -p "$OUT"
docker tag "$DB" "axen-shop-db:$V"; docker tag "$API" "axen-shop-api:$V"; docker tag "$WEB" "axen-shop-web:$V"
docker build -q -t "axen-shop-tunnel:$V" -f "$HERE/../docker/Dockerfile.tunnel" "$HERE/../.." >/dev/null
docker save "axen-shop-db:$V" "axen-shop-api:$V" "axen-shop-web:$V" "axen-shop-tunnel:$V" | gzip > "$OUT/images.tar.gz"
cp -R "$HERE/program" "$HERE/online" "$HERE/install.sh" "$OUT/"; echo "$V" > "$OUT/VERSION"
cd "$OUT"; find images.tar.gz program online install.sh VERSION -type f -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS
echo "$OUT: $(du -sh . | cut -f1)"
