"""Hand-authored v1 files exercised through the public command entry point."""

import io
import json
import math
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from itertools import combinations_with_replacement
from pathlib import Path

from analyze import main

ZERO = [0, 0, 0]
UNIT = [0, 0, 0, 1]
SIZES = {"SPHERE": [0.05], "CAPSULE": [0.05, 0.10], "BOX": [0.05, 0.1, 0.1]}


def spin(axis, degrees):
    a = math.radians(degrees) / 2
    q = [0, 0, 0, math.cos(a)]
    q[axis] = math.sin(a)
    return q


def header():
    link = {"body_a": 0, "body_b": 1, "disable_collisions": False, "spring": "FREQUENCY"}
    body = {
        "immobile_ref_bone": None,
        "shape": "SPHERE",
        "group": 0,
        "mask": 0,
        "non_collision_set": 0,
        "additional_inertia": 0,
    }
    return {
        "type": "header",
        "id": "test",
        "version": 1,
        "role": "MODEL",
        "model_id": "hash:test",
        "target_id": "main",
        "definition_hash": "abc0" * 16,
        "source": "WORLD",
        "units": {
            "length": "m",
            "angle": "deg",
            "time": "s",
            "mass": "kg",
            "gravity": "m/s²",
            "quaternion": "XYZW",
        },
        "bones": [
            {"name": "root", "parent": None, "p": ZERO},
            {"name": "cloth", "parent": 0, "p": ZERO},
            {"name": "tip", "parent": 1, "p": [0.10, 0, 0]},
        ],
        "slots": [1],
        "bodies": [
            dict(body, name="A", bone=0, mode=0),
            dict(body, name="B", bone=1, mode=2, immobile_ref_bone=0),
        ],
        "joints": [dict(link, name="J", hard_limit_child=1, limit="CONE", limit_pose="REST_POSE")],
        "distance_joints": [dict(link, name="D")],
    }


def sample(i, reset=False):
    state = {"active": True, "enabled": True, "disable_reason": "NONE"}
    joint = dict(state, anchor_a=ZERO, anchor_b=ZERO)
    body = dict(
        state,
        size=[0.05],
        rotation=UNIT,
        scale=1,
        mass=None,
        gravity_factor=None,
        gravity_scale=2,
        gravity_falloff=0.25,
        immobile=0.1,
        friction=0,
        linear_decay_rate=1,
        angular_decay_rate=1,
        restitution=0,
    )
    return {
        "type": "sample",
        "index": i,
        "action": "RESET" if reset else "ADVANCE",
        "time_s": 2 * i,
        "dt_s": 0 if reset else 0.05,
        "frame": i,
        "gravity": [0, -9.81, 0],
        "root": {"displacement": None if reset or not i else ZERO, "rotation": UNIT},
        "animations": [],
        "pose": [
            {"t": ZERO, "R": UNIT, "s": [1, 1, 1], "cubes_hidden": False, "children_hidden": False}
            for _ in range(3)
        ],
        "delta": [{"d": ZERO, "Q": UNIT}],
        "bodies": [dict(body, center=ZERO), dict(body, center=[0.09, 0, 0], mass=1, gravity_factor=1.5)],
        "joints": [
            dict(
                joint,
                translation_locked=True,
                target_pose="ANIMATION",
                target_rotation_cs=spin(2, 75),
                cone_half_angle=10,
                cone_angle=10,
                rotation_a=UNIT,
                twist_min=-10,
                twist_max=10,
                twist=0,
                swing_y=None,
                swing_z=None,
                swing_y_min=None,
                swing_y_max=None,
                swing_z_min=None,
                swing_z_max=None,
                target_position_cs=ZERO,
                linear_spring_p1=ZERO,
                linear_spring_p2=ZERO,
                angular_spring_p1=ZERO,
                angular_spring_p2=ZERO,
            )
        ],
        "distance_joints": [
            dict(joint, anchor_b=[0.15, 0, 0], min_distance=0.08, max_distance=0.12, spring_p1=1, spring_p2=1)
        ],
        "contacts_sampled": not reset,
        "contacts": [],
    }


def recording(count):
    peak = {"value": 0 if count else None, "index": 0 if count else None}
    end = {
        "type": "end",
        "reason": "BACKLOG",
        "samples": count,
        "events": 0,
        "touching_peak": peak.copy(),
        "joints": [peak.copy()],
        "distance_joints": [dict(peak, value=0.15 if count else None)],
    }
    return [header(), *(sample(i) for i in range(count)), end]


class RecordingTest(unittest.TestCase):
    def cli(self, rows, *options, error=None):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "capture.jsonl"
            path.write_text("".join(json.dumps(row) + "\n" for row in rows), encoding="utf-8")
            out, err = io.StringIO(), io.StringIO()
            with redirect_stdout(out), redirect_stderr(err):
                if error:
                    with self.assertRaises(SystemExit) as context:
                        main([str(path), *options])
                    self.assertNotEqual(context.exception.code, 0)
                    self.assertIn(error, err.getvalue())
                    self.assertEqual(out.getvalue(), "")
                    return
                main([str(path), *options])
            return json.loads(out.getvalue())

    def test_direction_intervals_follow_bone_participation(self):
        rows = recording(3)
        for row in rows[1:-1]:
            row["pose"][1]["R"] = spin(2, 30)
            row["delta"][0]["Q"] = spin(2, 20)
        rows[2]["pose"][1]["cubes_hidden"] = True
        metrics = ("animation_down_deg", "final_down_deg", "direction_delta_deg")
        # Even a zero rotation clears a negative threshold when participation is ignored.
        options = [arg for name, limit in zip(metrics, ("10", "10", "-1")) for arg in ("--threshold", name, limit)]
        full = [{"first": 0, "last": 2, "count": 3, "span_s": 0.1}]
        split = [{"first": i, "last": i, "count": 1, "span_s": 0} for i in (0, 2)]

        def report(bone):
            return self.cli(rows, "--bone", bone, "--direction", "0", "-1", "0", *options)

        visible_or_hidden = report("cloth")
        for name in metrics:
            self.assertEqual(visible_or_hidden["intervals"][name]["runs"], full)

        rows[2]["bodies"][1].update(active=False, enabled=False, disable_reason="AUTHOR", gravity_factor=None)
        rows[2]["delta"][0]["Q"] = UNIT
        for table in ("joints", "distance_joints"):
            rows[2][table][0].update(enabled=False, disable_reason="ENDPOINT")
        disabled = report("cloth")
        self.assertAlmostEqual(disabled["curves"][1]["bone"]["final_down_deg"], 30)
        for name in metrics:
            self.assertEqual(disabled["intervals"][name]["runs"], split)
        tip = report("tip")
        for name in metrics:
            self.assertEqual(tip["intervals"][name]["runs"], full)

    def test_six_pairs(self):
        for a, b in combinations_with_replacement(SIZES, 2):
            with self.subTest(a=a, b=b):
                rows = recording(5)
                for i, shape in enumerate((a, b)):
                    rows[0]["bodies"][i]["shape"] = shape
                    for frame in rows[1:-1]:
                        frame["bodies"][i]["size"] = SIZES[shape]
                    rows[2]["bodies"][i]["rotation"] = spin(2, 37)
                theta = math.radians(37)
                rows[2]["bodies"][1]["center"] = [0.09 * math.cos(theta), 0.09 * math.sin(theta), 0]
                rows[3]["bodies"][1]["center"] = [0.1, 0, 0]
                rows[4]["bodies"][1]["center"] = [0.2, 0, 0]
                rows[5]["bodies"][1].update(
                    enabled=False, disable_reason="AUTHOR", active=False, gravity_factor=None
                )
                curves = self.cli(rows, "--pair", "B", "0")["curves"]
                for curve, expected in zip(curves, [0.01, 0.01, 0, 0, None]):
                    self.assertAlmostEqual(curve["pair"]["overlap_m"], expected)
                self.assertAlmostEqual(self.cli(rows)["summary"]["allowed"][0]["peak"], 0.01)

    def test_box_edges_and_containment(self):
        rows = recording(1)
        a, b = rows[1]["bodies"]
        rows[0]["bodies"][0]["shape"] = "BOX"
        a["size"] = [0.05] * 3
        b.update(size=[0.02], center=ZERO)

        def check(expected):
            self.assertAlmostEqual(self.cli(rows)["summary"]["allowed"][0]["peak"], expected)

        check(0.07)
        b["center"] = [0.06, 0.06, 0]
        check(0.02 - 0.01 * math.sqrt(2))
        rows[0]["bodies"][1]["shape"] = "CAPSULE"
        b.update(size=[0.02, 0.1], rotation=spin(0, 90))
        check(0.02 - 0.01 * math.sqrt(2))
        b.update(center=[0.04, 0.04, 0], rotation=spin(2, 45))
        check(0.02 + 0.02 / math.sqrt(2))
        b.update(center=ZERO, size=[0.02, 0])
        check(0.07)
        rows[0]["bodies"][1]["shape"] = "BOX"
        b.update(size=[0.02] * 3, rotation=UNIT)
        check(0.07)

    def test_crossing_parallel_and_degenerate_capsules(self):
        rows = recording(4)
        for spec in rows[0]["bodies"]:
            spec["shape"] = "CAPSULE"
        for frame in rows[1:-1]:
            for body in frame["bodies"]:
                body.update(size=[0.05, 0.1], center=ZERO)
        rows[1]["bodies"][1].update(rotation=spin(0, 90), center=[0.08, 0, 0])
        rows[2]["bodies"][1]["center"] = [0, 0.25, 0]
        rows[3]["bodies"][1].update(size=[0.05, 0], center=[0, 0.1, 0])
        values = self.cli(rows, "--pair", "0", "1")["curves"]
        for row, depth in zip(values, [0.02, 0.05, 0.10, 0.10]):
            self.assertAlmostEqual(row["pair"]["overlap_m"], depth)

    def test_contacts_filters_and_constraints(self):
        rows = recording(4)
        rows[1] = sample(0, True)
        rows[2]["contacts"] = [{"body_a": 1, "body_b": 0, "state": "SPECULATIVE"}]
        rows[3]["contacts"] = [{"body_a": 0, "body_b": 1, "state": "TOUCHING"}]
        rows[3]["bodies"][1]["center"] = [0.2, 0, 0]
        rows[-1]["touching_peak"].update(value=1, index=2)
        rows[3]["joints"][0].update(target_pose="REST_POSE", cone_angle=12, target_rotation_cs=UNIT)
        rows[4]["joints"][0].update(
            enabled=False,
            active=False,
            disable_reason="AUTHOR",
            cone_angle=None,
            target_rotation_cs=None,
            anchor_b=[1, 0, 0],
        )
        summary = self.cli(rows)["summary"]
        self.assertEqual(summary["allowed"][0]["action"], "RESET")
        self.assertEqual(summary["locked_gap_m"], [])
        self.assertEqual(summary["actual_excess_deg"][0]["peak"], 2)
        curves = self.cli(rows, "--pair", "A", "1", "--joint", "J", "--distance", "D")["curves"]
        self.assertEqual(
            [c["pair"]["contact"] for c in curves], ["UNSAMPLED", "SPECULATIVE", "TOUCHING", "NO_MANIFOLD"]
        )
        self.assertEqual(curves[2]["pair"]["overlap_m"], 0)
        self.assertAlmostEqual(curves[1]["joint"]["request_excess_deg"], 65)
        self.assertEqual(curves[1]["joint"]["actual_excess_deg"], 0)
        self.assertIsNone(curves[2]["joint"]["request_excess_deg"])
        self.assertIsNone(curves[3]["joint"]["anchor_m"])
        self.assertAlmostEqual(curves[1]["distance"]["deviation_m"], 0.03)
        rows[0]["joints"][0].update(disable_collisions=True, limit_pose="ANIMATION")
        rows[0]["distance_joints"][0]["disable_collisions"] = True
        for spec in rows[0]["bodies"]:
            spec.update(group=3, mask=216, non_collision_set=1)
        summary = self.cli(rows)["summary"]
        self.assertEqual(summary["allowed"], [])
        self.assertEqual(summary["actual_excess_deg"], [])
        self.assertAlmostEqual(summary["blocked"][0]["peak"], 0.01)
        self.assertEqual(len(summary["blocked"][0]["blocked_by"]), 5)

    def test_drop(self):
        rows = recording(3)
        rows[2]["root"].update(displacement=[0, -0.1, 0], rotation=spin(1, 45))
        rows[3]["root"].update(displacement=[0, -0.15, 0], rotation=spin(1, 90))
        rows[2]["pose"][0]["t"] = [0, 0.1, 0]
        rows[3]["pose"][0]["t"] = [0, 0.2, 0]
        rows[2]["pose"][1]["R"] = spin(2, 10)
        rows[2]["delta"][0]["Q"] = spin(2, 60)
        rows[3]["pose"][1]["R"] = spin(2, 70)
        curves = self.cli(rows, "--body", "B", "--bone", "cloth", "--direction", "0", "-1", "0")["curves"]
        for i, expected in enumerate(((-2, 0, 10, 60), (-3, -1, 70, 0)), 1):
            root, body, bone = (curves[i][name] for name in ("root", "body", "bone"))
            for actual, value in zip(
                (root["vy"], body["reference_vy"], bone["animation_down_deg"], bone["direction_delta_deg"]),
                expected,
            ):
                self.assertAlmostEqual(actual, value)
            self.assertAlmostEqual(body["gravity_factor"], 1.5)
            self.assertAlmostEqual(bone["final_down_deg"], 70)
        cut = self.cli(rows, "--body", "1", "--start", "2")["curves"][0]
        self.assertAlmostEqual(cut["root"]["delta_vy"], -1)
        self.assertAlmostEqual(cut["body"]["reference_delta_vy"], -1)
        self.assertAlmostEqual(cut["root"]["turn_deg"], 45)

    def test_turning_seam(self):
        rows = recording(5)
        rows[2]["delta"][0]["Q"] = spin(2, 60)
        rows[3]["pose"][1]["R"] = spin(2, 60)
        rows[4]["pose"][1]["R"] = [-x for x in spin(2, 60)]
        rows[4]["root"]["rotation"] = spin(1, 120)
        rows[5]["root"]["rotation"] = [-x for x in spin(1, 120)]
        rows[5]["delta"][0]["d"] = [0.03, 0, 0]
        rows[5]["pose"][1]["cubes_hidden"] = True
        seam = ("--seam", "root", "1")
        self.assertEqual(self.cli(rows, *seam)["curves"][1]["seam"]["final_m"], 0)
        curves = self.cli(
            rows,
            *seam,
            "--offset-a",
            ".04",
            "0",
            "0",
            "--offset-b",
            ".04",
            "0",
            "0",
            "--bone",
            "1",
            "--joint",
            "0",
        )["curves"]
        self.assertEqual(curves[1]["joint"]["anchor_m"], 0)
        self.assertAlmostEqual(curves[1]["seam"]["change_m"], 0.04)
        self.assertAlmostEqual(curves[2]["seam"]["change_m"], 0)
        self.assertAlmostEqual(curves[3]["bone"]["step_deg"], 0)
        self.assertAlmostEqual(curves[4]["root"]["turn_deg"], 0)
        self.assertAlmostEqual(curves[4]["seam"]["final_m"], 0.03)
        self.assertEqual(curves[4]["seam"]["visible"], [True, False])

    def test_fk(self):
        rows = recording(7)
        rows[1]["delta"][0]["Q"] = spin(2, 90)
        rows[2]["pose"][1]["R"] = spin(2, 90)
        rows[2]["delta"][0]["Q"] = spin(0, 90)
        rows[3]["pose"][1].update(cubes_hidden=True, s=[2, 3, 4])
        rows[4]["pose"][1]["children_hidden"] = True
        rows[5]["pose"][1]["s"] = [0, 1, 1]
        rows[6]["pose"][1]["R"] = None
        rows[7] = sample(6, True)
        curves = self.cli(rows, "--seam", "tip", "cloth", "--offset-b", "0", "1", "0", "--bone", "tip")["curves"]
        for i, j, expected in ((0, 0, [0, 0.1, 0]), (1, 1, [0, 0, 1]), (2, 0, [0.2, 0, 0]), (6, 0, [0.1, 0, 0])):
            for x, y in zip(curves[i]["seam"]["final_points"][j], expected):
                self.assertAlmostEqual(x, y)
        self.assertEqual(curves[2]["seam"]["visible"], [True, False])
        for curve in curves[3:6]:
            self.assertIsNone(curve["seam"]["final_m"])
            self.assertFalse(curve["bone"]["measurable"])

    def test_intervals(self):
        rows = recording(4)
        for row, x in zip(rows[1:-1], [0.01, 0.02, 0.02, 0]):
            row["joints"][0]["anchor_b"] = [x, 0, 0]
        rows[-1]["joints"][0].update(value=0.02, index=1)
        peak = self.cli(rows)["summary"]["locked_gap_m"][0]
        self.assertEqual((peak["peak"], peak["index"], peak["time_s"]), (0.02, 1, 2))

        def runs(*args):
            return self.cli(rows, "--joint", "0", "--threshold", "anchor_m", ".01", *args)["intervals"][
                "anchor_m"
            ]["runs"]

        self.assertEqual(runs(), [{"first": 1, "last": 2, "count": 2, "span_s": 0.05}])
        self.assertEqual(runs("--start", "2"), [{"first": 2, "last": 2, "count": 1, "span_s": 0}])
        rows[3] = sample(2, True)
        rows[3]["joints"][0]["anchor_b"] = [0.02, 0, 0]
        self.assertEqual([r["span_s"] for r in runs()], [0, 0])
        rows[3].update(action="ADVANCE", dt_s=0.05, contacts_sampled=True)
        rows.insert(3, {"type": "event", "frame": 2, "time_s": 3, "reason": "INVALID_INPUT", "diagnostic": None})
        rows[-1]["events"] = 1
        self.assertEqual([r["span_s"] for r in runs()], [0, 0])
        self.assertIsNone(self.cli(rows, "--bone", "tip")["curves"][2]["bone"]["step_deg"])

    def test_validation(self):
        rows = recording(0)
        empty = self.cli(rows)
        self.assertEqual(empty["coverage"]["count"], 0)
        self.assertEqual(empty["reason"], "BACKLOG")
        self.cli(rows[:-1], error="missing end")
        self.cli(rows + rows[-1:], error="after end")
        self.cli([dict(rows[0], version=2), rows[-1]], error="version")
        self.cli([rows[0], dict(rows[-1], events=1)], error="count")
        rows = recording(2)
        rows[0]["bodies"][0]["name"] = "B"
        self.cli(rows, "--body", "B", error="ambiguous")
        self.cli(rows, "--body", "0")
        rows[2]["contacts"] = [{"body_a": 0, "body_b": 2, "state": "TOUCHING"}]
        self.cli(rows, "--end", "0", error="line 3")
        rows[0]["slots"] = [2]
        self.cli(rows, error="slots")
        rows[0]["bones"][1]["parent"] = 1
        self.cli(rows, error="parent")

    def test_discontinuity_and_playback(self):
        rows = recording(4)
        rows[1]["animations"] = None
        clip = {
            "controller": "layer",
            "hierarchy": "parent",
            "phase": "RUNNING",
            "animation": "walk",
            "clip_s": 0.15,
            "transition_s": None,
            "blend_weight": 0.4,
        }
        rows[2]["animations"] = [dict(clip, layer=0), dict(clip, layer=1)]
        rows[3]["bodies"][1].update(enabled=False, disable_reason="HIDDEN", gravity_factor=None)
        rows[3]["joints"][0].update(enabled=False, disable_reason="ENDPOINT", target_rotation_cs=None)
        rows[3]["distance_joints"][0].update(enabled=False, disable_reason="ENDPOINT")
        report = self.cli(
            rows, "--body", "1", "--bone", "cloth", "--pair", "0", "1", "--threshold", "overlap_m", "0"
        )
        self.assertEqual([r["count"] for r in report["intervals"]["overlap_m"]["runs"]], [2, 1])
        curves = report["curves"]
        self.assertIsNone(curves[0]["animations"])
        self.assertEqual(curves[1]["animations"], rows[2]["animations"])
        self.assertEqual(curves[2]["animations"], [])
        self.assertIsNone(curves[2]["body"]["gravity_factor"])
        self.assertIsNone(curves[3]["body"]["reference_vy"])
        self.assertIsNone(curves[3]["bone"]["step_deg"])

    def test_query_and_unbound(self):
        rows = recording(1)
        rows[0]["bodies"][1].update(bone=None, mode=1, name="0")
        rows[0]["slots"] = []
        rows[1]["delta"] = []
        self.assertAlmostEqual(self.cli(rows, "--pair", "0", "name:0")["curves"][0]["pair"]["overlap_m"], 0.01)
        self.cli(rows, "--bone", "tip", "--direction", "0", "0", "0", error="nonzero")
        self.cli(rows, "--threshold", "step_deg", "1", error="requires --bone")
        self.cli(rows, "--pair", "1", "name:0", error="different bodies")
        self.cli(rows, "--body", "2", error="range")
        self.cli(rows, "--bone", "bad", error="unknown")


if __name__ == "__main__":
    unittest.main()
