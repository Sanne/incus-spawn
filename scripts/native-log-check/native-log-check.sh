#!/bin/sh
# Builds NativeLogCheck into a native image with the jars of the CLI's native build, smallrye's
# HostName and its native substitution among them, and runs it both ways (#3030).
# Its protected run must get the host name on a virtual thread, as the first log record made on
# one does, and isx mcp handles every tool call on one; its unprotected run must fail, or the
# check no longer meets what LogHostName prevents.
#
# Usage: scripts/native-log-check/native-log-check.sh <cli native-image-source-jar lib dir>
# Needs GraalVM's native-image and javac on the PATH.
set -eu

lib=${1:?usage: native-log-check.sh <native-image-source-jar lib dir>}
here=$(cd "$(dirname "$0")" && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

cp=$(ls "$lib"/dev.incusspawn.incus-spawn-common-*.jar "$lib"/io.smallrye.common.smallrye-common-*.jar | paste -sd: -)
javac -d "$work/classes" -cp "$cp" "$here/NativeLogCheck.java"
native-image -cp "$work/classes:$cp" -Ob -o "$work/native-log-check" NativeLogCheck > "$work/build.log" 2>&1 \
    || { cat "$work/build.log"; exit 1; }

"$work/native-log-check" || { echo "LogHostName.set() did not let a native image get the host name on a virtual thread"; exit 1; }
# Only GraalVM's refusal counts: another error would hide that the failure went away
if unprotected=$("$work/native-log-check" --unprotected); then
    echo "Without LogHostName.set() the native image got the host name on a virtual thread too: the check no longer meets the failure it guards against"
    exit 1
fi
echo "$unprotected"
case $unprotected in
    *"StackValue must not be used in a virtual thread"*) ;;
    *) echo "Without LogHostName.set() asking for the host name failed for another reason than GraalVM's StackValue refusal"; exit 1 ;;
esac
echo "native-log-check: passed"
