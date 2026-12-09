package com.elfmcys.ysm.client.physics.debug;

import com.elfmcys.ysm.client.physics.debug.PhysicsDebugController.View;
import com.elfmcys.ysm.natives.render.PhysicsDebugSnapshot.ContactState;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsAxisDampingProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsDistanceJointProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsJointProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsMode;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsTargetPose;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsVec3Proto;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.StringJoiner;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.Mth;
import org.jetbrains.annotations.Nullable;

public final class PhysicsDebugHud {
    private static final int MAX_PANEL_WIDTH = 432;
    private static final int MARGIN = 6;

    private PhysicsDebugHud() {}

    public static void render(GuiGraphics graphics, int screenWidth, int screenHeight, View view) {
        var font = Minecraft.getInstance().font;
        var page = layout(font, screenWidth, screenHeight, lines(view), view.page());
        if (page == null)
            return;
        PhysicsDebugController.publishPageCount(page.count());
        int lineHeight = font.lineHeight + 1;
        int rows = page.rows().size() + (page.footer() == null ? 0 : 1);
        int height = 2 * MARGIN + (int)Math.ceil(rows * lineHeight * page.scale());
        graphics.fill(MARGIN, MARGIN, MARGIN + page.width(), MARGIN + height, 0xE51B212B);
        var pose = graphics.pose();
        pose.pushPose();
        try {
            pose.translate(2 * MARGIN, 2 * MARGIN, 0);
            pose.scale(page.scale(), page.scale(), 1);
            for (int i = 0; i < page.rows().size(); i++) {
                graphics.drawString(font, page.rows().get(i), 0, i * lineHeight, 0xFFE8ECF3, false);
            }
            if (page.footer() != null) {
                pose.translate(0, page.rows().size() * lineHeight, 0);
                float fit = Math.min(1F, (page.width() - 2 * MARGIN) / (page.scale() * font.width(page.footer())));
                pose.scale(fit, fit, 1);
                graphics.drawString(font, page.footer(), 0, 0, 0xFFB9C5D6, false);
            }
        } finally {
            pose.popPose();
        }
    }

    private static @Nullable Page layout(Font font, int screenWidth, int screenHeight, List<Component> content,
        int requestedPage) {
        int width =
            Math.min(Math.min(MAX_PANEL_WIDTH, screenWidth - 2 * MARGIN), Math.max(112, screenWidth / 2 - 2 * MARGIN));
        int textWidth = width - 2 * MARGIN;
        int textHeight = screenHeight - 4 * MARGIN;
        if (textWidth <= 0 || textHeight <= 0)
            return null;
        int lineHeight = font.lineHeight + 1;
        var rows = wrap(font, content, textWidth);
        float scale = 1F;
        if (rows.size() * lineHeight > textHeight) {
            scale = 0.75F;
            rows = wrap(font, content, (int)(textWidth / scale));
        }
        int maxRows = (int)(textHeight / (lineHeight * scale));
        if (maxRows == 0)
            return null;
        if (rows.size() <= maxRows)
            return new Page(width, scale, rows, 1, null);
        int contentRows = Math.max(1, maxRows - 1);
        int count = (rows.size() + contentRows - 1) / contentRows;
        int page = Mth.clamp(requestedPage, 1, count);
        int first = (page - 1) * contentRows;
        var footer = maxRows > 1 ? text("page", page, count) : null;
        return new Page(width, scale, rows.subList(first, Math.min(first + contentRows, rows.size())), count, footer);
    }

    private static List<FormattedCharSequence> wrap(Font font, List<Component> content, int width) {
        var rows = new ArrayList<FormattedCharSequence>();
        for (var line : content)
            rows.addAll(font.split(line, width));
        return rows;
    }

    private record Page(int width, float scale, List<FormattedCharSequence> rows, int count,
        @Nullable Component footer) {
    }

    static List<Component> lines(View view) {
        var lines = new ArrayList<Component>();
        lines.add(text("title", text("layer." + key(view.layer()))).withStyle(ChatFormatting.AQUA));
        var selection = view.selection();
        switch (selection.kind()) {
            case ALL -> {
                var model = view.definition();
                lines.add(text("overview", model.rigidBodies().size(),
                    model.joints().size() + model.distanceJoints().size()));
                if (view.lastInvalidInput() != null)
                    lines.add(text("invalid_input", view.lastInvalidInput().describe()).withStyle(ChatFormatting.YELLOW));
                if (view.snapshot() == null || !view.snapshot().contactsSampled())
                    lines.add(text("contact.unsampled").withStyle(ChatFormatting.YELLOW));
            }
            case NODE -> body(lines, view, selection.first());
            case PAIR -> pair(lines, view, selection.first(), selection.second());
            case CONSTRAINT -> constraint(lines, view, selection.first());
        }
        return lines;
    }

    private static void body(List<Component> lines, View view, int index) {
        var body = view.definition().rigidBodies().get(index);
        var sample = view.snapshot() == null ? null : view.snapshot().body(index);
        lines.add(text("body", indexed(index, body.name().orElse("")), body.modeUnsafe().getNumber())
            .withStyle(ChatFormatting.YELLOW));
        lines.add(text("bone", body.hasBone() ? body.boneUnsafe() : text("no_bone")));
        lines.add(sample == null ? text("body.unsampled")
            : text("body.state", number(sample.scale()), text("body." + key(sample.disableReason()))));
        lines.add(text("mass_damping", number(body.mass().orElse(0F)), number(body.linearDampingUnsafe()),
            number(body.angularDampingUnsafe())));
        lines.add(text("material", number(body.frictionUnsafe()), number(body.restitutionUnsafe())));
        lines.add(text("gravity", number(body.gravityScale().orElse(1F)), number(body.gravityFalloff().orElse(0F))));
        lines.add(text("immobile", number(body.immobile().orElse(0F)),
            body.hasImmobileRefBone() ? body.immobileRefBoneUnsafe() : text("entity_root")));
        lines.add(text("group", body.collisionGroupUnsafe(),
            String.format(Locale.ROOT, "0x%04X", body.nonCollisionMaskUnsafe())));
        if (body.nonCollisionSet().orElse(0) != 0)
            lines.add(text("non_collision_set", body.nonCollisionSetUnsafe()));
    }

    private static void pair(List<Component> lines, View view, int first, int second) {
        var model = view.definition();
        var a = model.rigidBodies().get(first);
        var b = model.rigidBodies().get(second);
        boolean forward = (a.nonCollisionMaskUnsafe() & (1 << b.collisionGroupUnsafe())) != 0;
        boolean reverse = (b.nonCollisionMaskUnsafe() & (1 << a.collisionGroupUnsafe())) != 0;
        int setA = a.nonCollisionSet().orElse(0);
        int setB = b.nonCollisionSet().orElse(0);
        boolean sameSet = first != second && setA != 0 && setA == setB;
        boolean layers = first != second && !a.hasNone() && !b.hasNone()
            && (a.modeUnsafe() != PhysicsMode.MODE_0_BONE || b.modeUnsafe() != PhysicsMode.MODE_0_BONE);
        var blockers = new StringJoiner(", ");
        for (int i = 0; i < model.joints().size(); i++) {
            var joint = model.joints().get(i);
            int bodyA = joint.bodyAUnsafe();
            int bodyB = joint.bodyBUnsafe();
            if (joint.disableCollisions().orElse(false)
                && ((bodyA == first && bodyB == second) || (bodyA == second && bodyB == first))) {
                blockers.add(indexed(i, joint.name().orElse("")));
            }
        }
        int distanceBase = model.joints().size();
        for (int i = 0; i < model.distanceJoints().size(); i++) {
            var joint = model.distanceJoints().get(i);
            int bodyA = joint.bodyAUnsafe();
            int bodyB = joint.bodyBUnsafe();
            if (joint.disableCollisions().orElse(false)
                && ((bodyA == first && bodyB == second) || (bodyA == second && bodyB == first))) {
                blockers.add(indexed(distanceBase + i, joint.name().orElse("")));
            }
        }
        boolean allowed = layers && !forward && !reverse && !sameSet && blockers.length() == 0;
        lines.add(text("pair", bodyName(view, first), bodyName(view, second)).withStyle(ChatFormatting.YELLOW));
        lines.add(text("pair.permission", text(allowed ? "pair.allowed" : "pair.blocked"))
            .withStyle(allowed ? ChatFormatting.GREEN : ChatFormatting.YELLOW));
        lines.add(text("pair.masks", text(forward ? "pair.blocked" : "pair.allowed"),
            text(reverse ? "pair.blocked" : "pair.allowed")));
        if (sameSet)
            lines.add(text("pair.non_collision_set", setA));
        if (!layers)
            lines.add(text("pair.no_collision_layer"));
        if (blockers.length() > 0)
            lines.add(text("pair.joint_blocks", blockers.toString()));
        var contact = view.snapshot() == null ? ContactState.UNSAMPLED : view.snapshot().contact(first, second);
        lines.add(text("contact", text("contact." + key(contact))).withStyle(ChatFormatting.AQUA));
    }

    private static void constraint(List<Component> lines, View view, int index) {
        int sixDofCount = view.definition().joints().size();
        if (index >= sixDofCount) {
            distanceConstraint(lines, view, index, index - sixDofCount);
            return;
        }
        var joint = view.definition().joints().get(index);
        var sample = view.snapshot() == null ? null : view.snapshot().joint(index);
        lines.add(text("joint", indexed(index, joint.name().orElse("")),
            text(joint.hasCone() ? "joint.cone" : "joint.swing_twist")).withStyle(ChatFormatting.YELLOW));
        lines.add(text("endpoints", bodyName(view, joint.bodyAUnsafe()), bodyName(view, joint.bodyBUnsafe())));
        if (sample == null) {
            lines.add(text("joint.unsampled"));
        } else {
            lines.add(sample.hardLimitChild() < 0 ? text("joint.auxiliary")
                : text("joint.parent", bodyName(view, sample.hardLimitChild())));
            if (sample.enabled()) {
                double dx = sample.ax() - sample.bx(), dy = sample.ay() - sample.by(), dz = sample.az() - sample.bz();
                lines.add(text("joint.enabled", number(Math.sqrt(dx * dx + dy * dy + dz * dz))));
                lines.add(text("joint.axis_angle", degrees(sample.coneAngle())));
                if (Float.isNaN(sample.twist())) {
                    lines.add(text("joint.singular").withStyle(ChatFormatting.LIGHT_PURPLE));
                } else if (joint.hasCone()) {
                    lines.add(text("joint.twist_reading", degrees(sample.twist())));
                } else {
                    lines.add(text("joint.pyramid_reading", degrees(sample.twist()), degrees(sample.swingY()),
                        degrees(sample.swingZ())));
                }
            } else {
                lines.add(text("joint.disabled").withStyle(ChatFormatting.LIGHT_PURPLE));
            }
        }
        lines.add(text("joint.target", text("target." + key(joint.targetPose().orElse(PhysicsTargetPose.REST_POSE)))));
        lines.add(text("joint.translation", vector(joint.translationLimitMin()), vector(joint.translationLimitMax())));
        if (joint.hasCone()) {
            var limit = joint.cone();
            lines.add(text("joint.twist_limit", range(limit.twistMinUnsafe(), limit.twistMaxUnsafe())));
            lines.add(text("joint.cone_limit", degrees(limit.coneHalfAngleUnsafe())));
        } else {
            var limit = joint.swingTwist();
            lines.add(text("joint.twist_limit", range(limit.twistMinUnsafe(), limit.twistMaxUnsafe())));
            lines.add(text("joint.pyramid_limit", range(limit.swingYMinUnsafe(), limit.swingYMaxUnsafe()),
                range(limit.swingZMinUnsafe(), limit.swingZMaxUnsafe())));
        }
        springs(lines, joint);
    }

    private static void distanceConstraint(List<Component> lines, View view, int displayIndex, int distanceIndex) {
        PhysicsDistanceJointProto joint = view.definition().distanceJoints().get(distanceIndex);
        var sample = view.snapshot() == null ? null : view.snapshot().distanceJoint(distanceIndex);
        lines.add(text("joint", indexed(displayIndex, joint.name().orElse("")), text("joint.distance"))
            .withStyle(ChatFormatting.YELLOW));
        lines.add(text("endpoints", bodyName(view, joint.bodyAUnsafe()), bodyName(view, joint.bodyBUnsafe())));
        if (sample == null) {
            lines.add(text("joint.unsampled"));
        } else if (sample.enabled()) {
            double dx = sample.ax() - sample.bx(), dy = sample.ay() - sample.by(), dz = sample.az() - sample.bz();
            lines.add(text("joint.enabled", number(Math.sqrt(dx * dx + dy * dy + dz * dz))));
            lines.add(text("joint.distance_live", number(sample.minDistance()), number(sample.maxDistance())));
        } else {
            lines.add(text("joint.disabled").withStyle(ChatFormatting.LIGHT_PURPLE));
        }
        lines.add(text("joint.distance_bounds", number(joint.minDistanceUnsafe()), number(joint.maxDistanceUnsafe())));
        switch (joint.springCase()) {
            case NONE -> lines.add(text("spring.distance_hard"));
            case FREQUENCY -> {
                var spring = joint.frequency();
                lines.add(text("spring.distance_frequency", number(spring.frequencyHzUnsafe()),
                    number(spring.dampingRatioUnsafe())));
            }
            case STIFFNESS -> {
                var spring = joint.stiffness();
                lines.add(text("spring.distance_stiffness", number(spring.stiffnessUnsafe()),
                    number(spring.dampingUnsafe())));
            }
        }
    }

    private static void springs(List<Component> lines, PhysicsJointProto joint) {
        if (joint.hasFrequency()) {
            var spring = joint.frequency();
            lines.add(text("spring.frequency"));
            lines.add(text("spring.frequency_linear", vector(spring.linearFrequencyHz()),
                vector(spring.linearDampingRatio())));
            lines.add(text("spring.frequency_angular", vector(spring.angularFrequencyHz()),
                vector(spring.angularDampingRatio())));
        } else {
            var spring = joint.stiffness();
            lines.add(text("spring.stiffness"));
            lines.add(text("spring.stiffness_linear", vector(spring.linearStiffness()),
                vector(spring.linearDampingUnsafe())));
            lines.add(text("spring.stiffness_angular", vector(spring.angularStiffness()),
                vector(spring.angularDampingUnsafe())));
        }
    }

    private static String bodyName(View view, int index) {
        return indexed(index, view.definition().rigidBodies().get(index).name().orElse(""));
    }

    private static String indexed(int index, String name) {
        return name.isEmpty() ? "#" + index : "#" + index + " " + name;
    }

    private static String vector(PhysicsVec3Proto value) {
        return vector(value.xUnsafe(), value.yUnsafe(), value.zUnsafe());
    }

    private static String vector(@Nullable PhysicsAxisDampingProto value) {
        return value == null ? "(0, 0, 0)" : vector(value.x().orElse(0F), value.y().orElse(0F), value.z().orElse(0F));
    }

    private static String vector(float x, float y, float z) {
        return "(" + number(x) + ", " + number(y) + ", " + number(z) + ")";
    }

    private static String range(float min, float max) {
        return "[" + degrees(min) + ", " + degrees(max) + "]";
    }

    private static String degrees(float radians) {
        return number(Math.toDegrees(radians)) + "°";
    }

    private static String number(double value) {
        return String.format(Locale.ROOT, "%.5g", value == 0 ? 0D : value);
    }

    private static MutableComponent text(String key, Object... arguments) {
        return Component.translatable("hud.ysm.physics." + key, arguments);
    }

    private static String key(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
