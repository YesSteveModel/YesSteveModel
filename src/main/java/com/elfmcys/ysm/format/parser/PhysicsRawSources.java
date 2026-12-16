package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.format.parser.PhysicsRawParser.Json;
import com.elfmcys.ysm.format.schema.model.physics.PhysicsParameters;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsAxisDampingProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsObject;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsQuantity;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsSourceProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsTargetPose;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsTargetProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsVec3Proto;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsQuantity.*;

/** Declaration order is fixed before expansion. Each declaration owns all its final destinations. */
final class PhysicsRawSources {
    private final MolangFrontend frontend;
    private final Consumer<MolangFrontend.SourceFailure> diagnostics;
    private final List<PhysicsSourceProto.Builder> sources = new ArrayList<>();

    PhysicsRawSources(MolangFrontend frontend, Consumer<MolangFrontend.SourceFailure> diagnostics) {
        this.frontend = frontend;
        this.diagnostics = diagnostics;
    }

    void appendTo(PhysicsModelProto.Builder model) {
        for (var source : sources)
            model.addSources(source.build());
    }

    record Source(PhysicsQuantity quantity, PhysicsSourceProto.Builder builder) {
        void target(PhysicsObject object, int index, int axis, @Nullable Float base) {
            var target = PhysicsTargetProto.newBuilder().setKind(object).setField(PhysicsParameters.field(quantity));
            if (object != PhysicsObject.MODEL)
                target.setIndex(index);
            if (axis >= 0)
                target.setAxis(axis);
            if (base != null)
                target.setBase(base);
            builder.addTargets(target.build());
        }
    }

    Source declare(PhysicsQuantity quantity, Json source) throws IOException {
        var program = FrontendPrograms.compile(frontend, source.string(), MolangFrontend.SourceMode.EXPRESSION,
            source.path(), diagnostics);
        var entry = PhysicsSourceProto.newBuilder().setProgram(program).setQuantity(quantity);
        sources.add(entry);
        return new Source(quantity, entry);
    }

    record Choice<T>(@Nullable T constant, @Nullable Source source) {
        void write(PhysicsObject object, int index, Consumer<T> setter) {
            if (source != null)
                source.target(object, index, -1, null);
            else if (constant != null)
                setter.accept(constant);
        }
    }

    Choice<Boolean> active(Json item) throws IOException {
        if (!item.has("active"))
            return new Choice<>(null, null);
        var active = item.require("active");
        return active.isString() ? new Choice<>(null, declare(ACTIVE, active)) : new Choice<>(active.bool(), null);
    }

    Choice<PhysicsTargetPose> targetPose(Json item, @Nullable PhysicsTargetPose fallback) throws IOException {
        if (!item.has("target_pose")) {
            if (item.has("limit_pose")
                && item.require("limit_pose").choice(PhysicsTargetPose.class) == PhysicsTargetPose.ANIMATION)
                fallback = PhysicsTargetPose.ANIMATION;
            return new Choice<>(fallback, null);
        }
        var pose = item.require("target_pose");
        if (!pose.value().isJsonObject())
            return new Choice<>(pose.choice(PhysicsTargetPose.class), null);
        pose.fields("animation_if");
        return new Choice<>(null, declare(TARGET_POSE, pose.require("animation_if")));
    }

    void scalar(Json item, String name, PhysicsQuantity quantity, PhysicsObject object, int index,
        @Nullable Float fallback, Consumer<Float> setter) throws IOException {
        if (!item.has(name)) {
            if (fallback != null)
                setter.accept(fallback);
            return;
        }
        var value = item.require(name);
        if (value.isString())
            declare(quantity, value).target(object, index, -1, null);
        else
            setter.accept(value.number());
    }

    PhysicsVec3Proto vector(Json item, String name, PhysicsQuantity quantity, int index) throws IOException {
        if (quantity != HALF_EXTENTS && !item.has(name))
            return PhysicsRawParser.vec(0, 0, 0);
        var value = item.require(name);
        var components = value.array();
        if (components.size() != 3)
            throw value.invalid("expected three components");
        var result = PhysicsVec3Proto.newBuilder();
        var object = switch (quantity) {
            case GRAVITY -> PhysicsObject.MODEL;
            case HALF_EXTENTS, LOCAL_POSITION -> PhysicsObject.BODY;
            default -> PhysicsObject.JOINT;
        };
        component(components.get(0), quantity, object, index, 0, result::setX);
        component(components.get(1), quantity, object, index, 1, result::setY);
        component(components.get(2), quantity, object, index, 2, result::setZ);
        return result.build();
    }

    private void component(Json value, PhysicsQuantity quantity, PhysicsObject object, int index, int axis,
        Consumer<Float> setter) throws IOException {
        if (value.isString())
            declare(quantity, value).target(object, index, axis, null);
        else
            setter.accept(value.number());
    }

    PhysicsAxisDampingProto damping(Json spring, String name, PhysicsQuantity quantity, int index) throws IOException {
        var value = spring.require(name);
        var result = PhysicsAxisDampingProto.newBuilder();
        if (value.value().isJsonArray()) {
            var vector = vector(spring, name, quantity, index);
            vector.x().ifPresent(result::setX);
            vector.y().ifPresent(result::setY);
            vector.z().ifPresent(result::setZ);
        } else if (value.isString()) {
            var source = declare(quantity, value);
            for (int axis = 0; axis < 3; axis++)
                source.target(PhysicsObject.JOINT, index, axis, null);
        } else if (value.value().isJsonPrimitive()) {
            float number = value.number();
            result.setX(number).setY(number).setZ(number);
        } else {
            value.fields("x", "y", "z");
            if (value.has("x"))
                component(value.require("x"), quantity, PhysicsObject.JOINT, index, 0, result::setX);
            if (value.has("y"))
                component(value.require("y"), quantity, PhysicsObject.JOINT, index, 1, result::setY);
            if (value.has("z"))
                component(value.require("z"), quantity, PhysicsObject.JOINT, index, 2, result::setZ);
        }
        return result.build();
    }
}
