"""Generate the raw assets for the real-client preview isolation probe."""
import json
import shutil


def write_models(root, models):
    texture = root / "src/main/resources/assets/ysm/builtin/default/textures/default.png"
    for name, first_bone in [("source-control", "nest/root"), ("source-collision", "nest/bone/root")]:
        model = models / name
        model.mkdir(parents=True)
        shutil.copyfile(texture, model / "main.png")

        def write(file, value):
            (model / file).write_text(json.dumps(value, indent=2), encoding="utf-8")

        write("ysm.json", {
            "spec": 2,
            "metadata": {"name": name},
            "properties": {"preview_animation": "idle/bone/nest", "merge_multiline_expr": True, "free": True},
            "files": {"player": {"model": {"main": "main.geo.json", "arm": "main.geo.json"},
                                 "animation": {"main": "main.animation.json"}, "texture": ["main.png"]}},
        })
        write("main.geo.json", {
            "format_version": "1.12.0",
            "minecraft:geometry": [{
                "description": {"identifier": "geometry.isolation", "texture_width": 128, "texture_height": 128},
                "bones": [{"name": bone, "pivot": [0, 0, 0],
                           "cubes": [{"origin": [0, 0, 0], "size": [1, 1, 1], "uv": [0, 0]}]}
                          for bone in [first_bone, "root"]],
            }],
        })
        # This exercises the real provider's variadic argument limit without spawning particles.
        invalid_args = ",".join(["0"] * 255)
        failing = f"ysm.particle('minecraft:flame',{invalid_args});"
        first = "q.anim_time=1; return 11;"
        second = "q.anim_time=1; return q.is_on_ground ? 23 : 22;"
        write("main.animation.json", {
            "format_version": "1.8.0",
            "animations": {
                "idle": {"loop": True, "animation_length": 10, "timeline": {"1.0": [failing]}, "bones": {
                    first_bone: {"position": [first, 0, 0]}}},
                "idle/bone/nest": {"loop": True, "animation_length": 10, "bones": {
                    "root": {"position": [second, 0, 0]}}},
            },
        })
