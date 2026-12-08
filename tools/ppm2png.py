#!/usr/bin/env python3
"""Convert renderer PPM dumps (P6, 320x170) to PNG without third-party packages.

Usage:
  ppm2png.py <in.ppm> <out.png> [scale]
  ppm2png.py --sheet <out.png> <cols> <a.ppm> <b.ppm> ...

The renderer fixtures are binary P6 files with a fixed 320 170 header. Nearest
neighbour scaling keeps every framebuffer pixel inspectable; no smoothing is
applied, because these files are evidence rather than marketing images.
"""
import struct
import sys
import zlib


def read_ppm(path):
    with open(path, "rb") as handle:
        data = handle.read()
    if not data.startswith(b"P6\n"):
        raise SystemExit(f"{path}: not a binary P6 PPM")
    fields, offset = [], 2
    while len(fields) < 3:
        end = data.index(b"\n", offset)
        fields.extend(data[offset:end].split())
        offset = end + 1
    width, height, _ = (int(value) for value in fields)
    return width, height, data[offset:offset + width * height * 3]


def write_png(path, width, height, rows):
    raw = b"".join(b"\x00" + row for row in rows)

    def chunk(tag, payload):
        body = tag + payload
        return struct.pack(">I", len(payload)) + body + struct.pack(">I", zlib.crc32(body) & 0xFFFFFFFF)

    header = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    with open(path, "wb") as handle:
        handle.write(b"\x89PNG\r\n\x1a\n")
        handle.write(chunk(b"IHDR", header))
        handle.write(chunk(b"IDAT", zlib.compress(raw, 9)))
        handle.write(chunk(b"IEND", b""))


def scaled_rows(width, height, pixels, scale):
    rows = []
    for y in range(height):
        row = pixels[y * width * 3:(y + 1) * width * 3]
        expanded = b"".join(row[x * 3:x * 3 + 3] * scale for x in range(width))
        rows.extend([expanded] * scale)
    return rows


def main(argv):
    if len(argv) >= 4 and argv[1] == "--sheet":
        out, cols, sources = argv[2], int(argv[3]), argv[4:]
        frames = [read_ppm(path) for path in sources]
        width, height = frames[0][0], frames[0][1]
        gap = 6
        rows = []
        for start in range(0, len(frames), cols):
            band = frames[start:start + cols]
            for y in range(height):
                row = bytearray()
                for index in range(cols):
                    if index < len(band):
                        row += band[index][2][y * width * 3:(y + 1) * width * 3]
                    else:
                        row += b"\xff" * (width * 3)
                    if index + 1 < cols:
                        row += b"\x20" * (gap * 3)
                rows.append(bytes(row))
            if start + cols < len(frames):
                rows.extend([b"\x20" * (cols * width * 3 + (cols - 1) * gap * 3)] * gap)
        write_png(out, cols * width + (cols - 1) * gap, len(rows), rows)
        print(f"{out}: {len(frames)} frames, {cols} column(s)")
        return 0
    if len(argv) < 3:
        raise SystemExit(__doc__)
    width, height, pixels = read_ppm(argv[1])
    scale = int(argv[3]) if len(argv) > 3 else 1
    write_png(argv[2], width * scale, height * scale, scaled_rows(width, height, pixels, scale))
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
