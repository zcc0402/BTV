#!/usr/bin/env python3
"""
BTV Static & Semantic Pre-Flight Gate (runs before push / packaging).
Catches Kotlin syntax/string/interpolation traps, unresolved internal imports & symbols,
ViewBinding & R.* mismatches, XML parse/selector/focus errors, and unguarded NewApi calls.
"""
import glob
import os
import re
import sys
import xml.etree.ElementTree as ET

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
os.chdir(ROOT)

errors = []
kt_files = sorted(glob.glob("app/src/main/java/**/*.kt", recursive=True))
test_kt_files = sorted(glob.glob("app/src/test/java/**/*.kt", recursive=True))
all_kt_files = kt_files + test_kt_files
layout_files = sorted(glob.glob("app/src/main/res/layout/*.xml"))
res_xml_files = sorted(glob.glob("app/src/main/res/**/*.xml", recursive=True))
all_xml = res_xml_files + ["app/src/main/AndroidManifest.xml"]

# 1. XML parse check
for xf in all_xml:
    try:
        ET.parse(xf)
    except Exception as e:
        errors.append(f"[XML] Parse error in {xf}: {e}")

# 2. Kotlin string / illegal-escape / interpolation / brace-balance / untyped buildList checks (main + test)
VALID_KT_ESCAPES = set("tbnr'\"\\$")
for f in all_kt_files:
    text = open(f, encoding="utf-8").read()
    lines = text.splitlines()
    in_raw = False
    in_block = False
    for idx, line in enumerate(lines, 1):
        i, n = 0, len(line)
        in_str = False
        while i < n:
            if in_block:
                if line[i:i+2] == "*/":
                    in_block = False; i += 2
                else:
                    i += 1
                continue
            if in_raw:
                if line[i:i+3] == '"""':
                    in_raw = False; i += 3
                else:
                    i += 1
                continue
            if not in_str:
                if line[i:i+2] == "//": break
                if line[i:i+2] == "/*": in_block = True; i += 2; continue
                if line[i:i+3] == '"""': in_raw = True; i += 3; continue
                if line[i] == "'":
                    i += 2 if (i+1 < n and line[i+1] == "\\") else 1
                    if i < n and line[i] == "'": i += 1
                    continue
                if line[i] == '"': in_str = True; i += 1; continue
                i += 1
            else:
                if line[i] == "\\":
                    if i + 1 < n:
                        nxt = line[i + 1]
                        if nxt == "u":
                            hex_part = line[i + 2:i + 6]
                            if len(hex_part) != 4 or not all(c in "0123456789abcdefABCDEF" for c in hex_part):
                                errors.append(f"[KT-ESCAPE] Invalid unicode escape \\u{hex_part} at {f}:{idx}")
                            i += 6; continue
                        elif nxt not in VALID_KT_ESCAPES:
                            errors.append(
                                f"[KT-ESCAPE] Illegal Kotlin string escape '\\{nxt}' at {f}:{idx} "
                                f'(use raw """...""" or double backslash \\\\{nxt})'
                            )
                    i += 2; continue
                if line[i] == '"': in_str = False; i += 1; continue
                i += 1
        if in_str:
            errors.append(f"[KT-STR] Unclosed string / literal newline at {f}:{idx}")
        for m in re.finditer(r"\$[A-Za-z_][A-Za-z0-9_]*[\u4e00-\u9fff]", line):
            errors.append(f"[KT-INTERP] Missing braces around {m.group(0)} at {f}:{idx}")
        if re.search(r"\b(buildList|buildMap|buildSet)\s*\{", line):
            errors.append(f"[KT-TYPE] Untyped collection builder at {f}:{idx}: {line.strip()}")

    # Brace/paren balance
    i, n = 0, len(text)
    stack = []
    in_str = in_raw = in_line = in_block = False
    while i < n:
        c = text[i]
        if in_line:
            if c == "\n": in_line = False
            i += 1; continue
        if in_block:
            if text[i:i+2] == "*/": in_block = False; i += 2
            else: i += 1
            continue
        if in_raw:
            if text[i:i+3] == '"""': in_raw = False; i += 3
            else: i += 1
            continue
        if in_str:
            if c == "\\": i += 2; continue
            if c == '"': in_str = False
            i += 1; continue
        if text[i:i+2] == "//": in_line = True; i += 2; continue
        if text[i:i+2] == "/*": in_block = True; i += 2; continue
        if text[i:i+3] == '"""': in_raw = True; i += 3; continue
        if c == '"': in_str = True; i += 1; continue
        if c == "'":
            i += 3 if (i+1 < n and text[i+1] == "\\") else 2
            if i < n and text[i] == "'": i += 1
            continue
        if c in "({[": stack.append(c)
        elif c in ")}]":
            if not stack or {"(": ")", "{": "}", "[": "]"}[stack[-1]] != c:
                errors.append(f"[KT-BALANCE] Unbalanced {c} in {f}")
                break
            stack.pop()
        i += 1
    if stack:
        errors.append(f"[KT-BALANCE] Unclosed {stack[-1]} in {f}")

# 3. Internal imports check
declared = {}
for f in kt_files:
    txt = open(f, encoding="utf-8").read()
    m = re.search(r"^package\s+([\w.]+)", txt, re.M)
    pkg = m.group(1) if m else ""
    for dm in re.finditer(r"^\s*(?:public\s+|internal\s+|private\s+|sealed\s+|data\s+|abstract\s+|enum\s+|open\s+)*(?:class|object|interface|typealias|fun|val|var)\s+(\w+)", txt, re.M):
        declared[(pkg, dm.group(1))] = f

for f in kt_files:
    txt = open(f, encoding="utf-8").read()
    for im in re.finditer(r"^import\s+(com\.bililitetv\.[\w.]+)", txt, re.M):
        imp = im.group(1)
        if imp.endswith(".R") or imp.startswith("com.bililitetv.databinding.") or imp.endswith(".*"):
            continue
        pkg, name = imp.rsplit(".", 1)
        if (pkg, name) not in declared:
            errors.append(f"[KT-IMPORT] Unresolved import {imp} in {f}")

# 4. R.* & ViewBinding & XML @*/* checks
NS = "{http://schemas.android.com/apk/res/android}"
res_drawables = {os.path.splitext(os.path.basename(p))[0] for p in glob.glob("app/src/main/res/drawable*/*")}
res_colors = {os.path.splitext(os.path.basename(p))[0] for p in glob.glob("app/src/main/res/color*/*")}
res_layouts = {os.path.splitext(os.path.basename(p))[0] for p in layout_files}
res_mipmaps = {os.path.splitext(os.path.basename(p))[0] for p in glob.glob("app/src/main/res/mipmap*/*")}
res_xml = {os.path.splitext(os.path.basename(p))[0] for p in glob.glob("app/src/main/res/xml/*")}
res_strings, res_styles = set(), set()
for vf in glob.glob("app/src/main/res/values*/*.xml"):
    for elem in ET.parse(vf).getroot():
        n = elem.attrib.get("name")
        if not n: continue
        if elem.tag == "string": res_strings.add(n)
        elif elem.tag == "color": res_colors.add(n)
        elif elem.tag == "style": res_styles.add(n)

def snake_to_camel(s):
    parts = s.split("_")
    return parts[0] + "".join(p.capitalize() for p in parts[1:])

layout_ids = {}
all_ids = set()
for lf in layout_files:
    lname = os.path.splitext(os.path.basename(lf))[0]
    id_map = {}
    for elem in ET.parse(lf).getroot().iter():
        vid = elem.attrib.get(NS + "id", "")
        if "/" in vid:
            raw = vid.split("/", 1)[1]
            all_ids.add(raw)
            id_map[snake_to_camel(raw)] = elem.tag
    layout_ids[lname] = id_map
    # Dangling nextFocus* check
    local_raw = {vid.split("/", 1)[1] for el in ET.parse(lf).getroot().iter() for vid in [el.attrib.get(NS + "id", "")] if "/" in vid}
    for el in ET.parse(lf).getroot().iter():
        for attr in ("nextFocusUp", "nextFocusDown", "nextFocusLeft", "nextFocusRight"):
            val = el.attrib.get(NS + attr, "")
            if val.startswith("@id/") or val.startswith("@+id/"):
                ref = val.split("/", 1)[1]
                if ref not in local_raw:
                    errors.append(f"[XML-FOCUS] Dangling {attr}={val} in {lf}")

for f in kt_files:
    txt = open(f, encoding="utf-8").read()
    for m in re.finditer(r"(?<!android\.)\bR\.(drawable|color|layout|id|string|style|mipmap|xml)\.(\w+)", txt):
        kind, name = m.group(1), m.group(2)
        pool = {"drawable": res_drawables, "color": res_colors, "layout": res_layouts, "id": all_ids,
                "string": res_strings, "style": res_styles, "mipmap": res_mipmaps, "xml": res_xml}[kind]
        if name not in pool:
            errors.append(f"[RES] Unresolved R.{kind}.{name} in {f}")
    bm = re.search(r"import com\.bililitetv\.databinding\.(\w+)Binding", txt)
    if bm:
        lname = re.sub(r"(?<!^)(?=[A-Z])", "_", bm.group(1)).lower()
        if lname not in layout_ids:
            errors.append(f"[VB] Missing layout {lname}.xml for {bm.group(1)}Binding in {f}")
        else:
            for m in re.finditer(r"\bbinding\.(\w+)", txt):
                if m.group(1) != "root" and m.group(1) not in layout_ids[lname]:
                    errors.append(f"[VB] Unresolved binding.{m.group(1)} in {f} (layout={lname}.xml)")

# 5. XML selector ordering check
for xf in sorted(glob.glob("app/src/main/res/drawable/*.xml") + glob.glob("app/src/main/res/color/*.xml")):
    root_el = ET.parse(xf).getroot()
    if root_el.tag != "selector": continue
    items = [c for c in root_el if c.tag == "item"]
    for idx, item in enumerate(items):
        if not any("state_" in k for k in item.attrib) and idx < len(items) - 1:
            errors.append(f"[XML-SEL] Default <item> before state-specific item in {xf}")

# 6. Unguarded NewApi (>24) check
for f in kt_files:
    lines = open(f, encoding="utf-8").read().splitlines()
    for i, line in enumerate(lines):
        for api in ("setBackgroundBlurRadius", "blurBehindRadius", "canRequestPackageInstalls", "WindowInsetsController", "onBackInvokedDispatcher"):
            if api in line:
                ctx = "\n".join(lines[max(0, i-8):min(len(lines), i+2)])
                if "SDK_INT" not in ctx and "@RequiresApi" not in ctx:
                    errors.append(f"[NEWAPI] Unguarded {api} at {f}:{i+1}")

if errors:
    print(f"PRECHECK FAILED ({len(errors)} issue(s)):")
    for e in errors:
        print("  " + e)
    sys.exit(1)

print(f"PRECHECK PASSED: {len(all_kt_files)} Kotlin files ({len(kt_files)} main + {len(test_kt_files)} test), {len(all_xml)} XML files, 0 issues.")
