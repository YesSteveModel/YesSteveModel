"""Right-handed metres, XYZW unit quaternions and column-major linear maps."""

import itertools
from math import atan2, degrees, dist, hypot

ZERO = (0, 0, 0)
AXES = ((1, 0, 0), (0, 1, 0), (0, 0, 1))
IDENTITY = (0, 0, 0, 1)


def add(a, b):
    return a[0] + b[0], a[1] + b[1], a[2] + b[2]


def sub(a, b):
    return a[0] - b[0], a[1] - b[1], a[2] - b[2]


def scale(a, k):
    return a[0] * k, a[1] * k, a[2] * k


def dot(a, b):
    return a[0] * b[0] + a[1] * b[1] + a[2] * b[2]


def cross(a, b):
    x, y, z = a
    i, j, k = b
    return y * k - z * j, z * i - x * k, x * j - y * i


def apply(matrix, v):
    a, b, c = matrix
    return add(add(scale(a, v[0]), scale(b, v[1])), scale(c, v[2]))


def basis(q):
    x, y, z, w = q
    return (
        (1 - 2 * (y * y + z * z), 2 * (x * y + z * w), 2 * (x * z - y * w)),
        (2 * (x * y - z * w), 1 - 2 * (x * x + z * z), 2 * (y * z + x * w)),
        (2 * (x * z + y * w), 2 * (y * z - x * w), 1 - 2 * (x * x + y * y)),
    )


def product(a, b):
    v = add(add(scale(a, b[3]), scale(b, a[3])), cross(a[:3], b[:3]))
    return *v, a[3] * b[3] - dot(a, b)


def turn(a, b=IDENTITY):
    # atan2 retains small turns and abs(w) identifies q and -q.
    x, y, z, w = product((-a[0], -a[1], -a[2], a[3]), b)
    return 2 * degrees(atan2(hypot(x, y, z), abs(w)))


def angle(a, b):
    return degrees(atan2(hypot(*cross(a, b)), dot(a, b)))


def point_segment(point, center, half):
    if half == ZERO:
        return dist(point, center)
    t = dot(sub(point, center), half) / dot(half, half)
    return dist(point, add(center, scale(half, min(1, max(-1, t)))))


def segment_distance(a, u, b, v):
    if u == ZERO:
        return point_segment(a, b, v)
    if v == ZERO:
        return point_segment(b, a, u)
    # An interior minimum must be on the common perpendicular.
    n = cross(u, v)
    d = dot(n, n)
    if d:
        ab = sub(b, a)
        if abs(dot(cross(ab, v), n)) <= d and abs(dot(cross(ab, u), n)) <= d:
            return abs(dot(ab, n)) / hypot(*n)
    return min(
        point_segment(add(a, u), b, v),
        point_segment(sub(a, u), b, v),
        point_segment(add(b, v), a, u),
        point_segment(sub(b, v), a, u),
    )


def box_clearance(center, half, size):
    """Signed segment/box clearance in box axes, negative inside."""
    # Inside the box extruded by the segment the nearest exit is a face.
    # The extruded edges contribute faces too, even for a very thin capsule.
    gap = max(abs(c) - abs(h) - s for c, h, s in zip(center, half, size))
    if half != ZERO:
        for axis in AXES:
            n = cross(axis, half)
            length = hypot(*n)
            if length:
                gap = max(gap, (abs(dot(center, n)) - dot(size, tuple(map(abs, n)))) / length)
    if gap <= 0:
        return gap

    # Outside, corner distances need the Euclidean minimum. Between face
    # crossings the nearest face/edge/vertex is fixed and d² is quadratic.
    cuts = [-1, 1]
    for c, h, s in zip(center, half, size):
        if h:
            cuts.extend(t for t in ((s - c) / h, (-s - c) / h) if -1 < t < 1)
    cuts.sort()
    best = float("inf")
    for left, right in itertools.pairwise(cuts):
        mid = (left + right) * 0.5
        linear = square = 0
        for c, h, s in zip(center, half, size):
            x = c + mid * h
            if abs(x) > s:
                linear += h * (c - s if x > 0 else c + s)
                square += h * h
        t = min(right, max(left, -linear / square)) if square else mid
        best = min(best, hypot(*(max(0, abs(c + t * h) - s) for c, h, s in zip(center, half, size))))
    return best


class Proxy:
    def __init__(self, spec, body):
        self.center = body["center"]
        self.dynamic = bool(spec["mode"])
        self.size = body["size"]
        self.box = spec["shape"] == "BOX"
        if self.box:
            self.axes = basis(body["rotation"])
            extents = tuple(self.support(axis) for axis in AXES)
        else:
            self.radius = self.size[0]
            self.half = ZERO if len(self.size) == 1 else scale(basis(body["rotation"])[1], self.size[1])
            extents = tuple(self.radius + abs(x) for x in self.half)
        self.lo = sub(self.center, extents)
        self.hi = add(self.center, extents)

    def support(self, n):
        return sum(abs(dot(axis, n)) * s for axis, s in zip(self.axes, self.size))


def overlap(a, b):
    if not a.box and not b.box:
        d = segment_distance(a.center, a.half, b.center, b.half)
        return max(0, a.radius + b.radius - d)
    if b.box and not a.box:
        a, b = b, a
    delta = sub(b.center, a.center)
    if not b.box:
        center = tuple(dot(delta, v) for v in a.axes)
        half = tuple(dot(b.half, v) for v in a.axes)
        return max(0, b.radius - box_clearance(center, half, a.size))

    # Projection radii add even under containment. Intersection length
    # would underestimate the translation required to leave the outer box.
    normals = a.axes + b.axes + tuple(cross(u, v) for u in a.axes for v in b.axes)
    depth = float("inf")
    for n in normals:
        length = hypot(*n)
        if length:
            depth = min(depth, (a.support(n) + b.support(n) - abs(dot(delta, n))) / length)
            if depth <= 0:
                return 0
    return depth


def candidates(proxies):
    """Sweep along the axis with the largest spread relative to proxy sizes."""
    if len(proxies) < 2:
        return

    def spread(k):
        extent = max(p.hi[k] for p in proxies.values()) - min(p.lo[k] for p in proxies.values())
        widths = sum(p.hi[k] - p.lo[k] for p in proxies.values())
        return extent / widths if widths else 0

    x = max(range(3), key=spread)
    y, z = (x + 1) % 3, (x + 2) % 3
    active = []
    for i, a in sorted(proxies.items(), key=lambda item: item[1].lo[x]):
        active = [(j, b) for j, b in active if b.hi[x] >= a.lo[x]]
        for j, b in active:
            if (
                (a.dynamic or b.dynamic)
                and b.hi[y] >= a.lo[y]
                and a.hi[y] >= b.lo[y]
                and b.hi[z] >= a.lo[z]
                and a.hi[z] >= b.lo[z]
            ):
                yield (j, i) if j < i else (i, j)
        active.append((i, a))
