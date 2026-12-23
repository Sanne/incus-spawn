#!/usr/bin/env bash
# Installs the pinned Swift toolchain from swift.org on an Ubuntu 24.04 runner (#3543).
#
#   .github/scripts/install-swift.sh <new directory> <archive directory>
#   .github/scripts/install-swift.sh cache-key
#
# The archive directory is the one CI keeps in actions/cache: an archive found there is used in
# place of the download, and a downloaded one is left there. Nothing is unpacked unless the archive,
# cached or downloaded, matches the SHA-256 pinned here for its architecture on this run.
# cache-key prints the key for that directory: the version, platform, architecture and SHA-256.
# swift.org publishes a signature beside each archive and no checksum, so a bump takes both sums
# from archives whose signature it checked:
#
#   curl -fsSLO <archive URL> -O <archive URL>.sig
#   curl -fsSL --compressed https://www.swift.org/keys/all-keys.asc | gpg --import
#   gpg --status-fd 1 --verify <archive>.sig <archive>    # VALIDSIG <SIGNING_KEY>
#   sha256sum <archive>
#
# SIGNING_KEY is the Swift 6.x release key, the one Docker's official Swift image pins too:
#   52BB7E3DE28A71BE22EC05FFEF80A866B47A981F
set -euo pipefail

VERSION=6.1.3
SHA256_X86_64=f19a228960e1d8174db796dcea3defe6963b588af45fa3ddf0412adbe4b7bb84
SHA256_AARCH64=505a78ae4a53c68f5f546baa8791a9fc75dd2bcf2e0adb0cb50c164347586779

if [ $# -ne 2 ] && [ "$*" != cache-key ]; then
    echo "usage: $0 <new directory> <archive directory> | cache-key" >&2
    exit 2
fi

codename=$(. /etc/os-release && echo "${VERSION_CODENAME:-}")
if [ "$codename" != noble ]; then
    echo "::error::install-swift: the pinned Swift is noble's build, and this runner is '$codename'" >&2
    exit 1
fi
case "$(uname -m)" in
    x86_64)  suffix=""         sha256=$SHA256_X86_64 ;;
    aarch64) suffix="-aarch64" sha256=$SHA256_AARCH64 ;;
    *) echo "::error::install-swift: no Swift is pinned for $(uname -m)" >&2; exit 1 ;;
esac

name=swift-$VERSION-RELEASE-ubuntu24.04$suffix.tar.gz

if [ "$1" = cache-key ]; then
    echo "swift-$VERSION-ubuntu24.04-$(uname -m)-$sha256"
    exit 0
fi
DEST=$1
archive=$2/$name

matches_pin() {
    echo "$sha256  $1" | sha256sum -c -
}

mkdir "$DEST"
mkdir -p "$2"
if [ -f "$archive" ] && ! matches_pin "$archive"; then
    echo "::warning::install-swift: the cached $name does not match its pinned SHA-256; downloading it again" >&2
    rm "$archive"
fi
if [ -f "$archive" ]; then
    echo "install-swift: using the cached $name"
else
    url="https://download.swift.org/swift-$VERSION-release/ubuntu2404$suffix/swift-$VERSION-RELEASE/$name"
    echo "install-swift: $url"
    # A download that crawls below 1 MB/s for 30 s is given up and tried again.
    curl -fsSL --proto '=https' --connect-timeout 30 --speed-limit 1000000 --speed-time 30 \
        --retry 5 --retry-all-errors --retry-max-time 600 -o "$archive.part" "$url"
    # Checked before it takes the name CI caches, so only a verified archive ever has it.
    matches_pin "$archive.part"
    mv "$archive.part" "$archive"
fi
tar -xzf "$archive" -C "$DEST" --strip-components=1
"$DEST/usr/bin/swift" --version
