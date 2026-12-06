package com.elfmcys.ysm.expression.annotation;

import com.elfmcys.ysm.api.molang.MolangEffect;
import java.lang.annotation.*;

@Retention(RetentionPolicy.SOURCE)
@Target(ElementType.METHOD)
public @interface BuiltinFunction {
    String value();

    String namespace() default "";

    boolean alwaysOrigin() default false;

    MolangEffect effect() default MolangEffect.STABLE;

    int minArgs() default -1;

    int maxArgs() default -1;
}
