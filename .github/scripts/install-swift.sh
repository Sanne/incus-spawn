#!/usr/bin/env bash
# Installs the pinned Swift toolchain from swift.org on an Ubuntu 24.04 runner (#3543).
#
#   .github/scripts/install-swift.sh <new directory>
#
# Nothing is unpacked unless the archive matches the SHA-256 pinned here for its architecture.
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

if [ $# -ne 1 ]; then
    echo "usage: $0 <new directory>" >&2
    exit 2
fi
DEST=$1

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

url="https://download.swift.org/swift-$VERSION-release/ubuntu2404$suffix/swift-$VERSION-RELEASE/swift-$VERSION-RELEASE-ubuntu24.04$suffix.tar.gz"
mkdir "$DEST"
archive=$DEST/swift.tar.gz
echo "install-swift: $url"
# A download that crawls below 1 MB/s for 30 s is given up and tried again.
curl -fsSL --proto '=https' --connect-timeout 30 --speed-limit 1000000 --speed-time 30 \
    --retry 5 --retry-all-errors --retry-max-time 600 -o "$archive" "$url"
echo "$sha256  $archive" | sha256sum -c -
tar -xzf "$archive" -C "$DEST" --strip-components=1
rm "$archive"
"$DEST/usr/bin/swift" --version
