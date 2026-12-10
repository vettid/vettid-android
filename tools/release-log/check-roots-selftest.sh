#!/bin/bash
# check-roots.sh's self-test, over fixtures in throwaway repositories: vettid.org's staging root packaged as staging's
# passes, as does none (and one in test sources); the same root packaged as production's (another channel's), a root one
# byte off, a root outside release-log/<channel>/trusted_root.json (in a path with a space, with no extension, as .txt),
# and a tracked file that is missing fail.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
root="$here/fixtures/staging-trusted_root.json"
t=$(mktemp -d)
trap 'rm -rf "$t"' EXIT
mkdir -p "$t/org/vault/release-log/staging"
cp "$root" "$t/org/vault/release-log/staging/trusted_root.json"
# case <name> <path in the repository> [off]: a repository holding the root at that path (one byte off with "off").
case_repo() {
    d="$t/$1"
    mkdir -p "$d/$(dirname "$2")"
    if [ "${3:-}" = off ]; then { cat "$root"; printf ' '; } > "$d/$2"; else cp "$root" "$d/$2"; fi
    git -C "$d" init -q && git -C "$d" add -A
}
mkdir -p "$t/none" && git -C "$t/none" init -q
case_repo good core/attestation/src/main/resources/release-log/staging/trusted_root.json
case_repo test core/attestation/src/test/resources/somewhere/root.json
case_repo wrong core/attestation/src/main/resources/release-log/production/trusted_root.json
case_repo off core/attestation/src/main/resources/release-log/staging/trusted_root.json off
case_repo elsewhere app/src/staging/resources/root.json
case_repo spaced "app/src/main/assets/my root.json"
case_repo noext app/src/main/res/raw/trusted_root
case_repo txt core/attestation/src/main/resources/release-log/staging/trusted_root.txt
case_repo gone core/attestation/src/main/resources/release-log/staging/trusted_root.json
rm "$t/gone/core/attestation/src/main/resources/release-log/staging/trusted_root.json"
for c in good none test; do
    bash "$here/check-roots.sh" "$t/org" "$t/$c" >/dev/null || { echo "self-test: $c is refused" >&2; exit 1; }
done
for c in wrong off elsewhere spaced noext txt gone; do
    if bash "$here/check-roots.sh" "$t/org" "$t/$c" 2>/dev/null; then echo "self-test: $c passes" >&2; exit 1; fi
done
echo "check-roots.sh passes vettid.org's root and refuses another channel's, one byte off, out of place and missing"
