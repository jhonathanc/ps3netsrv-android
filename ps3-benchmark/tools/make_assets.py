#!/usr/bin/env python3
"""Generate the benchmark's original disc icon and disc descriptor."""

import math
from pathlib import Path
import struct
import sys

from PIL import Image, ImageDraw


def make_sfb(output):
    data = bytearray(0x600)
    struct.pack_into(">4sI", data, 0, b".SFB", 0x10000)
    fields = (
        (b"HYBRID_FLAG", 0x200, 0x20, b"g"),
        (b"TITLE_ID", 0x220, 0x10, b"PSNB-00001"),
        (b"VERSION", 0x230, 0x10, b"01.00"),
    )
    for index, (key, offset, length, value) in enumerate(fields):
        struct.pack_into(">16sII", data, 0x20 + index * 0x20, key, offset, length)
        data[offset:offset + len(value)] = value
    output.write_bytes(data)


def make_icon(output):
    scale = 3
    image = Image.new("RGB", (320 * scale, 176 * scale), "#141c27")
    draw = ImageDraw.Draw(image)

    def rectangle(coords, color):
        draw.rectangle(tuple(round(value * scale) for value in coords), fill=color)

    def line(coords, color, width):
        draw.line([(round(x * scale), round(y * scale)) for x, y in coords],
                  fill=color, width=round(width * scale), joint="curve")

    for y in range(176):
        rectangle((0, y, 319, y + 1), (18 + y // 44, 25 + y // 30, 35 + y // 19))
    for y in (100, 123, 146):
        line(((18, y), (301, y)), "#28364a", 1)
    line(((20, 140), (55, 130), (88, 138), (124, 115), (157, 121), (198, 91),
          (229, 106), (260, 78), (300, 88)), "#3b6aa6", 2)
    for x in range(20, 302, 13):
        line(((x, 123), (x + 6, 123)), "#fbc65c", 2)

    center_x, center_y, radius = 160, 87, 49
    rectangle((96, 26, 224, 123), "#15202e")
    box = [(center_x - radius) * scale, (center_y - radius) * scale,
           (center_x + radius) * scale, (center_y + radius) * scale]
    draw.arc(box, 146, 394, "#5faaff", width=7 * scale)
    for angle in range(150, 392, 40):
        angle = math.radians(angle)
        line(tuple((center_x + r * math.cos(angle), center_y + r * math.sin(angle))
                   for r in (34, 39)), "#b0c6e0", 2)
    line(((160, 87), (187, 60)), "#f1f5fa", 6)
    draw.ellipse((153 * scale, 80 * scale, 167 * scale, 94 * scale), fill="#f1f5fa")
    image.resize((320, 176), Image.Resampling.LANCZOS).save(output)


if __name__ == "__main__":
    action, target = sys.argv[1:]
    generate = {"sfb": make_sfb, "icon": make_icon}[action]
    generate(Path(target))
