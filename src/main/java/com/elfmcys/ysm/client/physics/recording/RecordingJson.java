package com.elfmcys.ysm.client.physics.recording;

import com.elfmcys.ysm.client.physics.debug.PhysicsObservation.*;
import com.elfmcys.ysm.natives.render.PhysicsDebugSnapshot;
import com.elfmcys.ysm.natives.render.PhysicsDebugSnapshot.ContactState;
import com.elfmcys.ysm.natives.render.PhysicsDebugSnapshot.Quat;
import com.elfmcys.ysm.natives.render.PhysicsDebugSnapshot.Vec3;
import com.google.gson.stream.JsonWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.util.Arrays;
import java.util.UUID;

/** Writer-thread only. The explicit field list is also the privacy boundary for shared recordings. */
final class RecordingJson {
    private final Writer out;
    private JsonWriter json;
    private final Peak touching = new Peak();
    private final Peak[] joints;
    private final Peak[] distances;
    private int samples;
    private int events;
    private int touchingCount;

    RecordingJson(Writer out, UUID id, Header header) throws IOException {
        this.out = out;
        this.joints = peaks(header.joints().size());
        this.distances = peaks(header.distances().size());
        begin("header");
        json.name("version").value(1).name("id").value(id.toString()).name("source").value("WORLD");
        json.name("units").beginObject().name("length").value("m").name("angle").value("deg").name("time").value("s")
            .name("mass").value("kg").name("gravity").value("m/s²").name("quaternion").value("XYZW").endObject();
        json.name("role").value(header.role().name()).name("model_id").value(header.modelId()).name("target_id")
            .value(header.targetId()).name("definition_hash").value(header.definitionHash());
        json.name("bones").beginArray();
        for (var bone : header.bones()) {
            json.beginObject().name("name").value(bone.name());
            index("parent", bone.parent());
            vector("p", bone.pivot());
            json.endObject();
        }
        json.endArray().name("slots").beginArray();
        for (var slot : header.slots())
            json.value(slot);
        json.endArray().name("bodies").beginArray();
        for (var body : header.bodies()) {
            json.beginObject().name("name").value(body.name());
            index("bone", body.bone());
            index("immobile_ref_bone", body.referenceBone());
            json.name("mode").value(body.mode()).name("shape").value(body.shape()).name("group").value(body.group())
                .name("mask").value(body.mask()).name("non_collision_set")
                .value(Integer.toUnsignedLong(body.nonCollisionSet())).name("additional_inertia")
                .value(body.additionalInertia()).endObject();
        }
        json.endArray().name("joints").beginArray();
        for (var joint : header.joints()) {
            constraint(joint.name(), joint.bodyA(), joint.bodyB(), joint.disableCollisions(), joint.spring());
            index("hard_limit_child", joint.hardLimitChild());
            json.name("limit").value(joint.limit()).name("limit_pose").value(joint.limitPose().name()).endObject();
        }
        json.endArray().name("distance_joints").beginArray();
        for (var joint : header.distances()) {
            constraint(joint.name(), joint.bodyA(), joint.bodyB(), joint.disableCollisions(), joint.spring());
            json.endObject();
        }
        json.endArray();
        end();
    }

    private void constraint(String name, int a, int b, boolean disabled, String spring) throws IOException {
        json.beginObject().name("name").value(name).name("body_a").value(a).name("body_b").value(b)
            .name("disable_collisions").value(disabled).name("spring").value(spring);
    }

    void append(Update update) throws IOException {
        begin(update.result() instanceof Sample ? "sample" : "event");
        json.name("frame").value(update.frame()).name("time_s").value(update.timeSeconds());
        if (update.result() instanceof Sample sample) {
            json.name("index").value(samples).name("action").value(sample.action().name()).name("dt_s")
                .value(sample.dtSeconds());
            animation(sample);
            physics(sample.snapshot());
            samples++;
        } else {
            var failure = (Failure)update.result();
            json.name("reason").value(failure.reason().name()).name("diagnostic");
            var diagnostic = failure.diagnostic();
            if (diagnostic == null) {
                json.nullValue();
            } else {
                json.beginObject().name("reason").value(diagnostic.reason().name());
                index("bone", diagnostic.boneSlot());
                json.name("name").value(diagnostic.boneName()).endObject();
            }
            events++;
        }
        end();
    }

    private void animation(Sample sample) throws IOException {
        json.name("root").beginObject();
        quaternion("rotation", sample.rotation());
        vector("displacement", sample.displacement());
        json.endObject().name("animations");
        if (sample.animations() == null) {
            json.nullValue();
        } else {
            json.beginArray();
            for (var clip : sample.animations()) {
                json.beginObject().name("controller").value(clip.controller()).name("hierarchy").value(clip.hierarchy())
                    .name("layer").value(clip.layer()).name("animation").value(clip.animation()).name("phase")
                    .value(clip.phase().name());
                optional("clip_s", clip.clipSeconds());
                optional("transition_s", clip.transitionSeconds());
                optional("blend_weight", clip.blendWeight());
                json.endObject();
            }
            json.endArray();
        }
        var pose = sample.pose();
        json.name("pose").beginArray();
        for (int i = 0; i < pose.size(); i++) {
            json.beginObject();
            vector("t", pose.translation(i));
            quaternion("R", pose.rotation(i));
            vector("s", pose.scale(i));
            json.name("cubes_hidden").value(pose.cubesHidden(i)).name("children_hidden").value(pose.childrenHidden(i))
                .endObject();
        }
        var delta = sample.delta();
        json.endArray().name("delta").beginArray();
        for (int i = 0; i < delta.size(); i++) {
            json.beginObject();
            vector("d", delta.translation(i));
            quaternion("Q", delta.rotation(i));
            json.endObject();
        }
        json.endArray();
    }

    private void physics(PhysicsDebugSnapshot snapshot) throws IOException {
        vector("gravity", snapshot.gravity());
        json.name("bodies").beginArray();
        for (int i = 0; i < snapshot.bodyCount(); i++) {
            var b = snapshot.body(i);
            state(b.active(), b.enabled(), b.disableReason());
            vector("center", b.px(), b.py(), b.pz());
            quaternion("rotation", b.qx(), b.qy(), b.qz(), b.qw());
            json.name("size").beginArray();
            if (b.shape() != 0)
                json.value(b.radiusOrX());
            if (b.shape() == 2 || b.shape() == 3)
                json.value(b.y());
            if (b.shape() == 2)
                json.value(b.z());
            json.endArray().name("scale").value(b.scale());
            optional("mass", b.mass());
            optional("gravity_factor", snapshot.gravityFactor(i));
            json.name("gravity_scale").value(b.gravityScale()).name("gravity_falloff").value(b.gravityFalloff())
                .name("immobile").value(b.immobile()).name("linear_decay_rate").value(b.linearDecayRate())
                .name("angular_decay_rate").value(b.angularDecayRate()).name("friction").value(b.friction())
                .name("restitution").value(b.restitution()).endObject();
        }
        json.endArray().name("joints").beginArray();
        for (int i = 0; i < joints.length; i++) {
            var j = snapshot.joint(i);
            state(j.active(), j.enabled(), j.disableReason());
            anchors(joints[i], j.enabled(), j.ax(), j.ay(), j.az(), j.bx(), j.by(), j.bz());
            json.name("translation_locked").value(j.translationLocked());
            quaternion("rotation_a", j.qx(), j.qy(), j.qz(), j.qw());
            angle("twist_min", j.twistMin());
            angle("twist_max", j.twistMax());
            angle("twist", j.twist());
            angle("swing_y_min", j.swingYMin());
            angle("swing_y_max", j.swingYMax());
            angle("swing_y", j.swingY());
            angle("swing_z_min", j.swingZMin());
            angle("swing_z_max", j.swingZMax());
            angle("swing_z", j.swingZ());
            angle("cone_half_angle", j.coneHalfAngle());
            angle("cone_angle", Float.isFinite(j.coneHalfAngle()) ? j.coneAngle() : Float.NaN);
            json.name("target_pose").value(j.targetPose().name());
            quaternion("target_rotation_cs", j.targetRotation());
            vector("target_position_cs", j.enabled() ? j.targetPosition() : null);
            vector("linear_spring_p1", j.linearSpringP1());
            vector("linear_spring_p2", j.linearSpringP2());
            vector("angular_spring_p1", j.angularSpringP1());
            vector("angular_spring_p2", j.angularSpringP2());
            json.endObject();
        }
        json.endArray().name("distance_joints").beginArray();
        for (int i = 0; i < distances.length; i++) {
            var j = snapshot.distanceJoint(i);
            state(j.active(), j.enabled(), j.disableReason());
            anchors(distances[i], j.enabled(), j.ax(), j.ay(), j.az(), j.bx(), j.by(), j.bz());
            json.name("min_distance").value(j.minDistance()).name("max_distance").value(j.maxDistance())
                .name("spring_p1").value(j.springP1()).name("spring_p2").value(j.springP2()).endObject();
        }
        json.endArray().name("contacts_sampled").value(snapshot.contactsSampled()).name("contacts").beginArray();
        if (snapshot.contactsSampled()) {
            touchingCount = 0;
            snapshot.forEachContact(this::contact);
            touching.add(touchingCount, samples);
        }
        json.endArray();
    }

    private void contact(int a, int b, ContactState state) {
        try {
            json.beginObject().name("body_a").value(a).name("body_b").value(b).name("state").value(state.name())
                .endObject();
            if (state == ContactState.TOUCHING)
                touchingCount++;
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private void state(boolean active, boolean enabled, Enum<?> reason) throws IOException {
        json.beginObject().name("active").value(active).name("enabled").value(enabled).name("disable_reason")
            .value(reason.name());
    }

    private void anchors(Peak peak, boolean enabled, float ax, float ay, float az, float bx, float by, float bz)
        throws IOException {
        vector("anchor_a", ax, ay, az);
        vector("anchor_b", bx, by, bz);
        if (enabled) {
            double x = (double)ax - bx, y = (double)ay - by, z = (double)az - bz;
            peak.add(Math.sqrt(x * x + y * y + z * z), samples);
        }
    }

    void finish(String reason) throws IOException {
        begin("end");
        json.name("reason").value(reason).name("samples").value(samples).name("events").value(events)
            .name("touching_peak");
        peak(touching);
        json.name("joints").beginArray();
        for (var joint : joints)
            peak(joint);
        json.endArray().name("distance_joints").beginArray();
        for (var distance : distances)
            peak(distance);
        json.endArray();
        end();
    }

    private static final class Peak {
        int index = -1;
        double value;

        void add(double next, int sample) {
            if (index < 0 || next > value) {
                index = sample;
                value = next;
            }
        }
    }

    private static Peak[] peaks(int count) {
        var peaks = new Peak[count];
        Arrays.setAll(peaks, i -> new Peak());
        return peaks;
    }

    private void peak(Peak peak) throws IOException {
        json.beginObject().name("value");
        if (peak.index < 0)
            json.nullValue();
        else
            json.value(peak.value);
        index("index", peak.index);
        json.endObject();
    }

    private void begin(String type) throws IOException {
        json = new JsonWriter(out);
        json.beginObject().name("type").value(type);
    }

    private void end() throws IOException {
        json.endObject();
        out.write('\n');
    }

    private void index(String key, int value) throws IOException {
        json.name(key);
        if (value < 0)
            json.nullValue();
        else
            json.value(value);
    }

    private void angle(String key, float radians) throws IOException {
        json.name(key);
        if (Float.isFinite(radians))
            json.value(Math.toDegrees(radians));
        else
            json.nullValue();
    }

    private void optional(String key, Float value) throws IOException {
        json.name(key);
        if (value != null && Float.isFinite(value))
            json.value(value);
        else
            json.nullValue();
    }

    private void vector(String key, Vec3 value) throws IOException {
        if (value == null)
            json.name(key).nullValue();
        else
            vector(key, value.x(), value.y(), value.z());
    }

    private void vector(String key, float x, float y, float z) throws IOException {
        json.name(key);
        if (Float.isFinite(x) && Float.isFinite(y) && Float.isFinite(z))
            json.beginArray().value(x).value(y).value(z).endArray();
        else
            json.nullValue();
    }

    private void quaternion(String key, Quat value) throws IOException {
        quaternion(key, value.x(), value.y(), value.z(), value.w());
    }

    private void quaternion(String key, float x, float y, float z, float w) throws IOException {
        json.name(key);
        if (Float.isFinite(x) && Float.isFinite(y) && Float.isFinite(z) && Float.isFinite(w))
            json.beginArray().value(x).value(y).value(z).value(w).endArray();
        else
            json.nullValue();
    }
}
