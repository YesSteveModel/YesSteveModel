package com.elfmcys.ysm.expression.host.builtin;

import com.elfmcys.ysm.api.molang.MolangEffect;
import com.elfmcys.ysm.api.molang.MolangContextView;
import com.elfmcys.ysm.client.entity.AnimatableEntity;
import com.elfmcys.ysm.expression.annotation.BuiltinComponent;
import com.elfmcys.ysm.expression.annotation.BuiltinFunction;
import com.elfmcys.ysm.expression.host.EntityComponent;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;

@BuiltinComponent("math")
public final class RandomBuiltins implements EntityComponent<Entity> {
    // Match the Molang loop ceiling even when a large F32 count saturates to Integer.MAX_VALUE.
    private static final int MAX_ROLLS = 1024;
    private final AnimatableEntity<?> owner;

    public RandomBuiltins(AnimatableEntity<Entity> owner) {
        this.owner = owner;
    }

    @BuiltinFunction(value = "random_integer", alwaysOrigin = true, effect = MolangEffect.CONTEXT)
    public float randomInteger(MolangContextView<Entity> context, float minimum, float maximum) {
        return rollIntegers(1, (int)minimum, (int)maximum);
    }

    private float rollIntegers(int rolls, int minimum, int maximum) {
        if (rolls <= 0)
            return 0;
        int lower = Math.min(minimum, maximum);
        int upper = Math.max(minimum, maximum);
        long width = (long)upper - lower;
        if (width == 0)
            return (long)lower * rolls;
        var random = owner.animation.processor().randomSource();
        long total = 0;
        for (int i = 0; i < rolls; i++)
            total += lower + drawOffset(random, width);
        return total;
    }

    private static long drawOffset(RandomSource random, long width) {
        if (width <= Integer.MAX_VALUE)
            return random.nextInt((int)width);
        // Rejection keeps the full signed-int interval uniform without overflowing its width.
        long bits, offset;
        do {
            bits = random.nextLong() >>> 1;
            offset = bits % width;
        } while (bits - offset + width - 1 < 0);
        return offset;
    }

    @BuiltinFunction(value = "randomi", alwaysOrigin = true, effect = MolangEffect.CONTEXT)
    public float randomi(MolangContextView<Entity> context, float minimum, float maximum) {
        return randomInteger(context, minimum, maximum);
    }

    @BuiltinFunction(value = "random", alwaysOrigin = true, effect = MolangEffect.CONTEXT)
    public float random(MolangContextView<Entity> context, int argc, float minimum, float maximum,
        @com.elfmcys.ysm.api.annotation.DefaultValue("0") float unused) {

        if (minimum > maximum) {
            var swap = minimum;
            minimum = maximum;
            maximum = swap;
        }
        if (minimum == maximum)
            return minimum;
        return sample(owner.animation.processor().randomSource().nextFloat(), minimum, maximum);
    }

    private static float sample(float draw, float minimum, float maximum) {
        float width = maximum - minimum;
        return Float.isFinite(width) ? minimum + draw * width
            : (float)(minimum + (double)draw * ((double)maximum - minimum));
    }

    @BuiltinFunction(value = "die_roll", alwaysOrigin = true, effect = MolangEffect.CONTEXT)
    public float dieRoll(MolangContextView<Entity> context, float count, float minimum, float maximum) {
        int rolls = Math.min((int)count, MAX_ROLLS);
        if (rolls <= 0)
            return 0;
        if (minimum > maximum) {
            float swap = minimum;
            minimum = maximum;
            maximum = swap;
        }
        var random = owner.animation.processor().randomSource();
        // Keep ordinary F32 rounding. Very large opposite-signed draws can cancel after an overflowing prefix.
        if (minimum < 0 && maximum > 0 && Math.max(-minimum, maximum) > Float.MAX_VALUE / rolls) {
            double wide = 0;
            for (int i = 0; i < rolls; i++)
                wide += sample(random.nextFloat(), minimum, maximum);
            return Float.isFinite((float)wide) ? (float)wide : 0;
        }
        float total = 0;
        for (int i = 0; i < rolls; i++)
            total += sample(random.nextFloat(), minimum, maximum);
        return Float.isFinite(total) ? total : 0;
    }

    @BuiltinFunction(value = "roll", alwaysOrigin = true, effect = MolangEffect.CONTEXT)
    public float roll(MolangContextView<Entity> context, float count, float minimum, float maximum) {
        return dieRoll(context, count, minimum, maximum);
    }

    @BuiltinFunction(value = "die_roll_integer", alwaysOrigin = true, effect = MolangEffect.CONTEXT)
    public float dieRollInteger(MolangContextView<Entity> context, float count, float minimum, float maximum) {
        return rollIntegers(Math.min(Math.round(count), MAX_ROLLS), (int)minimum, (int)maximum);
    }

    @BuiltinFunction(value = "rolli", alwaysOrigin = true, effect = MolangEffect.CONTEXT)
    public float rolli(MolangContextView<Entity> context, float count, float minimum, float maximum) {
        return dieRollInteger(context, count, minimum, maximum);
    }
}
