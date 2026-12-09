#!/usr/bin/env python3
"""Builds app/src/main/assets/gps/world.bin, the offline base map of the GPS map picker, from Natural Earth
(public domain, https://www.naturalearthdata.com) country outlines.

    python3 tools/gen-world-map.py ne_50m_admin_0_countries.geojson [tolerance_deg]

File layout (little endian):  "AEW1"  u32 ringCount  then per ring: u16 pointCount, pointCount x (i16 lon*100, i16 lat*100).
Every ring is closed implicitly; holes (lakes) are rings too and are drawn with the even-odd rule.
"""
import json, struct, sys, math

def dp(points, tol):
    """Douglas-Peucker on an open polyline (iterative)."""
    n = len(points)
    if n < 3:
        return points
    keep = [False] * n
    keep[0] = keep[-1] = True
    stack = [(0, n - 1)]
    while stack:
        a, b = stack.pop()
        ax, ay = points[a]; bx, by = points[b]
        dx, dy = bx - ax, by - ay
        L2 = dx * dx + dy * dy
        best, idx = -1.0, -1
        for i in range(a + 1, b):
            px, py = points[i]
            if L2 == 0:
                d = math.hypot(px - ax, py - ay)
            else:
                t = max(0.0, min(1.0, ((px - ax) * dx + (py - ay) * dy) / L2))
                d = math.hypot(px - (ax + t * dx), py - (ay + t * dy))
            if d > best:
                best, idx = d, i
        if best > tol:
            keep[idx] = True
            stack.append((a, idx)); stack.append((idx, b))
    return [p for p, k in zip(points, keep) if k]

def main():
    src = sys.argv[1]
    tol = float(sys.argv[2]) if len(sys.argv) > 2 else 0.04
    out = sys.argv[3] if len(sys.argv) > 3 else "app/src/main/assets/gps/world.bin"
    gj = json.load(open(src))
    rings = []
    for f in gj["features"]:
        g = f["geometry"]
        polys = g["coordinates"] if g["type"] == "MultiPolygon" else [g["coordinates"]]
        for poly in polys:
            for ring in poly:
                pts = [(p[0], p[1]) for p in ring]
                if pts and pts[0] == pts[-1]:
                    pts = pts[:-1]
                xs = [p[0] for p in pts]; ys = [p[1] for p in pts]
                if not pts or (max(xs) - min(xs) < 0.1 and max(ys) - min(ys) < 0.1):
                    continue
                s = dp(pts, tol)
                if len(s) < 3:
                    continue
                rings.append(s)
    data = bytearray(b"AEW1" + struct.pack("<I", len(rings)))
    total = 0
    for r in rings:
        data += struct.pack("<H", len(r))
        for lon, lat in r:
            data += struct.pack("<hh", int(round(lon * 100)), int(round(lat * 100)))
        total += len(r)
    import os
    os.makedirs(os.path.dirname(out), exist_ok=True)
    open(out, "wb").write(data)
    print(f"{len(rings)} rings, {total} points, {len(data)} bytes -> {out}")

main()
