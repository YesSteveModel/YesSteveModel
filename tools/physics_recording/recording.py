"""Validate detached v1 JSONL recordings, including unselected rows."""

import json
import math
import re

CONSTRAINTS = ("joints", "distance_joints")
SIZE = {"NONE": 0, "SPHERE": 1, "CAPSULE": 2, "BOX": 3}


def require(test, message):
    if not test:
        raise ValueError(message)


def array(value, name, length=None):
    require(isinstance(value, list), f"expected array {name}")
    if length is not None and len(value) != length:
        raise ValueError(f"{name} length {len(value)}, expected {length}")
    return value


def integer(value, name, limit=None):
    if type(value) is not int or value < 0 or (limit is not None and value >= limit):
        raise ValueError(f"{name} out of range: {value!r}")


def number(value, name):
    if type(value) not in (int, float) or not math.isfinite(value):
        raise ValueError(f"expected finite {name}")


def vector(value, name, n=3):
    for x in array(value, name, n):
        number(x, name)


def rotation(value, name):
    vector(value, name, 4)
    length = math.hypot(*value)
    require(abs(length - 1) < 0.001, f"invalid unit quaternion {name}")
    # F32 roundoff must not introduce spurious scaling when composing bones.
    if length != 1:
        value[:] = [x / length for x in value]


def endpoints(item, count):
    a, b = item["body_a"], item["body_b"]
    integer(a, "body_a", count)
    integer(b, "body_b", count)
    require(a != b, "identical endpoints")
    return min(a, b), max(a, b)


def header(h):
    require(h["type"] == "header", "expected header")
    require(type(h["version"]) is int and h["version"] == 1, "unsupported version")
    require(h["source"] == "WORLD" and isinstance(h["units"], dict), "invalid source or units")
    units = {"length": "m", "angle": "deg", "time": "s", "gravity": "m/s²", "mass": "kg", "quaternion": "XYZW"}
    require(all(h["units"][k] == v for k, v in units.items()), "unsupported units")
    for key in ("id", "role", "model_id", "target_id"):
        require(isinstance(h[key], str), f"invalid {key}")
    require(h["role"] in ("MODEL", "INTRINSIC_DEFAULT"), "unknown role")
    require(re.fullmatch("[0-9a-f]{64}", h["definition_hash"]), "invalid definition_hash")
    for key in ("bones", "bodies", *CONSTRAINTS):
        for item in array(h[key], key):
            require(item.get("name") is None or isinstance(item["name"], str), "invalid name")
    for i, bone in enumerate(h["bones"]):
        if bone["parent"] is not None:
            integer(bone["parent"], "parent", i)
        vector(bone["p"], "pivot")
    n = len(h["bones"])
    dynamic = []
    for body in h["bodies"]:
        for key in ("bone", "immobile_ref_bone"):
            if body[key] is not None:
                integer(body[key], key, n)
        integer(body["mode"], "mode", 3)
        integer(body["group"], "group", 16)
        integer(body["mask"], "mask", 65536)
        integer(body["non_collision_set"], "non_collision_set", 1 << 32)
        require(body["shape"] in SIZE, "unknown shape")
        if body["mode"]:
            number(body["additional_inertia"], "additional_inertia")
            require(body["additional_inertia"] >= 0, "negative additional inertia")
            if body["bone"] is not None:
                dynamic.append(body["bone"])
    for bone in array(h["slots"], "slots", len(dynamic)):
        integer(bone, "slot bone", n)
    require(
        len(set(dynamic)) == len(dynamic) and sorted(h["slots"]) == sorted(dynamic),
        "slots must map one-to-one to dynamic bones",
    )
    for table in CONSTRAINTS:
        for joint in h[table]:
            pair = endpoints(joint, len(h["bodies"]))
            require(type(joint["disable_collisions"]) is bool, "invalid disable_collisions")
            require(joint["spring"] in ("NONE", "FREQUENCY", "STIFFNESS"), "invalid spring")
            if table == "joints":
                require(joint["limit_pose"] in ("REST_POSE", "ANIMATION"), "invalid limit_pose")
                require(joint["limit"] in ("CONE", "SWING_TWIST"), "invalid limit")
                child = joint["hard_limit_child"]
                if child is not None:
                    require(type(child) is int and child in pair, "invalid hard_limit_child")


def body_data(spec, item):
    size = item["size"]
    vector(size, "size", SIZE[spec["shape"]])
    if item["enabled"] and size:
        require(
            all(x > 0 or (x == 0 and i == 1 and spec["shape"] == "CAPSULE") for i, x in enumerate(size)),
            "invalid size",
        )
        vector(item["center"], "center")
        rotation(item["rotation"], "body rotation")
    if item["enabled"] and spec["mode"]:
        number(item["gravity_factor"], "gravity_factor")
    else:
        require(item["gravity_factor"] is None, "unexpected gravity_factor")
    for name in (
        "scale",
        "gravity_scale",
        "gravity_falloff",
        "immobile",
        "linear_decay_rate",
        "angular_decay_rate",
        "friction",
        "restitution",
    ):
        number(item[name], name)
    if spec["mode"]:
        number(item["mass"], "mass")


def constraint_data(table, spec, item):
    if table == "joints":
        require(type(item["translation_locked"]) is bool, "invalid translation_locked")
        if item["cone_angle"] is not None:
            number(item["cone_angle"], "cone_angle")
    if not item["enabled"]:
        return
    vector(item["anchor_a"], "anchor_a")
    vector(item["anchor_b"], "anchor_b")
    if table == "joints":
        require(item["target_pose"] in ("ANIMATION", "REST_POSE"), "invalid target_pose")
        if spec["limit"] == "CONE":
            number(item["cone_half_angle"], "cone_half_angle")
        rotation(item["target_rotation_cs"], "target_rotation_cs")
        rotation(item["rotation_a"], "rotation_a")
        vector(item["target_position_cs"], "target_position_cs")
        for name in ("linear_spring_p1", "linear_spring_p2", "angular_spring_p1", "angular_spring_p2"):
            vector(item[name], name)
    else:
        for name in ("min_distance", "max_distance", "spring_p1", "spring_p2"):
            number(item[name], name)
        require(0 <= item["min_distance"] <= item["max_distance"], "invalid distance window")


def sample(h, row, first):
    reset = row["action"] == "RESET"
    require(reset or row["action"] == "ADVANCE", "unknown action")
    number(row["dt_s"], "dt_s")
    require(row["dt_s"] >= 0 and (not reset or row["dt_s"] == 0), "invalid dt_s")
    vector(row["gravity"], "gravity")
    rotation(row["root"]["rotation"], "root rotation")
    shift = row["root"]["displacement"]
    if first or reset:
        require(shift is None, "displacement across segment boundary")
    else:
        vector(shift, "displacement")
    if row["animations"] is not None:
        for clip in array(row["animations"], "animations"):
            for key in ("clip_s", "transition_s", "blend_weight"):
                if clip[key] is not None:
                    number(clip[key], key)
            require(
                isinstance(clip["controller"], str) and isinstance(clip["animation"], str), "invalid playback name"
            )
            integer(clip["layer"], "layer")
            require(clip["phase"] in ("RUNNING", "BEGINNING_TRANSITION", "ENDING_TRANSITION"), "invalid phase")
    for p in array(row["pose"], "pose", len(h["bones"])):
        if p["t"] is not None:
            vector(p["t"], "t")
        if p["R"] is not None:
            rotation(p["R"], "R")
        if p["s"] is not None:
            vector(p["s"], "s")
        require(type(p["cubes_hidden"]) is bool and type(p["children_hidden"]) is bool, "invalid visibility")
    for table in ("bodies", *CONSTRAINTS):
        for spec, item in zip(h[table], array(row[table], table, len(h[table]))):
            require(type(item["active"]) is bool and type(item["enabled"]) is bool, "invalid participation")
            require(isinstance(item["disable_reason"], str), "invalid disable_reason")
            if table == "bodies":
                body_data(spec, item)
            else:
                constraint_data(table, spec, item)
    disabled = {
        spec["bone"] for spec, item in zip(h["bodies"], row["bodies"]) if spec["mode"] and not item["enabled"]
    }
    for bone, delta in zip(h["slots"], array(row["delta"], "delta", len(h["slots"]))):
        vector(delta["d"], "d")
        rotation(delta["Q"], "Q")
        if reset or bone in disabled:
            require(not any(delta["d"]) and not any(delta["Q"][:3]), "nonidentity RESET or disabled delta")
    sampled = row["contacts_sampled"]
    require(type(sampled) is bool and not (sampled and reset), "invalid contacts_sampled")
    seen = set()
    for contact in array(row["contacts"], "contacts"):
        pair = endpoints(contact, len(h["bodies"]))
        require(
            sampled and pair not in seen and contact["state"] in ("SPECULATIVE", "TOUCHING"),
            "invalid or duplicate contact",
        )
        seen.add(pair)


def end(h, row, samples, events):
    for key, expected in (("samples", samples), ("events", events)):
        integer(row[key], key)
        require(row[key] == expected, f"wrong {key} count")
    require(isinstance(row["reason"], str), "missing stop reason")
    peaks = [row["touching_peak"]]
    for table in CONSTRAINTS:
        peaks.extend(array(row[table], table, len(h[table])))
    for peak in peaks:
        if peak["index"] is not None:
            integer(peak["index"], "peak index", samples)
            number(peak["value"], "peak value")
        else:
            require(peak["value"] is None, "peak without index")


def finite_float(text):
    value = float(text)
    number(value, "JSON number")
    return value


def records(stream):
    samples = events = line = 0
    finished = False
    first = True
    last_time = 0
    try:
        for line, raw in enumerate(stream, 1):
            require(not finished, "extra record after end")
            row = json.loads(raw.decode("utf-8"), parse_float=finite_float, parse_constant=finite_float)
            require(isinstance(row, dict), "expected JSON object")
            if line == 1:
                header(row)
                h = row
            elif row["type"] == "end":
                end(h, row, samples, events)
                finished = True
            else:
                integer(row["frame"], "frame")
                number(row["time_s"], "time_s")
                require(row["time_s"] >= last_time, "time_s decreased")
                last_time = row["time_s"]
                if row["type"] == "event":
                    require(isinstance(row["reason"], str), "missing event reason")
                    detail = row["diagnostic"]
                    if detail is not None and detail["bone"] is not None:
                        integer(detail["bone"], "diagnostic bone", len(h["bones"]))
                    events += 1
                    first = True
                else:
                    require(row["type"] == "sample", "expected sample, event or end")
                    integer(row["index"], "index")
                    require(row["index"] == samples, f"expected sample {samples}")
                    sample(h, row, first)
                    samples += 1
                    first = False
            yield row
        require(finished, "missing end")
    except (ValueError, TypeError, KeyError, AttributeError, OverflowError, RecursionError) as e:
        raise ValueError(f"line {max(line, 1)}: {e}") from e
