package com.elfmcys.ysm.client.physics.debug;

import com.elfmcys.ysm.client.gui.overlay.EditableOverlay;
import com.elfmcys.ysm.client.physics.debug.PhysicsDebugController.View;
import com.elfmcys.ysm.natives.render.PhysicsDebugSnapshot.Joint;
import com.elfmcys.ysm.natives.render.PhysicsDebugSnapshot.Vec3;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsMode;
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

public final class PhysicsDebugHud extends EditableOverlay {
    private static final int MAX_PANEL_WIDTH = 432;
    private static final int MARGIN = 6;

    private static final PhysicsDebugHud INSTANCE = new PhysicsDebugHud();

    private PhysicsDebugHud() {
        super("Physics overlay layout", 1F);
    }

    public static PhysicsDebugHud get() {
        return INSTANCE;
    }

    @Override
    protected Bounds defaultBounds(int screenWidth, int screenHeight) {
        int width =
            Math.min(Math.min(MAX_PANEL_WIDTH, screenWidth - 2 * MARGIN), Math.max(112, screenWidth / 2 - 2 * MARGIN));
        return new Bounds(MARGIN, MARGIN, width, screenHeight - 2 * MARGIN);
    }

    @Override
    protected Bounds render(GuiGraphics graphics, Font font, Bounds bounds) {
        if (Minecraft.getInstance().options.hideGui)
            return bounds;
        var view = PhysicsDebugController.hudView();
        if (view == null)
            return bounds;
        var page = layout(font, bounds, lines(view), view.page());
        if (page == null)
            return bounds;
        PhysicsDebugController.publishPageCount(page.count());
        int lineHeight = font.lineHeight + 1;
        int rows = page.rows().size() + (page.footer() == null ? 0 : 1);
        int height = 2 * MARGIN + Mth.ceil(rows * lineHeight * page.scale());
        int x = bounds.x();
        int y = bounds.y();
        graphics.fill(x, y, x + page.width(), y + height, 0xE51B212B);
        graphics.enableScissor(x, y, x + page.width(), y + height);
        var pose = graphics.pose();
        pose.pushPose();
        try {
            pose.translate(x + MARGIN, y + MARGIN, 0);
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
            graphics.disableScissor();
        }
        return hasCustomBounds() ? bounds : new Bounds(x, y, page.width(), height);
    }

    private @Nullable Page layout(Font font, Bounds bounds, List<Component> content, int requestedPage) {
        int textWidth = bounds.width() - 2 * MARGIN;
        int textHeight = bounds.height() - 2 * MARGIN;
        if (textWidth <= 0 || textHeight <= 0)
            return null;
        int lineHeight = font.lineHeight + 1;
        // Start wheel edits at the automatic scale, then let pagination absorb further overflow.
        if (!hasCustomScale())
            fontScale = 1F;
        float scale = Math.min(fontScale, (float)textHeight / lineHeight);
        var rows = wrap(font, content, Math.max(1, (int)(textWidth / scale)));
        if (!hasCustomScale() && rows.size() * lineHeight > textHeight && scale > 0.75F) {
            fontScale = 0.75F;
            scale = fontScale;
            rows = wrap(font, content, (int)(textWidth / scale));
        }
        int maxRows = (int)(textHeight / (lineHeight * scale));
        return paginate(bounds.width(), scale, rows, maxRows, requestedPage);
    }

    static @Nullable Page paginate(int width, float scale, List<FormattedCharSequence> rows, int maxRows,
        int requestedPage) {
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

    record Page(int width, float scale, List<FormattedCharSequence> rows, int count, @Nullable Component footer) {
    }

    static List<Component> lines(View view) {
        var lines = new ArrayList<Component>();
        lines.add(text("title", text("layer." + key(view.layer()))).withStyle(ChatFormatting.AQUA));
        if (view.snapshot() == null) {
            lines.add(text("no_sample").withStyle(ChatFormatting.YELLOW));
            if (view.lastInvalidInput() != null)
                lines.add(text("invalid_input", view.lastInvalidInput().describe()).withStyle(ChatFormatting.YELLOW));
        } else {
            lines.add(text("world_gravity", vector(view.snapshot().gravity())));
        }
        var selection = view.selection();
        switch (selection.kind()) {
            case ALL -> {
                var model = view.definition();
                lines.add(text("overview", model.rigidBodies().size(),
                    model.joints().size() + model.distanceJoints().size()));
                if (view.snapshot() != null && !view.snapshot().contactsSampled())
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
        lines.add(text("body", indexed(index, body.name().orElse("")), body.modeUnsafe().getNumber())
            .withStyle(ChatFormatting.YELLOW));
        lines.add(text("bone", body.hasBone() ? body.boneUnsafe() : text("no_bone")));
        if (view.snapshot() != null) {
            var sample = view.snapshot().body(index);
            lines.add(authorSwitch(sample.active()));
            lines.add(text("body.state", number(sample.scale()), text("body." + key(sample.disableReason()))));
            if (body.modeUnsafe() != PhysicsMode.MODE_0_BONE) {
                lines.add(text("mass_decay", number(sample.mass()), number(sample.linearDecayRate()),
                    number(sample.angularDecayRate())));
                lines.add(text("gravity", number(sample.gravityScale()), number(sample.gravityFalloff())));
                lines.add(text("immobile", number(sample.immobile()),
                    body.hasImmobileRefBone() ? body.immobileRefBoneUnsafe() : text("entity_root")));
            }
            if (!body.hasNone())
                lines.add(text("material", number(sample.friction()), number(sample.restitution())));
        }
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
        if (view.snapshot() != null) {
            var contact = view.snapshot().contact(first, second);
            lines.add(text("contact", text("contact." + key(contact))).withStyle(ChatFormatting.AQUA));
        }
    }

    private static void constraint(List<Component> lines, View view, int index) {
        int sixDofCount = view.definition().joints().size();
        if (index >= sixDofCount) {
            distanceConstraint(lines, view, index, index - sixDofCount);
            return;
        }
        var joint = view.definition().joints().get(index);
        lines.add(text("joint", indexed(index, joint.name().orElse("")),
            text(joint.hasCone() ? "joint.cone" : "joint.swing_twist")).withStyle(ChatFormatting.YELLOW));
        lines.add(text("endpoints", bodyName(view, joint.bodyAUnsafe()), bodyName(view, joint.bodyBUnsafe())));
        if (view.snapshot() == null)
            return;
        var sample = view.snapshot().joint(index);
        lines.add(authorSwitch(sample.active()));
        lines.add(sample.hardLimitChild() < 0 ? text("joint.auxiliary")
            : text("joint.parent", bodyName(view, sample.hardLimitChild())));
        if (sample.enabled()) {
            lines.add(separation(sample.ax() - sample.bx(), sample.ay() - sample.by(), sample.az() - sample.bz()));
            lines.add(text("joint.axis_angle", degrees(sample.coneAngle())));
            if (Float.isNaN(sample.twist())) {
                lines.add(text("joint.singular").withStyle(ChatFormatting.LIGHT_PURPLE));
            } else if (joint.hasCone()) {
                lines.add(text("joint.twist_reading", degrees(sample.twist())));
            } else {
                lines.add(text("joint.pyramid_reading", degrees(sample.twist()), degrees(sample.swingY()),
                    degrees(sample.swingZ())));
            }
            var rotation = sample.targetRotation();
            lines.add(text("joint.target_position", vector(sample.targetPosition())));
            lines.add(text("joint.target_rotation", number(rotation.x()), number(rotation.y()), number(rotation.z()),
                number(rotation.w())));
            float scale = view.snapshot().body(sample.bodyA()).scale();
            lines.add(text("joint.translation", scaled(joint.translationLimitMin(), scale),
                scaled(joint.translationLimitMax(), scale)));
        } else {
            lines.add(text("joint." + key(sample.disableReason())).withStyle(ChatFormatting.LIGHT_PURPLE));
        }
        lines.add(text("joint.target", text("target." + key(sample.targetPose()))));
        lines.add(text("joint.twist_limit", range(sample.twistMin(), sample.twistMax())));
        if (joint.hasCone()) {
            lines.add(text("joint.cone_limit", degrees(sample.coneHalfAngle())));
        } else {
            lines.add(text("joint.pyramid_limit", range(sample.swingYMin(), sample.swingYMax()),
                range(sample.swingZMin(), sample.swingZMax())));
        }
        springs(lines, joint.hasFrequency(), sample);
    }

    private static void distanceConstraint(List<Component> lines, View view, int displayIndex, int distanceIndex) {
        var joint = view.definition().distanceJoints().get(distanceIndex);
        lines.add(text("joint", indexed(displayIndex, joint.name().orElse("")), text("joint.distance"))
            .withStyle(ChatFormatting.YELLOW));
        lines.add(text("endpoints", bodyName(view, joint.bodyAUnsafe()), bodyName(view, joint.bodyBUnsafe())));
        if (view.snapshot() == null)
            return;
        var sample = view.snapshot().distanceJoint(distanceIndex);
        lines.add(authorSwitch(sample.active()));
        if (sample.enabled()) {
            lines.add(separation(sample.ax() - sample.bx(), sample.ay() - sample.by(), sample.az() - sample.bz()));
        } else {
            lines.add(text("joint." + key(sample.disableReason())).withStyle(ChatFormatting.LIGHT_PURPLE));
        }
        lines.add(text(sample.enabled() ? "joint.distance_live" : "joint.distance_preview",
            number(sample.minDistance()), number(sample.maxDistance())));
        switch (joint.springCase()) {
            case NONE -> lines.add(text("spring.distance_hard"));
            case FREQUENCY, STIFFNESS -> lines.add(text("spring.distance_" + key(joint.springCase()),
                number(sample.springP1()), number(sample.springP2())));
        }
    }

    private static Component authorSwitch(boolean active) {
        return text(active ? "author_on" : "author_off");
    }

    private static Component separation(double dx, double dy, double dz) {
        return text("joint.enabled", number(Math.sqrt(dx * dx + dy * dy + dz * dz)));
    }

    private static void springs(List<Component> lines, boolean frequency, Joint sample) {
        String mode = frequency ? "spring.frequency" : "spring.stiffness";
        lines.add(text(mode));
        lines.add(text(mode + "_linear", vector(sample.linearSpringP1()), vector(sample.linearSpringP2())));
        lines.add(text(mode + "_angular", vector(sample.angularSpringP1()), vector(sample.angularSpringP2())));
    }

    private static String bodyName(View view, int index) {
        return indexed(index, view.definition().rigidBodies().get(index).name().orElse(""));
    }

    private static String indexed(int index, String name) {
        return name.isEmpty() ? "#" + index : "#" + index + " " + name;
    }

    private static String scaled(PhysicsVec3Proto value, float scale) {
        return vector(value.xUnsafe() * scale, value.yUnsafe() * scale, value.zUnsafe() * scale);
    }

    private static String vector(Vec3 value) {
        return vector(value.x(), value.y(), value.z());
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
        return value == 0 ? "0" : String.format(Locale.ROOT, "%.6g", value);
    }

    private static MutableComponent text(String key, Object... arguments) {
        return Component.translatable("hud.ysm.physics." + key, arguments);
    }

    private static String key(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
