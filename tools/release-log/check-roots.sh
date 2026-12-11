#!/bin/bash
# The release log check's packaged TrustedRoots (ANDROID-PLAN §4 "The release log check", "CI"). Every tracked
# release-log/<channel>/trusted_root.json, whatever it holds, and every other tracked file that holds a Sigstore
# TrustedRoot (whatever its name or extension; find-roots.py says how it is found), outside test source sets and
# tools/release-log/fixtures/, must be <...>/release-log/<channel>/trusted_root.json and, byte for byte, a file of
# vettid.org vault/release-log/<channel>/ on master. A tracked file that is missing or unreadable fails too.
# Archives (jar, aar, zip, gzip) are not opened: what an APK carries is the APK check's (README "Release log pins").
# Usage: check-roots.sh <vettid.org checkout> <this repository>.
set -euo pipefail
org=$1
repo=$2
here=$(cd "$(dirname "$0")" && pwd)
list=$(mktemp)
roots=$(mktemp)
trap 'rm -f "$list" "$roots"' EXIT
git -C "$repo" ls-files -z > "$list" # a failure here fails the check (set -e)
python3 -I "$here/find-roots.py" "$repo" < "$list" > "$roots" # NUL-separated paths to compare; fails on any error
n=0
while IFS= read -r -d '' rel; do
    case "$rel" in
        release-log/*/trusted_root.json | */release-log/*/trusted_root.json) ;;
        *) echo "$rel is a TrustedRoot outside release-log/<channel>/trusted_root.json" >&2; exit 1 ;;
    esac
    dir=$(dirname "$rel")
    if [ "$(basename "$(dirname "$dir")")" != release-log ]; then
        echo "$rel is a TrustedRoot outside release-log/<channel>/trusted_root.json" >&2
        exit 1
    fi
    channel=$(basename "$dir")
    found=no
    for g in "$org/vault/release-log/$channel"/*; do
        if [ -f "$g" ] && cmp -s -- "$repo/$rel" "$g"; then found=yes; fi
    done
    if [ "$found" != yes ]; then
        echo "$rel is not, byte for byte, a file of vettid.org vault/release-log/$channel/" >&2
        exit 1
    fi
    n=$((n + 1))
done < "$roots"
echo "$n packaged release log root(s), each a file of vettid.org vault/release-log/<channel>/"
