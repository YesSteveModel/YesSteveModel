"""Inspect a world physics recording. All object indices refer to the input header."""

import argparse
import json
import math
import sys
from collections import defaultdict

from geometry import AXES, ZERO, Proxy, angle, basis, candidates, overlap
from motion import Motion, seam
from recording import CONSTRAINTS, integer, records, require

METRICS = {
    "root": ("vy", "delta_vy", "turn_deg"),
    "pair": ("overlap_m",),
    "joint": ("anchor_m", "request_deg", "cone_angle", "request_excess_deg", "actual_excess_deg", "locked_gap_m"),
    "distance": ("distance_m", "deviation_m"),
    "bone": ("local_delta_deg", "step_deg", "animation_down_deg", "final_down_deg", "direction_delta_deg"),
    "body": ("reference_vy", "reference_delta_vy", "gravity_factor"),
    "seam": ("animation_m", "final_m", "change_m"),
}
SUMMARY = (
    "allowed",
    "blocked",
    "request_excess_deg",
    "actual_excess_deg",
    "locked_gap_m",
    "deviation_m",
    "local_delta_deg",
    "step_deg",
)


def resolve(header, table, arg):
    if arg is None:
        return None
    items = header[table]
    if arg.isdecimal():
        index = int(arg)
        integer(index, table, len(items))
        return index
    name = arg.removeprefix("name:")
    matches = [i for i, item in enumerate(items) if item.get("name") == name]
    require(matches, f"unknown {table} name {name!r}")
    require(len(matches) == 1, f"ambiguous {table} name {name!r}, use an index from {matches}")
    return matches[0]


def query_for(args, h):
    query = {"root": args.root}
    for key, table in (
        ("joint", "joints"),
        ("distance", "distance_joints"),
        ("body", "bodies"),
        ("bone", "bones"),
    ):
        query[key] = resolve(h, table, getattr(args, key))
    for key, table in (("pair", "bodies"), ("seam", "bones")):
        values = getattr(args, key)
        query[key] = [resolve(h, table, arg) for arg in values] if values else None
    if query["pair"]:
        require(query["pair"][0] != query["pair"][1], "expected two different bodies")
        query["pair"].sort()
    require(not args.direction or args.bone is not None, "--direction requires --bone")
    require(not (args.offset_a or args.offset_b) or args.seam, "offsets require --seam")
    if args.direction:
        require(0 < math.hypot(*args.direction) < math.inf, "expected a finite nonzero direction")
    query["summary"] = not args.root and all(query[k] is None for k in METRICS if k != "root")
    return query


def thresholds(args, query):
    result = {}
    for key, threshold in args.threshold:
        owner = next((k for k, names in METRICS.items() if key in names), None)
        require(owner, f"unknown metric {key}")
        if owner == "root":
            query["root"] = True
            query["summary"] = False
        require(query[owner] is not None, f"{key} requires --{owner}")
        if key in METRICS["bone"][2:]:
            require(args.direction, f"{key} requires --direction")
        require(key not in result, f"duplicate threshold {key}")
        result[key] = {"object": owner, "above": finite(threshold), "runs": []}
    return result


def accumulate(intervals, curve):
    for name, rule in intervals.items():
        item = curve[rule["object"]]
        value = item[name]
        if rule["object"] in ("joint", "body", "bone") and not item["enabled"]:
            continue
        if value is None or value <= rule["above"]:
            continue
        runs = rule["runs"]
        i = curve["index"]
        if runs and curve["continuous"] and runs[-1]["last"] == i - 1:
            runs[-1]["last"] = i
            runs[-1]["count"] += 1
            runs[-1]["span_s"] += curve["dt_s"]
        else:
            runs.append({"first": i, "last": i, "count": 1, "span_s": 0})


def measure(spec, item, distance=False):
    anchor = math.dist(item["anchor_a"], item["anchor_b"]) if item["enabled"] else None
    if distance:
        deviation = (
            None if anchor is None else max(0, item["min_distance"] - anchor, anchor - item["max_distance"])
        )
        return {"distance_m": anchor, "deviation_m": deviation}
    result = {
        "anchor_m": anchor,
        "locked_gap_m": anchor if item["translation_locked"] else None,
        "request_deg": None,
        "request_excess_deg": None,
        "actual_excess_deg": None,
    }
    if item["enabled"] and spec["limit"] == "CONE" and spec["limit_pose"] == "REST_POSE":
        limit = item["cone_half_angle"]
        if item["target_pose"] == "ANIMATION":
            request = angle(basis(item["target_rotation_cs"])[0], AXES[0])
            result.update(request_deg=request, request_excess_deg=max(0, request - limit))
        if item["cone_angle"] is not None:
            result["actual_excess_deg"] = max(0, item["cone_angle"] - limit)
    return result


def filters(header):
    blocks = defaultdict(list)
    for table in CONSTRAINTS:
        for i, joint in enumerate(header[table]):
            if joint["disable_collisions"]:
                key = tuple(sorted((joint["body_a"], joint["body_b"])))
                blocks[key].append({"table": table, "index": i})
    return blocks


def reasons(pair, header, blocks):
    a, b = (header["bodies"][i] for i in pair)
    result = list(blocks.get(pair, ()))
    for i, spec, other in ((pair[0], a, b), (pair[1], b, a)):
        if spec["mask"] & (1 << other["group"]):
            result.append({"mask_of": i, "group": other["group"]})
    if a["non_collision_set"] and a["non_collision_set"] == b["non_collision_set"]:
        result.append({"non_collision_set": a["non_collision_set"]})
    return result


def contact_map(row):
    if not row["contacts_sampled"]:
        return {}
    return {tuple(sorted((c["body_a"], c["body_b"]))): c["state"] for c in row["contacts"]}


def contact(pair, row, states):
    return states.get(pair, "NO_MANIFOLD") if row["contacts_sampled"] else "UNSAMPLED"


def pair_curve(pair, header, row, blocks):
    specs = [header["bodies"][i] for i in pair]
    bodies = [row["bodies"][i] for i in pair]
    result = {
        "bodies": pair,
        "contact": contact(tuple(pair), row, contact_map(row)),
        "blocked_by": reasons(tuple(pair), header, blocks),
        "enabled": [b["enabled"] for b in bodies],
        "overlap_m": None,
        "unavailable": None,
    }
    if not all(result["enabled"]):
        result["unavailable"] = "DISABLED"
    elif any(s["shape"] == "NONE" for s in specs):
        result["unavailable"] = "NO_SHAPE"
    elif not any(s["mode"] for s in specs):
        result["unavailable"] = "NO_DYNAMIC_BODY"
    else:
        result["overlap_m"] = overlap(*(Proxy(s, b) for s, b in zip(specs, bodies)))
    return result


def summary_step(peaks, header, row, motion):
    def update(key, index, value):
        if value is not None and value > 0:
            old = peaks[key].get(index)
            # RESET may exceed a hard stop before the first solver projection.
            # Keep both extrema so a larger reset cannot hide an advance problem.
            if key in ("request_excess_deg", "actual_excess_deg", "locked_gap_m", "deviation_m"):
                split = old["by_action"] if old else {}
                action = row["action"]
                if action not in split or split[action]["peak"] < value:
                    split[action] = {"peak": value, "index": row["index"], "time_s": row["time_s"]}
            else:
                split = None
            if old is None or old["peak"] < value:
                peaks[key][index] = {
                    "peak": value,
                    "index": row["index"],
                    "time_s": row["time_s"],
                    "action": row["action"],
                }
                if split is not None:
                    peaks[key][index]["by_action"] = split
                return True

    for i, bone in enumerate(motion.bones):
        if bone:
            for key in ("local_delta_deg", "step_deg"):
                update(key, i, bone[key])
    for table in CONSTRAINTS:
        for i, (spec, item) in enumerate(zip(header[table], row[table])):
            if item["enabled"]:
                metrics = measure(spec, item, table == "distance_joints")
                for key in ("request_excess_deg", "actual_excess_deg", "locked_gap_m", "deviation_m"):
                    update(key, i, metrics.get(key))
    proxies = {
        i: Proxy(spec, item)
        for i, (spec, item) in enumerate(zip(header["bodies"], row["bodies"]))
        if item["enabled"] and spec["shape"] != "NONE"
    }
    states = contact_map(row)
    for pair in candidates(proxies):
        value = overlap(proxies[pair[0]], proxies[pair[1]])
        if update("pair", pair, value):
            peaks["pair"][pair]["contact"] = contact(pair, row, states)


def rankings(peaks, header, blocks):
    result = {k: [] for k in SUMMARY}
    for key, table in peaks.items():
        for obj, peak in sorted(table.items(), key=lambda item: (-item[1]["peak"], item[0])):
            if key == "pair":
                blocked = reasons(obj, header, blocks)
                result["blocked" if blocked else "allowed"].append(dict(**peak, bodies=obj, blocked_by=blocked))
            elif key in ("local_delta_deg", "step_deg"):
                result[key].append(dict(**peak, bone=obj))
            else:
                distance = key == "deviation_m"
                spec = header["distance_joints" if distance else "joints"][obj]
                result[key].append(
                    dict(
                        **peak,
                        constraint=obj,
                        bodies=[spec["body_a"], spec["body_b"]],
                        hard_limit_child=spec.get("hard_limit_child"),
                    )
                )
    return result


def selected(query, args, header, row, motion, blocks, continuous):
    result = {k: row[k] for k in ("index", "frame", "time_s", "dt_s", "action", "gravity", "animations")}
    result.update(continuous=continuous, root=motion.root)
    if query["pair"]:
        result["pair"] = pair_curve(query["pair"], header, row, blocks)
    for key, table in (("joint", "joints"), ("distance", "distance_joints")):
        i = query[key]
        if i is not None:
            spec, item = header[table][i], row[table][i]
            result[key] = {**item, "index": i, **measure(spec, item, key == "distance")}
    i = query["body"]
    if i is not None:
        contacts = [c for c in row["contacts"] if i in (c["body_a"], c["body_b"])]
        result["body"] = {
            **row["bodies"][i],
            "index": i,
            **motion.reference,
            "contacts": contacts if row["contacts_sampled"] else None,
        }
    if query["bone"] is not None:
        result["bone"] = motion.bone(query["bone"], args.direction)
    if query["seam"]:
        result["seam"] = seam(
            [motion.bones[i] for i in query["seam"]], query["seam"], [args.offset_a or ZERO, args.offset_b or ZERO]
        )
    return result


def analyze(stream, args):
    rows = records(stream)
    h = next(rows)
    query = query_for(args, h)
    intervals = thresholds(args, query)
    blocks = filters(h)
    peaks = defaultdict(dict)
    curves, events = [], []
    motion = Motion()
    first = last = None
    for row in rows:
        if row["type"] == "end":
            end = row
            continue
        if row["type"] == "event":
            events.append(row)
            motion = Motion()
            continue
        if row["index"] > args.end:
            continue
        if row["action"] == "RESET":
            motion = Motion()
        continuous = motion.rotation is not None
        motion.update(h, row, query)
        if row["index"] < args.start:
            continue
        if first is None:
            first = row["index"]
        last = row["index"]
        if query["summary"]:
            summary_step(peaks, h, row, motion)
        else:
            curve = selected(query, args, h, row, motion, blocks, continuous)
            curves.append(curve)
            accumulate(intervals, curve)
    coverage = {
        "first": first,
        "last": last,
        "count": last - first + 1 if first is not None else 0,
        "total": end["samples"],
    }
    return {
        **h,
        "type": "analysis",
        "reason": end["reason"],
        "coverage": coverage,
        "events": events,
        "summary": rankings(peaks, h, blocks) if query["summary"] else None,
        "intervals": intervals,
        "curves": curves,
    }


def finite(text):
    value = float(text)
    require(math.isfinite(value), "expected finite value")
    return value


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("file", help="UTF-8 JSONL file")
    parser.add_argument("--start", type=int, default=0, help="first sample (inclusive)")
    parser.add_argument("--end", type=int, default=sys.maxsize, help="last sample (inclusive)")
    parser.add_argument("--root", action="store_true", help="show root motion even without object selectors")
    for key in ("bone", "body", "joint", "distance"):
        parser.add_argument("--" + key, metavar="ID", help=f"{key} index or unique name")
    parser.add_argument("--pair", nargs=2, metavar=("BODY_A", "BODY_B"))
    parser.add_argument("--seam", nargs=2, metavar=("BONE_A", "BONE_B"))
    for option in ("direction", "offset-a", "offset-b"):
        parser.add_argument("--" + option, nargs=3, type=finite, metavar=("X", "Y", "Z"))
    parser.add_argument(
        "--threshold",
        nargs=2,
        action="append",
        default=[],
        metavar=("METRIC", "VALUE"),
        help="strictly above, repeat for several metrics",
    )
    args = parser.parse_args(argv)
    try:
        require(0 <= args.start <= args.end, "invalid inclusive range")
        with open(args.file, "rb") as stream:
            result = analyze(stream, args)
        print(json.dumps(result, allow_nan=False, separators=(",", ":")))
    except (OSError, ValueError, ArithmeticError) as e:
        parser.error(str(e))


if __name__ == "__main__":
    main()
