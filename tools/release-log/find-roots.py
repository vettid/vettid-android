r"""check-roots.sh's search: reads the NUL-separated tracked paths of the repository given as the argument on stdin and
writes those that hold a Sigstore TrustedRoot (a "tlogs" member, found in the file's text, UTF-8 or UTF-16, with
whitespace removed and \u escapes read, so at any depth and in JSON that does not parse) to stdout, NUL-separated. Skipped:
test source sets (the first source-set segment after a src/: test, test<Variant>, androidTest...) and tools/release-log/.
A tracked file that is missing, not a regular file or unreadable is an error (exit 1)."""
import codecs
import os
import re
import sys

ESCAPE = re.compile(r"\\u([0-9a-fA-F]{4})")


def skipped(rel):
    if rel.startswith("tools/release-log/"):
        return True
    parts = rel.split("/")
    for i, part in enumerate(parts[:-1]):
        if part == "src" and i + 1 < len(parts) - 1:
            s = parts[i + 1]
            return s == "test" or re.fullmatch(r"test[A-Z].*", s) is not None or s.startswith("androidTest")
    return False


def texts(data):
    if data.startswith(codecs.BOM_UTF8):
        data = data[3:]
    yield data.decode("utf-8", errors="replace")
    if b"\x00" in data[:4096]:  # UTF-16, with its BOM or without
        for enc in ("utf-16", "utf-16-le", "utf-16-be"):
            yield data.decode(enc, errors="replace")


def holds_root(data):
    for t in texts(data):
        flat = ESCAPE.sub(lambda m: chr(int(m.group(1), 16)), re.sub(r"\s+", "", t))
        if '"tlogs":' in flat:
            return True
    return False


def main():
    repo = sys.argv[1]
    out = sys.stdout.buffer
    for rel in sys.stdin.buffer.read().decode("utf-8", errors="surrogateescape").split("\0"):
        if not rel or skipped(rel):
            continue
        path = os.path.join(repo, rel)
        if os.path.islink(path) or not os.path.isfile(path):
            print(f"{rel} is tracked but missing, or not a regular file", file=sys.stderr)
            sys.exit(1)
        with open(path, "rb") as f:
            data = f.read()
        if holds_root(data):
            out.write(rel.encode("utf-8", errors="surrogateescape") + b"\0")


if __name__ == "__main__":
    main()
