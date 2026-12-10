#!/bin/sh
# The release log check's packaged TrustedRoots (ANDROID-PLAN §4 "The release log check", "CI"). Every file the
# repository tracks as JSON that is a Sigstore TrustedRoot (its media type, or a "tlogs" member), outside test sources and
# tools/release-log/fixtures, must be <...>/release-log/<channel>/trusted_root.json and, byte for byte, a file of
# vettid.org vault/release-log/<channel>/ on master. Usage: check-roots.sh <vettid.org checkout> <this repository>.
set -eu
org=$1
repo=$2
n=0
for rel in $(git -C "$repo" ls-files -- "*.json"); do
    case "$rel" in
        */src/test/* | */src/androidTest/* | tools/release-log/fixtures/*) continue ;;
    esac
    f="$repo/$rel"
    [ -f "$f" ] || continue
    grep -qs -e 'vnd.dev.sigstore.trustedroot' -e '"tlogs"' "$f" || continue
    case "$rel" in
        */release-log/*/trusted_root.json) ;;
        *) echo "$rel is a TrustedRoot outside release-log/<channel>/trusted_root.json" >&2; exit 1 ;;
    esac
    channel=$(basename "$(dirname "$rel")")
    found=no
    for g in "$org/vault/release-log/$channel"/*; do
        if [ -f "$g" ] && cmp -s "$f" "$g"; then found=yes; fi
    done
    if [ "$found" != yes ]; then
        echo "$rel is not, byte for byte, a file of vettid.org vault/release-log/$channel/" >&2
        exit 1
    fi
    n=$((n + 1))
done
echo "$n packaged release log root(s), each a file of vettid.org vault/release-log/<channel>/"
