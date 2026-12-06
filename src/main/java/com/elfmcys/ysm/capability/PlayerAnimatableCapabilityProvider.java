package com.elfmcys.ysm.capability;

import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.player.Player;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;
import net.minecraftforge.common.capabilities.Capability;
import net.minecraftforge.common.capabilities.CapabilityManager;
import net.minecraftforge.common.capabilities.CapabilityToken;
import net.minecraftforge.common.capabilities.ICapabilityProvider;
import net.minecraftforge.common.util.LazyOptional;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

@OnlyIn(Dist.CLIENT)
public class PlayerAnimatableCapabilityProvider implements ICapabilityProvider {
    public static Capability<PlayerAnimatableCapability> CAP = CapabilityManager.get(new CapabilityToken<>() {});
    private static final Capability<PlayerAnimatableCapabilityProvider> PROVIDER =
        CapabilityManager.get(new CapabilityToken<>() {});
    private PlayerAnimatableCapability instance;
    private AbstractClientPlayer player;

    public PlayerAnimatableCapabilityProvider(AbstractClientPlayer player) {
        this.player = player;
    }

    @NotNull
    @Override
    public <T> LazyOptional<T> getCapability(@NotNull Capability<T> cap, @Nullable Direction side) {
        return getCapability(cap);
    }

    @NotNull
    @Override
    public <T> LazyOptional<T> getCapability(@NotNull Capability<T> cap) {
        if (cap == PROVIDER)
            return PROVIDER.orEmpty(cap, LazyOptional.of(() -> this));
        return CAP.orEmpty(cap, LazyOptional.of(this::createCapability));
    }

    public static void retireExisting(Player player) {
        player.getCapability(PROVIDER).ifPresent(provider -> {
            if (provider.instance != null)
                provider.instance.retire();
        });
    }

    @NotNull
    private PlayerAnimatableCapability createCapability() {
        if (instance == null) {
            this.instance = new PlayerAnimatableCapability(player);
            player = null;
        }
        return instance;
    }
}
