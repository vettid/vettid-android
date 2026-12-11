r"""check-roots.sh's search: reads the NUL-separated tracked paths of the repository given as the argument on stdin and
writes to stdout, NUL-separated, each path that check-roots.sh must compare with vettid.org's roots:
- every release-log/<channel>/trusted_root.json, whatever it holds (a damaged root is still compared, and fails);
- every other file that holds a Sigstore TrustedRoot: a "tlogs" member, found in the file's text (UTF-8 or UTF-16)
  with \u escapes, HTML character references and backslashes before a quote read, and any whitespace between the
  name's closing quote and its colon, so at any depth, in JSON that does not parse, in a Kotlin or Java string
  literal and in an XML resource.
Skipped: test source sets (the first source-set segment after a src/: test, test<Variant>, androidTest...) and the
check's own fixtures, tools/release-log/fixtures/. A tracked file that is missing, not a regular file or unreadable is
an error (exit 1)."""
import codecs
import html
import os
import re
import sys

ESCAPE = re.compile(r"\\u([0-9a-fA-F]{4})")
QUOTE = re.compile(r"\\+\"")
# The member's name, its quotes, then whitespace and the colon. Built from parts so this file does not match itself.
MEMBER = re.compile('"' + "tlo" + 'gs"' + r"\s*:")


def skipped(rel):
    if rel.startswith("tools/release-log/fixtures/"):
        return True
    parts = rel.split("/")
    for i, part in enumerate(parts[:-1]):
        if part == "src" and i + 1 < len(parts) - 1:
            s = parts[i + 1]
            return s == "test" or re.fullmatch(r"test[A-Z].*", s) is not None or s.startswith("androidTest")
    return False


def canonical(rel):
    parts = rel.split("/")
    return len(parts) >= 3 and parts[-1] == "trusted_root.json" and parts[-3] == "release-log"


def texts(data):
    if data.startswith(codecs.BOM_UTF8):
        data = data[3:]
    yield data.decode("utf-8", errors="replace")
    if b"\x00" in data[:4096]:  # UTF-16, with its BOM or without
        for enc in ("utf-16", "utf-16-le", "utf-16-be"):
            yield data.decode(enc, errors="replace")


def read(t):
    """The text with its escapes read, again until nothing changes (an escape may spell another)."""
    for _ in range(8):
        u = QUOTE.sub('"', ESCAPE.sub(lambda m: chr(int(m.group(1), 16)), html.unescape(t)))
        if u == t:
            break
        t = u
    return t


def holds_root(data):
    return any(MEMBER.search(read(t)) for t in texts(data))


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
        if canonical(rel) or holds_root(data):
            out.write(rel.encode("utf-8", errors="surrogateescape") + b"\0")


if __name__ == "__main__":
    main()
