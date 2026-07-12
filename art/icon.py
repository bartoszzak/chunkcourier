#!/usr/bin/env python3
"""ChunkCourier icon generator.

Draws the project icon — an isometric terrain block wrapped like a parcel:
a chunk, couriered — as deterministic pixel art on a 32x32 grid, then writes
nearest-neighbour-scaled PNGs:

    src/main/resources/assets/chunkcourier/icon.png   (128x128, in-jar icon)
    art/icon-512.png                                  (512x512, storefronts)

Standard library only; output is bit-for-bit reproducible. Run from anywhere:

    python3 art/icon.py
"""

import os
import struct
import zlib

W = H = 32

# Palette — flat colours, no gradients.
OUTLINE  = (24, 26, 31, 255)
GRASS    = (134, 200, 94, 255)
GRASS_D  = (116, 180, 79, 255)   # sparse speckle on the top face
LIP_L    = (94, 146, 58, 255)    # grass overhang, lit side
LIP_R    = (66, 106, 44, 255)    # grass overhang, shaded side
DIRT_L   = (168, 118, 74, 255)
DIRT_L_D = (154, 106, 65, 255)
DIRT_R   = (104, 70, 43, 255)
DIRT_R_D = (93, 62, 38, 255)
BAND_TOP = (250, 236, 180, 255)  # parcel ribbon, top face
BAND_L   = (224, 206, 148, 255)  # ribbon, lit side
BAND_R   = (168, 148, 99, 255)   # ribbon, shaded side
KNOT     = (252, 244, 204, 255)  # where the ribbons cross
CLEAR    = (0, 0, 0, 0)

# Cube geometry (2:1 isometric projection).
CX = 15.5      # horizontal centre of the block
TY = 9.5       # vertical centre of the top face
RX, RY = 12.0, 6.0
DEPTH = 12.0   # side-face height

BAND_X = (14, 17)  # vertical ribbon, inclusive pixel columns
BAND_Y = (17, 19)  # horizontal ribbon across the side faces, pixel rows


def paint(px, py):
    """Colour of logical pixel (px, py) before outlining."""
    x, y = px + 0.5, py + 0.5
    d = abs(x - CX) / RX
    if d > 1.0:
        return CLEAR
    reach = RY * (1.0 - d)
    top_hi, top_lo = TY - reach, TY + reach
    if y < top_hi or y > TY + DEPTH + reach:
        return CLEAR

    on_vband = BAND_X[0] <= px <= BAND_X[1]

    if y <= top_lo:  # top face
        if on_vband:
            return BAND_TOP
        return GRASS_D if (px * 7 + py * 13) % 19 == 0 else GRASS

    # side faces
    left = x <= CX
    on_hband = BAND_Y[0] <= py <= BAND_Y[1]
    if on_vband and on_hband:
        return KNOT
    if on_vband or on_hband:
        return BAND_L if left else BAND_R
    if y <= top_lo + 1.5:  # grass overhang
        return LIP_L if left else LIP_R
    speckle = (px * 5 + py * 11) % 23 == 0
    if left:
        return DIRT_L_D if speckle else DIRT_L
    return DIRT_R_D if speckle else DIRT_R


def build():
    grid = [[paint(x, y) for x in range(W)] for y in range(H)]
    solid = [[grid[y][x][3] == 255 for x in range(W)] for y in range(H)]
    for y in range(H):  # 1px outline around the silhouette
        for x in range(W):
            if not solid[y][x]:
                if any(0 <= nx < W and 0 <= ny < H and solid[ny][nx]
                       for nx, ny in ((x - 1, y), (x + 1, y), (x, y - 1), (x, y + 1))):
                    grid[y][x] = OUTLINE
    return grid


def write_png(path, grid, scale):
    w = W * scale
    raw = bytearray()
    for y in range(H):
        row = bytearray()
        for x in range(W):
            row += bytes(grid[y][x]) * scale
        for _ in range(scale):
            raw += b"\x00" + row

    def chunk(tag, data):
        return (struct.pack(">I", len(data)) + tag + data
                + struct.pack(">I", zlib.crc32(tag + data)))

    ihdr = struct.pack(">IIBBBBB", w, w, 8, 6, 0, 0, 0)
    with open(path, "wb") as f:
        f.write(b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr)
                + chunk(b"IDAT", zlib.compress(bytes(raw), 9)) + chunk(b"IEND", b""))


def preview(grid):
    chars = {OUTLINE: "#", GRASS: "^", GRASS_D: "'", LIP_L: "g", LIP_R: "G",
             DIRT_L: "l", DIRT_L_D: "l", DIRT_R: "r", DIRT_R_D: "r",
             BAND_TOP: "=", BAND_L: "+", BAND_R: "x", KNOT: "@", CLEAR: "."}
    return "\n".join("".join(chars[p] for p in row) for row in grid)


def main():
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    grid = build()
    print(preview(grid))
    jar_icon = os.path.join(root, "src", "main", "resources", "assets",
                            "chunkcourier", "icon.png")
    os.makedirs(os.path.dirname(jar_icon), exist_ok=True)
    write_png(jar_icon, grid, 4)
    write_png(os.path.join(root, "art", "icon-512.png"), grid, 16)
    print("wrote", jar_icon, "and art/icon-512.png")


if __name__ == "__main__":
    main()
