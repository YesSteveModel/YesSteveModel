package com.elfmcys.ysm.api.annotation;

import com.elfmcys.ysm.api.molang.MolangEffect;
import java.lang.annotation.*;

@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface MolangFunction {
    String value() default "";

    String namespace() default "";

    /** Uses the origin subject, context, and any component receiver. Arguments still use the current environment. */
    boolean alwaysOrigin() default false;

    MolangEffect effect() default MolangEffect.CONTEXT;

    int minArgs() default -1;

    int maxArgs() default -1;
}
