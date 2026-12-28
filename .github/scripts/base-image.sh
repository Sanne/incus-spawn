#!/bin/bash
# The base image minimal.yaml pins, as CI caches it (#3795).
#
#   .github/scripts/base-image.sh container|vm [arch]
#
# Prints name=value lines for $GITHUB_OUTPUT: the image's url and sha256, the key of its entry in
# the Actions cache, and the file isx's DownloadCache keeps it in. With a file restored there,
# 'isx build' does not download the image. It hashes the file against the pin before every use, and
# downloads the image when the two differ. The arch defaults to this machine's.
set -euo pipefail

yaml=$(dirname "${BASH_SOURCE[0]}")/../../common/src/main/resources/images/minimal.yaml
arch=${2:-$(uname -m)}
case "${1:-}" in
    container) prefix='' ;;
    vm)        prefix=vm_ ;;
    *) echo "usage: $0 container|vm [arch]" >&2; exit 2 ;;
esac

tag=$(sed -n 's/^image_tag: *//p' "$yaml")
url=$(sed -n "s/^${prefix}image_url: *//p" "$yaml")
sha256=$(awk -v map="${prefix}image_sha256:" -v arch="$arch:" \
    '$0 == map { f = 1; next } /^[^ ]/ { f = 0 } f && $1 == arch { print $2 }' "$yaml")
if [ -z "$tag" ] || [ -z "$url" ] || [[ ! $sha256 =~ ^[0-9a-f]{64}$ ]]; then
    echo "::error::base-image.sh: no image_tag, ${prefix}image_url or ${prefix}image_sha256 for $arch in $yaml" >&2
    exit 1
fi
url=${url//\{tag\}/$tag}
url=${url//\{arch\}/$arch}
# DownloadCache.cacheFilename: the SHA-256 of the URL, then the URL's last segment
name=$(printf %s "$url" | sha256sum | cut -d' ' -f1)-${url##*/}

echo "url=$url"
echo "sha256=$sha256"
echo "key=base-image-$sha256"
echo "file=$HOME/.cache/incus-spawn/downloads/$name"
