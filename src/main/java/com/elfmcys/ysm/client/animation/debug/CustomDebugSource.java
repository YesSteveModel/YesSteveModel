package com.elfmcys.ysm.client.animation.debug;

import com.elfmcys.ysm.diagnostics.TraceContext;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;

public final class CustomDebugSource implements DebugSource {
    private final TraceContext trace;

    public CustomDebugSource(TraceContext trace) {
        this.trace = trace;
    }

    @Override
    public void print(String message, Object... args) {
        print(Component.literal(String.format(message, args)));
    }

    @Override
    public void print(Component message) {
        trace.debug(ChatFormatting.stripFormatting(message.getString()));
    }
}
