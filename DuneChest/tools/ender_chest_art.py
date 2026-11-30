#!/usr/bin/env python3
"""Generates the DuneRealms Ender Chest block textures, model and item definition into a resource-pack overlay dir.
usage: ender_chest_art.py <overlay assets/dunerealms dir>"""
import json, os, random, sys
from PIL import Image, ImageDraw

S = 32
root = sys.argv[1]
rng = random.Random(1701)

BODY = [(38, 24, 58), (44, 28, 66), (33, 20, 50), (50, 32, 74)]      # dark violet stone
BRASS = [(196, 150, 70), (222, 178, 92), (160, 118, 52)]
EDGE = (20, 12, 32)

def body(palette=BODY):
    im = Image.new("RGBA", (S, S))
    px = im.load()
    for y in range(S):
        for x in range(S):
            px[x, y] = rng.choice(palette) + (255,)
    return im

def bevel(im):
    d = ImageDraw.Draw(im)
    d.rectangle([0, 0, S - 1, S - 1], outline=EDGE + (255,))
    d.line([(1, 1), (S - 2, 1)], fill=(88, 60, 124, 255)); d.line([(1, 1), (1, S - 2)], fill=(72, 48, 104, 255))
    return im

def band(im, y0, y1):
    d = ImageDraw.Draw(im)
    for y in range(y0, y1 + 1):
        c = BRASS[0] if y not in (y0, y1) else BRASS[2]
        d.line([(0, y), (S - 1, y)], fill=c + (255,))
    d.line([(0, y0), (S - 1, y0)], fill=BRASS[1] + (255,))

def rivets(im, y):
    d = ImageDraw.Draw(im)
    for x in (3, S - 4):
        d.ellipse([x - 1, y - 1, x + 1, y + 1], fill=BRASS[1] + (255,), outline=BRASS[2] + (255,))

def eye(im):
    d = ImageDraw.Draw(im)
    cx, cy = S // 2, 19
    d.rectangle([cx - 7, cy - 6, cx + 6, cy + 6], fill=(18, 10, 28, 255), outline=BRASS[0] + (255,))
    d.ellipse([cx - 5, cy - 3, cx + 4, cy + 3], fill=(63, 208, 176, 255), outline=(30, 120, 104, 255))
    d.ellipse([cx - 2, cy - 2, cx + 1, cy + 1], fill=(8, 20, 24, 255))
    d.point((cx + 1, cy - 2), fill=(220, 255, 245, 255))

side = bevel(body()); band(side, 1, 5); band(side, S - 6, S - 2); rivets(side, 3); rivets(side, S - 4)
front = bevel(body()); band(front, 1, 7); band(front, S - 6, S - 2); eye(front); rivets(front, 4)
d = ImageDraw.Draw(front); d.rectangle([S // 2 - 2, 6, S // 2 + 1, 10], fill=BRASS[1] + (255,), outline=BRASS[2] + (255,))   # latch

# A lighter lid gives the lit frequency pads a visible frame, including in dark rooms.
LID = [(106, 77, 118), (117, 86, 129), (97, 71, 109), (128, 94, 138)]
top = bevel(body(LID))
d = ImageDraw.Draw(top)
for i in range(3):                                   # three recessed pad slots, matching the wool pads placed on top
    cx = int(round((i + 0.5) / 3 * S))
    d.rectangle([cx - 5, S // 2 - 5, cx + 5, S // 2 + 5], fill=(68, 46, 84, 255), outline=BRASS[1] + (255,))
    d.rectangle([cx - 4, S // 2 - 4, cx + 4, S // 2 + 4], outline=(92, 66, 108, 255))
bottom = bevel(body())

os.makedirs(os.path.join(root, "textures/block"), exist_ok=True)
for name, im in (("ender_chest_side", side), ("ender_chest_front", front), ("ender_chest_top", top), ("ender_chest_bottom", bottom)):
    im.save(os.path.join(root, "textures/block", name + ".png"))

def w(rel, obj):
    p = os.path.join(root, rel); os.makedirs(os.path.dirname(p), exist_ok=True)
    open(p, "w").write(json.dumps(obj, separators=(",", ":")))

w("models/block/ender_chest.json", {
    "parent": "minecraft:block/block",
    "textures": {"particle": "dunerealms:block/ender_chest_side", "side": "dunerealms:block/ender_chest_side", "front": "dunerealms:block/ender_chest_front",
                 "top": "dunerealms:block/ender_chest_top", "bottom": "dunerealms:block/ender_chest_bottom"},
    "elements": [{"from": [0, 0, 0], "to": [16, 16, 16], "faces": {
        "down": {"texture": "#bottom", "cullface": "down"}, "up": {"texture": "#top", "cullface": "up"},
        "north": {"texture": "#side", "cullface": "north"}, "south": {"texture": "#front", "cullface": "south"},
        "west": {"texture": "#side", "cullface": "west"}, "east": {"texture": "#side", "cullface": "east"}}}]})
w("models/item/ender_chest.json", {"parent": "dunerealms:block/ender_chest"})
w("items/ender_chest.json", {"model": {"type": "minecraft:model", "model": "dunerealms:item/ender_chest"}})
print("wrote ender chest art to", root)
