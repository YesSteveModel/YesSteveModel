package com.elfmcys.ysm.expression.host.builtin;

import com.elfmcys.ysm.api.molang.MolangContextView;
import com.elfmcys.ysm.capability.PlayerAnimatableCapability;
import com.elfmcys.ysm.client.animation.condition.InnerClassify;
import com.elfmcys.ysm.client.compat.parcool.ParCoolCompat;
import com.elfmcys.ysm.client.entity.AnimatableEntity;
import com.elfmcys.ysm.client.entity.IPreviewEntity;
import com.elfmcys.ysm.expression.annotation.BuiltinComponent;
import com.elfmcys.ysm.expression.annotation.BuiltinFunction;
import com.elfmcys.ysm.expression.host.MolangContext;
import com.elfmcys.ysm.expression.host.SubjectSample;
import com.elfmcys.ysm.expression.host.SubjectSample.Control;
import com.elfmcys.ysm.util.EquipmentUtil;
import java.util.Arrays;
import java.util.Locale;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.UseAnim;
import net.minecraftforge.registries.ForgeRegistries;
import org.apache.commons.lang3.StringUtils;

@BuiltinComponent("ctrl")
public final class ControllerPredicateBuiltins {
    private static final float MIN_CONTROL_SPEED = 0.05f;
    private static final String[] USE_ANIMATION_NAMES =
        Arrays.stream(UseAnim.values()).map(value -> value.name().toLowerCase(Locale.ENGLISH)).toArray(String[]::new);

    private ControllerPredicateBuiltins() {}

    public static void captureControl(AnimatableEntity<?> owner, float partialTicks, SubjectSample.Draft sample) {
        sample.control(owner.getEntity() instanceof LivingEntity living ? classify(owner, living, partialTicks) : null);
    }

    @BuiltinFunction("attacked")
    public static Boolean attacked(MolangContextView<Entity> context) {
        return control(context, Control.ATTACKED);
    }

    @BuiltinFunction("death")
    public static Boolean death(MolangContextView<Entity> context) {
        return control(context, Control.DEATH);
    }

    @BuiltinFunction("riptide")
    public static Boolean riptide(MolangContextView<Entity> context) {
        return control(context, Control.RIPTIDE);
    }

    @BuiltinFunction("climb")
    public static Boolean climb(MolangContextView<Entity> context) {
        return control(context, Control.CLIMB);
    }

    @BuiltinFunction("climbing")
    public static Boolean climbing(MolangContextView<Entity> context) {
        return control(context, Control.CLIMBING);
    }

    @BuiltinFunction("ride")
    public static boolean ride(MolangContextView<LivingEntity> context, int argc, String type, String filter,
        @com.elfmcys.ysm.api.annotation.DefaultValue("false") boolean unused) {
        Entity subject = context.subject();
        Entity target = switch (type) {
            case "vehicle" -> subject.getVehicle();
            case "passenger" -> subject.getFirstPassenger();
            default -> null;
        };
        if (target == null || !target.isAlive() || filter.length() < 2)
            return false;
        if (filter.charAt(0) == '$') {
            var id = ForgeRegistries.ENTITY_TYPES.getKey(target.getType());
            return id != null && filter.substring(1).equals(id.toString());
        }
        var id = ResourceLocation.tryParse(filter.substring(1));
        if (id == null)
            return false;
        var tags = ForgeRegistries.ENTITY_TYPES.tags();
        return filter.charAt(0) == '#' && tags != null && target.getType().is(tags.createTagKey(id));
    }

    @BuiltinFunction("elytra_fly")
    public static Boolean elytraFly(MolangContextView<Entity> context) {
        return control(context, Control.ELYTRA_FLY);
    }

    @BuiltinFunction("fly")
    public static Boolean fly(MolangContextView<Entity> context) {
        return control(context, Control.FLY);
    }

    @BuiltinFunction("idle")
    public static Boolean idle(MolangContextView<Entity> context) {
        return control(context, Control.IDLE);
    }

    @BuiltinFunction("jump")
    public static Boolean jump(MolangContextView<Entity> context) {
        return control(context, Control.JUMP);
    }

    @BuiltinFunction("ladder_down")
    public static Boolean ladderDown(MolangContextView<Entity> context) {
        return control(context, Control.LADDER_DOWN);
    }

    @BuiltinFunction("ladder_stillness")
    public static Boolean ladderStillness(MolangContextView<Entity> context) {
        return control(context, Control.LADDER_STILLNESS);
    }

    @BuiltinFunction("ladder_up")
    public static Boolean ladderUp(MolangContextView<Entity> context) {
        return control(context, Control.LADDER_UP);
    }

    @BuiltinFunction("run")
    public static Boolean run(MolangContextView<Entity> context) {
        return control(context, Control.RUN);
    }

    @BuiltinFunction("sleep")
    public static Boolean sleep(MolangContextView<Entity> context) {
        return control(context, Control.SLEEP);
    }

    @BuiltinFunction("sneak")
    public static Boolean sneak(MolangContextView<Entity> context) {
        return control(context, Control.SNEAK);
    }

    @BuiltinFunction("sneaking")
    public static Boolean sneaking(MolangContextView<Entity> context) {
        return control(context, Control.SNEAKING);
    }

    @BuiltinFunction("swim")
    public static Boolean swim(MolangContextView<Entity> context) {
        return control(context, Control.SWIM);
    }

    @BuiltinFunction("swim_stand")
    public static Boolean swimStand(MolangContextView<Entity> context) {
        return control(context, Control.SWIM_STAND);
    }

    @BuiltinFunction("walk")
    public static Boolean walk(MolangContextView<Entity> context) {
        return control(context, Control.WALK);
    }

    @BuiltinFunction("armor")
    public static Boolean armor(MolangContextView<Entity> context, int argc, String slot, String filter,
        @com.elfmcys.ysm.api.annotation.DefaultValue("false") boolean useTag) {
        return itemCheck(context, slot, filter, ItemCheck.ARMOR);
    }

    @BuiltinFunction("hold")
    public static Boolean hold(MolangContextView<Entity> context, int argc, String slot, String filter,
        @com.elfmcys.ysm.api.annotation.DefaultValue("false") boolean useTag) {
        return itemCheck(context, slot, filter, ItemCheck.HOLD);
    }

    @BuiltinFunction("swing")
    public static Boolean swing(MolangContextView<Entity> context, int argc, String slot, String filter,
        @com.elfmcys.ysm.api.annotation.DefaultValue("false") boolean useTag) {
        return itemCheck(context, slot, filter, ItemCheck.SWING);
    }

    @BuiltinFunction("use")
    public static Boolean use(MolangContextView<Entity> context, int argc, String slot, String filter,
        @com.elfmcys.ysm.api.annotation.DefaultValue("false") boolean useTag) {
        return itemCheck(context, slot, filter, ItemCheck.USE);
    }

    private static Boolean control(MolangContextView<Entity> context, Control expected) {
        var selected = MolangContext.internal(context).subjectSample().control();
        // The declaration carrier must still distinguish a missing sample from an inactive control.
        return selected == null ? null : selected == expected ? Boolean.TRUE : Boolean.FALSE;
    }

    private static Control classify(AnimatableEntity<?> animatable, LivingEntity entity, float partialTick) {
        Control selected = Control.NONE;
        if (!(animatable instanceof IPreviewEntity) && !hasParcoolAnimation(entity)
            && (entity.getVehicle() == null || !entity.getVehicle().isAlive())) {
            if (entity.isDeadOrDying())
                selected = Control.DEATH;
            else if (entity.isAutoSpinAttack())
                selected = Control.RIPTIDE;
            else if (entity.getPose() == Pose.SLEEPING)
                selected = Control.SLEEP;
            else if (entity.isSwimming())
                selected = Control.SWIM;
            else if (entity.getPose() == Pose.SWIMMING && isMoving(partialTick, entity)) {
                selected = Control.CLIMB;
            } else if (entity.getPose() == Pose.SWIMMING)
                selected = Control.CLIMBING;
            else if (entity.onClimbable() && verticalEntitySpeed(entity) > 0) {
                selected = Control.LADDER_UP;
            } else if (entity.onClimbable() && verticalEntitySpeed(entity) == 0) {
                selected = Control.LADDER_STILLNESS;
            } else if (entity.onClimbable())
                selected = Control.LADDER_DOWN;
            else if (isFlying(animatable, entity))
                selected = Control.FLY;
            else if (entity.getPose() == Pose.FALL_FLYING && entity.isFallFlying()) {
                selected = Control.ELYTRA_FLY;
            } else if (entity.isInWater() && !entity.onGround())
                selected = Control.SWIM_STAND;
            else if (entity.hurtTime > 0)
                selected = Control.ATTACKED;
            else if (!entity.onGround() && !entity.isInWater())
                selected = Control.JUMP;
            else if (entity.onGround() && entity.getPose() == Pose.CROUCHING && isMoving(partialTick, entity))
                selected = Control.SNEAK;
            else if (entity.onGround() && entity.getPose() == Pose.CROUCHING) {
                selected = Control.SNEAKING;
            } else if (entity.onGround() && entity.isSprinting())
                selected = Control.RUN;
            else if (entity.onGround() && isMoving(partialTick, entity))
                selected = Control.WALK;
            else
                selected = Control.IDLE;
        }
        return selected;
    }

    private static boolean isFlying(AnimatableEntity<?> animatable, LivingEntity entity) {
        if (animatable instanceof PlayerAnimatableCapability capability && !capability.isLocalPlayer()) {
            return capability.getStateTracker().isFlying();
        }
        return entity instanceof Player player && player.getAbilities().flying;
    }

    private static boolean hasParcoolAnimation(LivingEntity entity) {
        return entity instanceof Player player && ParCoolCompat.hasAnimation(player);
    }

    private static float verticalEntitySpeed(LivingEntity entity) {
        return 20 * (float)(entity.position().y - entity.yo);
    }

    private static boolean isMoving(float partialTick, LivingEntity entity) {
        return Math.abs(entity.walkAnimation.speed(partialTick)) > MIN_CONTROL_SPEED;
    }

    private static Boolean itemCheck(MolangContextView<Entity> context, String slotName, String input,
        ItemCheck operation) {

        if (!(context.subject() instanceof LivingEntity living)) {
            return null;
        }
        var slot = LivingBuiltins.slot(slotName);
        if (slot == null || operation == ItemCheck.ARMOR != slot.isArmor()) {
            return null;
        }
        if (StringUtils.isBlank(input)) {
            return Boolean.FALSE;
        }
        if (operation == ItemCheck.SWING && (!living.swinging || living.isSleeping())
            || operation == ItemCheck.USE && (!living.isUsingItem() || living.isSleeping())) {
            return Boolean.FALSE;
        }
        var tagId = input.startsWith("#") ? ResourceLocation.tryParse(input.substring(1)) : null;
        if (input.startsWith("#") && tagId == null)
            return null;
        var item = EquipmentUtil.getEquippedItem(living, slot);
        if (item.isEmpty() && input.equals("empty")) {
            return Boolean.TRUE;
        }
        if (input.length() < 2) {
            return Boolean.FALSE;
        }
        var value = input.substring(1);
        if (input.startsWith("$")) {
            var id = ForgeRegistries.ITEMS.getKey(item.getItem());
            return id != null && value.equals(id.toString()) ? Boolean.TRUE : Boolean.FALSE;
        }
        if (input.startsWith("#")) {
            var tags = ForgeRegistries.ITEMS.tags();
            return tags != null && item.is(tags.createTagKey(tagId)) ? Boolean.TRUE : Boolean.FALSE;
        }
        if (operation != ItemCheck.ARMOR && input.startsWith(":")) {
            var classify = InnerClassify.getClassify(item);
            return StringUtils.isNotBlank(classify) && classify.equals(value)
                || USE_ANIMATION_NAMES[item.getUseAnimation().ordinal()].equals(value) ? Boolean.TRUE : Boolean.FALSE;
        }
        return Boolean.FALSE;
    }

    private enum ItemCheck {
        ARMOR, HOLD, SWING, USE
    }
}
