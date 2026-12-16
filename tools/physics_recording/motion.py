"""Reconstruct both poses and consecutive motion without absolute coordinates."""

from math import dist, hypot, isfinite

from geometry import IDENTITY, ZERO, add, angle, apply, basis, product, scale, sub, turn

DOWN = (0, -1, 0)


class Transform:
    """The origin is F(p); offsets are always relative to this bone's pivot."""

    def __init__(self, parent, pivot, translation, rotation, size):
        offset = add(sub(pivot, parent.pivot), translation) if parent else add(pivot, translation)
        self.origin = parent.point(offset) if parent else offset
        self.pivot = pivot
        local = tuple(scale(v, k) for v, k in zip(basis(rotation), size))
        self.matrix = tuple(apply(parent.matrix, v) for v in local) if parent else local

    def point(self, offset):
        return add(self.origin, apply(self.matrix, offset))


def poses(header, row, previous, want_matrices):
    # Local angles are independent of the parent's rotation. The default
    # angle summary only needs the skip mask, not two complete matrix trees.
    skipped = set()
    delta = dict(zip(header["slots"], row["delta"]))
    disabled = {
        spec["bone"] for spec, body in zip(header["bodies"], row["bodies"]) if spec["mode"] and not body["enabled"]
    }
    bones = []
    for i, (spec, pose) in enumerate(zip(header["bones"], row["pose"])):
        parent = spec["parent"]
        r, size, t = pose["R"], pose["s"], pose["t"]
        if parent in skipped or not size or 0 in size or not t or not r:
            skipped.add(i)
            bones.append(None)
            continue
        if pose["children_hidden"]:
            skipped.add(i)
        d, q = (delta[i]["d"], delta[i]["Q"]) if i in delta else (ZERO, IDENTITY)
        final = product(r, q) if i in delta else r
        before = previous[i] if previous else None
        bone = {
            "animation_rotation": r,
            "final_rotation": final,
            "visible": not pose["cubes_hidden"],
            "enabled": i not in disabled,
            "local_delta_deg": turn(q) if i not in disabled else None,
            "step_deg": turn(before, final) if before and i not in disabled else None,
        }
        if want_matrices:
            a = bones[parent]["animation"] if parent is not None else None
            b = bones[parent]["final"] if parent is not None else None
            bone["animation"] = Transform(a, spec["p"], t, r, size)
            bone["final"] = Transform(b, spec["p"], add(t, d), final, size)
            if not all(
                isfinite(x) and abs(x) <= 3.4028235e38
                for key in ("animation", "final")
                for v in (*bone[key].matrix, bone[key].origin)
                for x in v
            ):
                skipped.add(i)
                bones.append(None)
                continue
        bones.append(bone)
    return bones


def direction_angles(bone, root, direction):
    result = {"animation_down_deg": None, "final_down_deg": None, "direction_delta_deg": None}
    if bone:
        vectors = []
        for key in ("animation", "final"):
            v = apply(root, apply(bone[key].matrix, direction))
            if not hypot(*v):
                return result
            v = scale(v, 1 / hypot(*v))
            vectors.append(v)
            result[key + "_down_deg"] = angle(v, DOWN)
        result["direction_delta_deg"] = angle(*vectors)
    return result


def seam(bones, indices, offsets):
    result = {"bones": indices, "visible": [bool(b and b["visible"]) for b in bones], "offsets": offsets}
    for key in ("animation", "final"):
        points = [b[key].point(u) if b else None for b, u in zip(bones, offsets)]
        result[key + "_points"] = points
        result[key + "_m"] = dist(*points) if all(points) else None
    result["change_m"] = result["final_m"] - result["animation_m"] if all(bones) else None
    return result


def difference(current, previous):
    return current - previous if current is not None and previous is not None else None


class Motion:
    def __init__(self):
        self.rotation = self.locals = self.vy = self.height = self.reference_vy = None

    def update(self, header, row, query):
        root = row["root"]
        rotation, delta = root["rotation"], root["displacement"]
        dt = row["dt_s"]
        vy = delta[1] / dt if delta and dt else None
        self.root = {
            **root,
            "vy": vy,
            "delta_vy": difference(vy, self.vy),
            "turn_deg": turn(self.rotation, rotation) if self.rotation else None,
        }
        self.rotation, self.vy = rotation, vy
        self.axes = basis(rotation)
        body = query["body"]
        ref = header["bodies"][body]["immobile_ref_bone"] if body is not None else None
        want_matrices = query["seam"] or query["bone"] is not None or ref is not None
        if query["summary"] or want_matrices:
            self.bones = poses(header, row, self.locals, want_matrices)
            self.locals = [b["final_rotation"] if b and b["enabled"] else None for b in self.bones]

        if body is not None:
            height = 0
            if ref is not None:
                b = self.bones[ref]
                height = apply(self.axes, b["animation"].origin)[1] if b else None
            if not row["bodies"][body]["enabled"]:
                height = None
            dh = difference(height, self.height)
            speed = (delta[1] + dh) / dt if vy is not None and dh is not None else None
            self.reference = {"reference_vy": speed, "reference_delta_vy": difference(speed, self.reference_vy)}
            self.height, self.reference_vy = height, speed

    def bone(self, i, direction):
        b = self.bones[i]
        result = {"index": i, "measurable": b is not None, "visible": bool(b and b["visible"])}
        for key in ("animation_rotation", "final_rotation", "local_delta_deg", "step_deg", "enabled"):
            result[key] = b[key] if b else None
        if direction:
            result.update(direction=direction, **direction_angles(b, self.axes, direction))
        return result
