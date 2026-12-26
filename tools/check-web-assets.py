#!/usr/bin/env python3
"""
Fail the build if index.html references a local asset the server does not serve.

WHY THIS EXISTS
---------------
The Android presentation layer (android-ui.js / android-ui.css) is injected into
index.html at BUILD time, while the HTTP routes that serve assets are hand-written
in ApiServer.kt. Nothing tied the two together.

So for two whole rounds every UI change was dead on arrival: the browser requested
/android-ui.js, got a 404, and the layer silently did nothing — no subtask
folding, no status line, no auto-continue, no camera menu, and no error anywhere
to say why. The files WERE in the APK. They just had no route.

This asserts the other half: every `src=`/`href=` in the generated index.html is
either explicitly routed, or covered by the generic `/{file}` fallback.

Usage:
    python3 tools/check-web-assets.py <generated-web-dir> <ApiServer.kt>
Exit 0 = every referenced asset is reachable, 1 = at least one is not.
"""
import os
import re
import sys

web_dir = sys.argv[1] if len(sys.argv) > 1 else \
    "app/build/generated/assets/syncWebAssets/web"
server = sys.argv[2] if len(sys.argv) > 2 else \
    "app/src/main/java/com/chinai3/android/server/ApiServer.kt"

index = os.path.join(web_dir, "index.html")
if not os.path.isfile(index):
    sys.exit(f"check-web-assets: {index} not found (run syncWebAssets first)")

html = open(index, encoding="utf-8").read()
server_src = open(server, encoding="utf-8").read()

# Local references only: skip icons (#...), data URIs and absolute URLs.
refs = []
for m in re.finditer(r'(?:src|href)\s*=\s*"([^"]+)"', html):
    u = m.group(1).strip()
    if not u or u.startswith(("#", "data:", "http://", "https://", "//", "mailto:")):
        continue
    # Cache-busting query strings (?v=...) are not part of the asset path;
    # the HTTP route serves the base name. Strip them before the disk check.
    u = u.split("?", 1)[0].split("#", 1)[0]
    refs.append(u.lstrip("/"))
refs = sorted(set(refs))

# Explicit `get("/x")` / `get("/x")` routes declared in ApiServer.
explicit = set(re.findall(r'get\("/"?([A-Za-z0-9_.\-]*)"?\)', server_src))
# The generic first-level fallback, if present.
has_fallback = bool(re.search(r'get\("/\{file\}"\)', server_src))

# ---- icon references ------------------------------------------------------
# An <use href="#i-typo"> renders as NOTHING, with no error — the same silent
# class of failure as the 404 above, so it gets the same treatment.
symbols = set(re.findall(r'<symbol[^>]*id="([^"]+)"', html))
icon_refs = set(re.findall(r'#(i-[a-z0-9-]+)', html))

# The JS builds some <use> tags from a variable, so pick up the icon names it is
# handed as plain string arguments too (e.g. addMenuToggle(id, "i-sparkle", ...)).
js_path = os.path.join(web_dir, "android-ui.js")
if os.path.isfile(js_path):
    js = open(js_path, encoding="utf-8").read()
    icon_refs |= set(re.findall(r'#(i-[a-z0-9-]+)', js))
    icon_refs |= set(re.findall(r'addMenuToggle\([^)]*?"(i-[a-z0-9-]+)"', js, re.S))

problems = []
for icon in sorted(icon_refs):
    if icon not in symbols:
        problems.append(f"{icon}: referenced but no <symbol id=\"{icon}\"> exists")

for r in refs:
    on_disk = os.path.isfile(os.path.join(web_dir, r))
    if not on_disk:
        problems.append(f"{r}: referenced by index.html but missing from {web_dir}")
        continue
    if r in explicit:
        continue
    # A single-segment name is covered by the generic route.
    if has_fallback and "/" not in r:
        continue
    problems.append(f"{r}: present on disk but ApiServer has no route for it")

print(f"check-web-assets: {len(refs)} local reference(s) in index.html")
print(f"check-web-assets: {len(symbols)} icon symbol(s), "
      f"{len(icon_refs)} referenced")
for r in refs:
    print(f"  {'OK  ' if r not in [p.split(':')[0] for p in problems] else 'FAIL'} {r}")

if problems:
    print("\n=== UNREACHABLE ASSETS — these features will silently do nothing ===")
    for p in problems:
        print("  " + p)
    sys.exit(1)

print("check-web-assets: all referenced assets are served")
