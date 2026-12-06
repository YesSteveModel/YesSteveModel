package com.elfmcys.ysm.capability;

import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot.SelectionResolution;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import it.unimi.dsi.fastutil.objects.Object2FloatMap;
import it.unimi.dsi.fastutil.objects.Object2FloatMaps;
import it.unimi.dsi.fastutil.objects.Object2FloatOpenHashMap;
import java.util.Objects;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.projectile.Projectile;
import org.jetbrains.annotations.Nullable;

/**
 * Owns the latest server-side assignment for a vehicle or projectile.
 *
 * <p>
 * Execution: assignment, recovery, and observation are confined to the server thread.
 *
 * <p>
 * Seam: [non-player model assignments](docs/architecture/network/player-state.md#载具与投射物指派).
 */
public abstract sealed class EntityModelInfoCapability permits ProjectileModelInfoCapability, VehicleModelInfoCapability {
    private @Nullable Assignment assignment;

    public static @Nullable EntityModelInfoCapability find(Entity entity) {
        return entity instanceof Projectile
            ? entity.getCapability(ProjectileModelInfoCapabilityProvider.CAP).orElse(null)
            : entity.getCapability(VehicleModelInfoCapabilityProvider.CAP).orElse(null);
    }

    /** Borrows the complete assignment, including the variable overrides of that model only. */
    public @Nullable Assignment assignment() {
        return assignment;
    }

    public @Nullable PublishedModelId getOwnerModelId() {
        return assignment == null ? null : assignment.model();
    }

    public boolean isInitialized() {
        return assignment != null;
    }

    public boolean assign(PublishedModelId model, @Nullable CatalogLocation location,
        Object2FloatMap<String> variables) {
        var next = new Assignment(model, location, variables);
        var previous = assignment;
        assignment = next;
        return previous == null || !next.model().equals(previous.model())
            || !next.variables().equals(previous.variables());
    }

    /** Returns true only when the assignment visible to observers changed. */
    public boolean recover(CatalogSnapshot catalog) {
        if (assignment == null || !(assignment.model() instanceof PublishedModelId.Model model))
            return false;
        var resolution = catalog.resolveSelection(model.hash(), assignment.location());
        if (resolution instanceof SelectionResolution.Replacement replacement) {
            assignment = new Assignment(PublishedModelId.model(replacement.record().entry().modelId()),
                assignment.location(), Object2FloatMaps.emptyMap());
            return true;
        }
        if (resolution == SelectionResolution.Missing.CONFIRMED) {
            assignment = null;
            return true;
        }
        return false;
    }

    public CompoundTag serializeNBT() {
        var tag = new CompoundTag();
        if (assignment == null)
            return tag;
        tag.putString("owner_model_id", assignment.model().toString());
        tag.putBoolean("initialized", true);
        SelectionLocationNbt.write(tag, assignment.location());
        var variables = new CompoundTag();
        assignment.variables().forEach((name, value) -> variables.putFloat(name, value));
        tag.put("molang_vars_server_bound", variables);
        return tag;
    }

    public void deserializeNBT(CompoundTag tag) {
        assignment = null;
        if (!tag.getBoolean("initialized"))
            return;
        final PublishedModelId model;
        try {
            model = PublishedModelId.parse(tag.getString("owner_model_id"));
        } catch (IllegalArgumentException invalid) {
            return;
        }
        var variables = tag.getCompound("molang_vars_server_bound");
        var overrides = new Object2FloatOpenHashMap<String>(variables.size());
        for (var name : variables.getAllKeys())
            overrides.put(name, variables.getFloat(name));
        assignment = new Assignment(model, SelectionLocationNbt.read(tag), overrides);
    }

    public record Assignment(PublishedModelId model, @Nullable CatalogLocation location,
        Object2FloatMap<String> variables) {
        public Assignment {
            Objects.requireNonNull(model);
            if (model.isIntrinsicDefault())
                location = null;
            variables = variables.isEmpty() ? Object2FloatMaps.emptyMap()
                : Object2FloatMaps.unmodifiable(new Object2FloatOpenHashMap<>(variables));
        }
    }
}
