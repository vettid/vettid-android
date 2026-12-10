#!/bin/sh
# check-roots.sh's self-test, over fixtures: a root equal to vettid.org's staging root passes; the same root packaged
# as production's (another channel's), and a root one byte off, fail; an empty roots folder passes.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
t=$(mktemp -d)
trap 'rm -rf "$t"' EXIT
mkdir -p "$t/org/vault/release-log/staging"
cp "$here/fixtures/staging-trusted_root.json" "$t/org/vault/release-log/staging/trusted_root.json"
cp "$here/fixtures/staging-trusted_root.json" "$t/org/vault/release-log/SOURCE.md"
mkdir -p "$t/good/staging" "$t/wrong/production" "$t/off/staging" "$t/none"
cp "$here/fixtures/staging-trusted_root.json" "$t/good/staging/trusted_root.json"
cp "$here/fixtures/staging-trusted_root.json" "$t/wrong/production/trusted_root.json"
{ cat "$here/fixtures/staging-trusted_root.json"; printf ' '; } > "$t/off/staging/trusted_root.json"
sh "$here/check-roots.sh" "$t/org" "$t/good" >/dev/null || { echo "self-test: the staging root is refused" >&2; exit 1; }
sh "$here/check-roots.sh" "$t/org" "$t/none" >/dev/null || { echo "self-test: no root is refused" >&2; exit 1; }
if sh "$here/check-roots.sh" "$t/org" "$t/wrong" 2>/dev/null; then echo "self-test: another channel's root passes" >&2; exit 1; fi
if sh "$here/check-roots.sh" "$t/org" "$t/off" 2>/dev/null; then echo "self-test: a root one byte off passes" >&2; exit 1; fi
echo "check-roots.sh passes vettid.org's root and refuses another channel's and one byte off"
