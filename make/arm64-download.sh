#!/usr/bin/env bash
set -euo pipefail

cache=${XDG_CACHE_HOME:-"$HOME/.cache"}/orion/arm64
image=$cache/noble-server-cloudimg-arm64-20261215.img
url=https://cloud-images.ubuntu.com/noble/20261215/noble-server-cloudimg-arm64.img
sha256=988fa609ca9078ab9374d7574adb0c86ff108340a1afd24e1131018dcf9fb6c5

verified() {
    [[ $(sha256sum < "$1") == "$sha256  -" ]]
}

mkdir -p "$cache"
if [[ ! -f $image ]] || ! verified "$image"; then
    part=$(mktemp "$cache/download.XXXXXXXX")
    trap 'rm -f -- "$part"' EXIT
    curl --fail --location --proto '=https' --retry 3 --output "$part" "$url"
    verified "$part" || { echo "Ubuntu ARM64 image checksum mismatch" >&2; exit 1; }
    mv -fT -- "$part" "$image"
fi
realpath "$image"
