#!/bin/bash
# check-roots.sh's self-test, over fixtures in throwaway repositories. Pass: vettid.org's staging root packaged as
# staging's (beside a tracked file whose name has a space and a newline), none, and one in a test source set (test,
# testFull, androidTest). Fail, each for its own reason: the same root packaged as production's (another channel's), one
# byte off, a root outside release-log/<channel>/trusted_root.json (in a path with a space, with no extension, as .txt,
# with a newline before its "tlogs" colon, with its key written as an escape, in UTF-16, under a nested channel, in a main
# source set's src/test/ folder, inside another JSON object), a tracked symbolic link, a tracked file that is missing,
# and a repository git cannot list.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
root="$here/fixtures/staging-trusted_root.json"
t=$(mktemp -d)
trap 'rm -rf "$t"' EXIT
mkdir -p "$t/org/vault/release-log/staging"
cp "$root" "$t/org/vault/release-log/staging/trusted_root.json"
# case_repo <name> <path in the repository> [off|newline|escaped|utf16]: a repository holding the root at that path, one
# byte off, with a newline before the "tlogs" colon, with the key's t written \u0074, or in UTF-16.
case_repo() {
    d="$t/$1"
    mkdir -p "$d/$(dirname "$2")"
    case "${3:-}" in
        off) { cat "$root"; printf ' '; } > "$d/$2" ;;
        newline) sed 's/"tlogs":/"tlogs"\n:/' "$root" > "$d/$2" ;;
        escaped) sed 's/"tlogs":/"\\u0074logs":/' "$root" > "$d/$2" ;;
        utf16) iconv -f UTF-8 -t UTF-16 "$root" > "$d/$2" ;;
        *) cp "$root" "$d/$2" ;;
    esac
    git -C "$d" init -q && git -C "$d" add -A
}
mkdir -p "$t/none" && git -C "$t/none" init -q
case_repo good core/attestation/src/main/resources/release-log/staging/trusted_root.json
printf 'notes\n' > "$t/good/a name with a space and
a newline.txt"
git -C "$t/good" add -A
case_repo test core/attestation/src/test/resources/somewhere/root.json
case_repo testfull app/src/testFull/resources/root.json
case_repo androidtest app/src/androidTest/assets/root.json
case_repo wrong core/attestation/src/main/resources/release-log/production/trusted_root.json
case_repo off core/attestation/src/main/resources/release-log/staging/trusted_root.json off
case_repo elsewhere app/src/staging/resources/root.json
case_repo spaced "app/src/main/assets/my root.json"
case_repo noext app/src/main/res/raw/trusted_root
case_repo txt core/attestation/src/main/resources/release-log/staging/trusted_root.txt
case_repo newline app/src/main/assets/a.json newline
case_repo escaped app/src/main/assets/b.json escaped
case_repo utf16 app/src/main/assets/c.json utf16
case_repo nested core/attestation/src/main/resources/release-log/production/staging/trusted_root.json
case_repo maintest app/src/main/resources/src/test/root.json
case_repo link core/attestation/src/main/resources/release-log/staging/trusted_root.json
mkdir -p "$t/link/app/src/main/assets"
ln -s ../../../../core/attestation/src/main/resources/release-log/staging/trusted_root.json "$t/link/app/src/main/assets/link.json"
git -C "$t/link" add -A
case_repo wrapped app/src/main/assets/w.json
python3 -I -c 'import json,sys; p=sys.argv[1]; r=json.load(open(p)); json.dump({"root": r}, open(p, "w"))' "$t/wrapped/app/src/main/assets/w.json"
git -C "$t/wrapped" add -A
case_repo gone core/attestation/src/main/resources/release-log/staging/trusted_root.json
rm "$t/gone/core/attestation/src/main/resources/release-log/staging/trusted_root.json"
mkdir -p "$t/notrepo/release-log/staging" && cp "$root" "$t/notrepo/release-log/staging/x.json"
if ! bash "$here/check-roots.sh" "$t/org" "$t/good" | grep -q '^1 packaged'; then
    echo "self-test: good does not count its one root" >&2
    exit 1
fi
for c in none test testfull androidtest; do
    bash "$here/check-roots.sh" "$t/org" "$t/$c" >/dev/null || { echo "self-test: $c is refused" >&2; exit 1; }
done
# refused <name> <its own message>: the case fails, saying that.
refused() {
    if out=$(bash "$here/check-roots.sh" "$t/org" "$t/$1" 2>&1); then echo "self-test: $1 passes" >&2; exit 1; fi
    case "$out" in
        *"$2"*) ;;
        *) echo "self-test: $1 refused for another reason: $out" >&2; exit 1 ;;
    esac
}
refused wrong "core/attestation/src/main/resources/release-log/production/trusted_root.json is not, byte for byte, a file of vettid.org vault/release-log/production/"
refused off "core/attestation/src/main/resources/release-log/staging/trusted_root.json is not, byte for byte"
refused elsewhere "app/src/staging/resources/root.json is a TrustedRoot outside"
refused spaced "app/src/main/assets/my root.json is a TrustedRoot outside"
refused noext "app/src/main/res/raw/trusted_root is a TrustedRoot outside"
refused txt "release-log/staging/trusted_root.txt is a TrustedRoot outside"
refused newline "app/src/main/assets/a.json is a TrustedRoot outside"
refused escaped "app/src/main/assets/b.json is a TrustedRoot outside"
refused utf16 "app/src/main/assets/c.json is a TrustedRoot outside"
refused nested "release-log/production/staging/trusted_root.json is a TrustedRoot outside"
refused maintest "app/src/main/resources/src/test/root.json is a TrustedRoot outside"
refused link "app/src/main/assets/link.json is tracked but missing, or not a regular file"
refused wrapped "app/src/main/assets/w.json is a TrustedRoot outside"
refused gone "release-log/staging/trusted_root.json is tracked but missing"
refused notrepo "not a git repository"
echo "check-roots.sh passes vettid.org's root and refuses another channel's, one byte off, out of place, missing and unlisted"
