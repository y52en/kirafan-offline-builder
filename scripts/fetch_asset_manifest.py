#!/usr/bin/env python3
"""Build assets/offline_assets.tsv from the public KiraFan asset mirror.

The mirror is a public S3 bucket.  Only the Android bundle set (a.b2) and
the CRI audio set (c.r) are needed; the iOS set is ignored.

Output format (one entry per line, UTF-8, no header):
    <size in bytes>\t<s3 key>

At runtime SetupActivity maps:
    Android/<...>  ->  <external files dir>/a.b2/<...>
    CRI/<...>      ->  <external files dir>/c.r/<...>
"""

import os
import sys
import time
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET

BASE_URL = "https://REDACTED/"
PREFIX = "REDACTED/"
NS = "{http://s3.amazonaws.com/doc/2006-03-01/}"
# Python's default User-Agent is rejected by the mirror with 403.
HEADERS = {"User-Agent": "curl/8.0"}

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT_PATH = os.path.join(ROOT, "assets", "offline_assets.tsv")


def list_prefix(prefix):
    """Yield (key, size, etag) for every object under prefix."""
    token = None
    while True:
        query = "?list-type=2&prefix=" + urllib.parse.quote(prefix) + "&max-keys=1000"
        if token:
            query += "&continuation-token=" + urllib.parse.quote(token)
        req = urllib.request.Request(BASE_URL + query, headers=HEADERS)
        with urllib.request.urlopen(req, timeout=60) as resp:
            root = ET.fromstring(resp.read())
        for item in root.findall(NS + "Contents"):
            yield (
                item.find(NS + "Key").text,
                int(item.find(NS + "Size").text),
                item.find(NS + "ETag").text.strip('"'),
            )
        truncated = root.find(NS + "IsTruncated")
        nxt = root.find(NS + "NextContinuationToken")
        if truncated is None or truncated.text != "true" or nxt is None:
            break
        token = nxt.text


def main():
    details_path = None
    if "--details" in sys.argv:
        details_path = sys.argv[sys.argv.index("--details") + 1]

    entries = []
    for sub in ("Android/", "CRI/"):
        sys.stderr.write("Listing %s%s ...\n" % (PREFIX, sub))
        count = 0
        for key, size, etag in list_prefix(PREFIX + sub):
            entries.append((key, size, etag))
            count += 1
            if count % 5000 == 0:
                sys.stderr.write("  %d objects\n" % count)
        sys.stderr.write("  %d objects\n" % count)

    entries.sort(key=lambda e: e[0])
    total = sum(e[1] for e in entries)
    os.makedirs(os.path.dirname(OUT_PATH), exist_ok=True)
    with open(OUT_PATH, "w", encoding="utf-8", newline="\n") as f:
        for key, size, _etag in entries:
            f.write("%d\t%s\n" % (size, key))

    if details_path:
        with open(details_path, "w", encoding="utf-8", newline="\n") as f:
            for key, size, etag in entries:
                f.write("%d\t%s\t%s\n" % (size, key, etag))

    sys.stderr.write(
        "Wrote %s: %d files, %d bytes (%.2f GiB)\n"
        % (OUT_PATH, len(entries), total, total / 1024.0 ** 3)
    )


if __name__ == "__main__":
    t0 = time.time()
    main()
    sys.stderr.write("Done in %.1fs\n" % (time.time() - t0))
