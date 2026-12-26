#!/usr/bin/env bash
# Installs the pinned copr-cli that release.yml publishes to COPR with (#3808).
#
#   .github/copr-cli/install.sh <new directory>     then run <new directory>/bin/copr-cli
#
# wheels.txt and sdists.txt list every package that is installed, each with its sha256, and pip
# refuses any other file. Building a source package runs its code, and pip would by default fetch
# the newest setuptools and wheel for that, which no hash in a requirements file covers. So the
# wheels go in first, and the two source packages are built with the setuptools and wheel among them.
set -euo pipefail

[ $# -eq 1 ] || { echo "usage: install.sh <new directory>" >&2; exit 2; }
HERE="$(cd "$(dirname "$0")" && pwd)"
VENV=$1
[ ! -e "$VENV" ] || { echo "install.sh: $VENV already exists" >&2; exit 1; }

python3 -m venv "$VENV"
pip_install() {
    "$VENV/bin/python" -m pip --isolated --disable-pip-version-check install --quiet --no-cache-dir \
        --require-hashes --no-deps "$@"
}
pip_install --only-binary :all: -r "$HERE/wheels.txt"
pip_install --no-binary :all: --no-build-isolation -r "$HERE/sdists.txt"
# --no-deps installs a list that misses a package without a word; this names it.
"$VENV/bin/python" -m pip --isolated --disable-pip-version-check check
"$VENV/bin/copr-cli" --version
