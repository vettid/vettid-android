#!/bin/sh
# The release log check's packaged TrustedRoots (ANDROID-PLAN §4 "The release log check", "CI"): each
# <roots>/<channel>/trusted_root.json must be, byte for byte, a file of vettid.org vault/release-log/<channel>/
# on master. Usage: check-roots.sh <vettid.org checkout> <roots dir>. No root packaged yet: nothing to check.
set -eu
org=$1
roots=$2
n=0
for f in "$roots"/*/trusted_root.json; do
    [ -e "$f" ] || continue
    channel=$(basename "$(dirname "$f")")
    found=no
    for g in "$org/vault/release-log/$channel"/*; do
        if [ -f "$g" ] && cmp -s "$f" "$g"; then found=yes; fi
    done
    if [ "$found" != yes ]; then
        echo "$f is not, byte for byte, a file of vettid.org vault/release-log/$channel/" >&2
        exit 1
    fi
    n=$((n + 1))
done
echo "$n packaged release log root(s), each a file of vettid.org vault/release-log/<channel>/"
