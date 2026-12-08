#!/usr/bin/env python3
"""Converts the simple SVGs of circle-flags and Material Symbols into Android
vector drawables.

  scripts/svg2vd.py flag  DIR_OF_SVGS  app/src/main/res/drawable   -> flag_xx.xml
  scripts/svg2vd.py icon  DIR_OF_SVGS  app/src/main/res/drawable   -> ic_name.xml

Only what those sets use is handled: path, circle, rect (with rx), a circular
mask, and fills.
"""
import os
import re
import sys
import xml.etree.ElementTree as ET

NS = "{http://www.w3.org/2000/svg}"


def circle_path(cx, cy, r):
    return (f"M{cx - r:g},{cy:g}a{r:g},{r:g} 0 1,0 {2 * r:g},0"
            f"a{r:g},{r:g} 0 1,0 {-2 * r:g},0z")


def rect_path(x, y, w, h, rx):
    if rx <= 0:
        return f"M{x:g},{y:g}h{w:g}v{h:g}h{-w:g}z"
    rx = min(rx, w / 2, h / 2)
    return (f"M{x + rx:g},{y:g}h{w - 2 * rx:g}a{rx:g},{rx:g} 0 0,1 {rx:g},{rx:g}"
            f"v{h - 2 * rx:g}a{rx:g},{rx:g} 0 0,1 {-rx:g},{rx:g}"
            f"h{-(w - 2 * rx):g}a{rx:g},{rx:g} 0 0,1 {-rx:g},{-rx:g}"
            f"v{-(h - 2 * rx):g}a{rx:g},{rx:g} 0 0,1 {rx:g},{-rx:g}z")


def color(c):
    c = (c or "#000").strip()
    if re.fullmatch(r"#[0-9a-fA-F]{3}", c):
        c = "#" + "".join(ch * 2 for ch in c[1:])
    return c.upper()


def shapes(el):
    for child in el:
        tag = child.tag.replace(NS, "")
        if tag in ("mask", "defs"):
            continue
        if tag == "g":
            yield from shapes(child)
            continue
        fill = child.get("fill")
        if tag == "path":
            yield child.get("d"), fill
        elif tag == "circle":
            yield circle_path(float(child.get("cx", 0)), float(child.get("cy", 0)), float(child.get("r"))), fill
        elif tag == "rect":
            yield rect_path(float(child.get("x", 0)), float(child.get("y", 0)), float(child.get("width")),
                            float(child.get("height")), float(child.get("rx", 0))), fill


def convert(kind, src, dst):
    root = ET.parse(src).getroot()
    vb = [float(v) for v in root.get("viewBox").split()]
    name = os.path.splitext(os.path.basename(src))[0]
    out = ['<?xml version="1.0" encoding="utf-8"?>',
           '<vector xmlns:android="http://schemas.android.com/apk/res/android"',
           '    android:width="24dp"', '    android:height="24dp"',
           f'    android:viewportWidth="{vb[2]:g}"', f'    android:viewportHeight="{vb[3]:g}"']
    if kind == "icon":
        out += ['    android:tint="?attr/colorControlNormal"', '    android:autoMirrored="true">'
                if name in ("arrow_back", "arrow_forward", "chevron_right", "logout", "open_in_new") else '    >']
        # Material Symbols use viewBox 0 -960 960 960: move it down.
        out.append(f'    <group android:translateY="{-vb[1]:g}">')
        for d, _ in shapes(root):
            out.append(f'        <path android:fillColor="@android:color/white" android:pathData="{d}" />')
        out.append('    </group>')
        file = f"ic_{name}.xml"
    else:
        out.append('    >')
        out.append('    <group>')
        r = vb[2] / 2
        out.append(f'        <clip-path android:pathData="{circle_path(r, r, r)}" />')
        for d, fill in shapes(root):
            out.append(f'        <path android:fillColor="{color(fill)}" android:pathData="{d}" />')
        out.append('    </group>')
        file = f"flag_{name.replace('-', '_')}.xml"
    out.append('</vector>')
    text = "\n".join(out) + "\n"
    text = text.replace('\n    >\n', '>\n')
    with open(os.path.join(dst, file), "w") as f:
        f.write(text)


def main():
    kind, src_dir, dst = sys.argv[1:4]
    for f in sorted(os.listdir(src_dir)):
        if f.endswith(".svg"):
            convert(kind, os.path.join(src_dir, f), dst)


if __name__ == "__main__":
    main()
