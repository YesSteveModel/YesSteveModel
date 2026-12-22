"""Build one standalone raw player model with Python 3.9+."""
import argparse
import json
import shutil
import struct
import zlib
from pathlib import Path


def png(path, width, height, pixel):
    def chunk(kind, data):
        return (struct.pack(">I", len(data)) + kind + data
                + struct.pack(">I", zlib.crc32(kind + data)))

    rows = b"".join(b"\0" + b"".join(bytes(pixel(x, y)) for x in range(width))
                    for y in range(height))
    header = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    path.write_bytes(b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", header)
                     + chunk(b"IDAT", zlib.compress(rows)) + chunk(b"IEND", b""))


def bone(name, pivot, origin, size, band):
    return {"name": name, "pivot": pivot,
            "cubes": [{"origin": origin, "size": size, "uv": [0, band * 32]}]}


def mesh(bones):
    return {"minecraft:geometry": [{
        "description": {"identifier": "geometry.beacon", "texture_width": 128, "texture_height": 128},
        "bones": bones
    }]}


def build(example, out):
    src = Path(__file__).parent
    out.mkdir(parents=True)

    def save(name, value):
        (out / name).write_text(json.dumps(value, indent=2) + "\n", encoding="utf-8")

    colors = [(21, 43, 75), (240, 174, 63), (255, 238, 193), (22, 212, 207)]
    png(out / "skin.png", 128, 128, lambda x, y: colors[y // 32])
    bones = [
        bone("Cabin", [0, 12, 0], [-6, 8, -5], [12, 12, 10], 0),
        bone("Beacon", [0, 20, 0], [-5, 20, -5], [10, 9, 10], 1),
        bone("Lens", [0, 25, 0], [-4, 23, -6], [8, 3, 12], 3),
        bone("Fin", [0, 29, 0], [-0.25, 29, 0], [0.5, 7, 0.5], 2),
        bone("Skid", [0, 7, 0], [-5, 5, -4], [10, 3, 8], 2),
        bone("Signal", [7, 18, 0], [6, 8, -2], [3, 11, 4], 1),
    ]
    bones[-1]["cubes"].append({"origin": [5.5, 6, -2.5], "size": [4, 3, 5], "uv": [0, 96]})
    if example == "star":
        bones.append({"name": "Tip", "parent": "Fin", "pivot": [0, 37, 0]})
    if example == "shield":
        prism = bone("Prism", [0, 17, 0], [-17, 2, -14], [34, 31, 28], 0)
        # An oblique shell meets a flat wall in a moving strip.
        prism["rotation"] = [0, 25, 0]
        bones.append(prism)
    if example == "fresnel":
        shell = bone("Prism", [0, 15, 0], [-8, 7, -7], [16, 15, 14], 0)
        shell["rotation"] = [0, 23, 0]
        bones.append(shell)
    if example == "dissolve":
        bones.append(bone("Plate", [0, 14, 0], [-4, 10, -6], [8, 8, 1], 1))
        png(out / "noise.png", 128, 128, lambda x, y: ((73 * x + 47 * y + x * y * 13) % 256, 0, 0))
    if example == "matcap":
        def highlight(x, y):
            radius = ((x - 43) ** 2 + (y - 18) ** 2) / 600
            return tuple(round(c / (1 + radius)) for c in (156, 210, 255))
        png(out / "gloss.png", 64, 64, highlight)
    save("main.json", mesh(bones))
    save("arm.json", mesh([bone("RightArm", [-6, 22, 0], [-8, 12, -2], [4, 12, 4], 1),
                           bone("LeftArm", [6, 22, 0], [4, 12, -2], [4, 12, 4], 1)]))

    idle = {"loop": True, "animation_length": 3.0, "bones": {
        "Signal": {"rotation": {"0": [0, 0, 0], "0.65": [0, 0, -125], "1": [0, 0, -90],
                                "1.45": [0, 0, -95], "2": [0, 0, 0], "3": [0, 0, 0]}},
        "Beacon": {"position": {"0": [0, 0, 0], "1": [0, 1, 0], "2": [0, 0, 0]}}
    }}
    if example == "star":
        idle["timeline"] = {"0.8": "ysm.fx_pulse('flash', 0.6);"}
    if example == "impact":
        idle["timeline"] = {"1.0": "ysm.fx_pulse('impact', 1.2, 1.0);"}
    if example == "grade":
        png(out / "identity.png", 256, 16, lambda x, y: (17 * (x % 16), 17 * y, 17 * (x // 16)))
        png(out / "swap.png", 256, 16, lambda x, y: (17 * (x // 16), 17 * y, 17 * (x % 16)))
    save("animation.json", {"animations": {"idle": idle}})
    save("ysm.json", {"files": {"player": {
        "model": {"main": "main.json", "arm": "arm.json"}, "texture": ["skin.png"],
        "animation": {"main": "animation.json"}, "effects": "effects.json"
    }}})
    declaration = src / (example + ".json")
    shutil.copyfile(declaration, out / "effects.json")
    item = json.loads(declaration.read_text(encoding="utf-8"))["effects"][0]
    body = item.get("geometry") or item.get("screen", {})
    for key in ("fragment", "temp", "temp2", "composite"):
        if key in body:
            shutil.copyfile(src / body[key], out / body[key])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("example", choices=["shield", "focus", "grade", "impact", "fresnel", "matcap", "dissolve",
                                            "star", "contour"])
    parser.add_argument("output", type=Path, help="new model directory")
    args = parser.parse_args()
    build(args.example, args.output)
