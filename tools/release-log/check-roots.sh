#!/bin/bash
# The release log check's packaged TrustedRoots (ANDROID-PLAN §4 "The release log check", "CI"). Every file the
# repository tracks (whatever its name or extension), outside test sources and tools/release-log/, that holds a
# Sigstore TrustedRoot (a JSON "tlogs" member) must be <...>/release-log/<channel>/trusted_root.json and, byte for
# byte, a file of vettid.org vault/release-log/<channel>/ on master. A tracked file that is missing fails too.
# Usage: check-roots.sh <vettid.org checkout> <this repository>.
set -euo pipefail
org=$1
repo=$2
n=0
while IFS= read -r -d '' rel; do
    case "$rel" in
        */src/test/* | */src/androidTest/* | tools/release-log/*) continue ;;
    esac
    f="$repo/$rel"
    if [ ! -f "$f" ]; then
        echo "$rel is tracked but missing" >&2
        exit 1
    fi
    grep -qsaE '"tlogs"[[:space:]]*:' -- "$f" || continue
    case "$rel" in
        release-log/*/trusted_root.json | */release-log/*/trusted_root.json) ;;
        *) echo "$rel is a TrustedRoot outside release-log/<channel>/trusted_root.json" >&2; exit 1 ;;
    esac
    channel=$(basename "$(dirname "$rel")")
    found=no
    for g in "$org/vault/release-log/$channel"/*; do
        if [ -f "$g" ] && cmp -s -- "$f" "$g"; then found=yes; fi
    done
    if [ "$found" != yes ]; then
        echo "$rel is not, byte for byte, a file of vettid.org vault/release-log/$channel/" >&2
        exit 1
    fi
    n=$((n + 1))
done < <(git -C "$repo" ls-files -z)
echo "$n packaged release log root(s), each a file of vettid.org vault/release-log/<channel>/"
