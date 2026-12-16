package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.capability.PlayerAnimatableCapability;
import com.elfmcys.ysm.client.demand.ClientDemandCoordinator;
import com.elfmcys.ysm.client.demand.ModelResourceDemand;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.resource.client.ResourceLease;
import com.elfmcys.ysm.model.resource.client.ResourceRequest;
import com.elfmcys.ysm.model.resource.client.work.WorkPriority;
import com.elfmcys.ysm.model.selection.ClientSelectionOwner;
import com.elfmcys.ysm.model.selection.SelectionTarget;
import net.minecraft.client.player.AbstractClientPlayer;

/** Connects selection and demand to the production binding without a Minecraft entity. */
public final class FullSelectionEntity
    implements ClientSelectionOwner.Player, ClientDemandCoordinator.Installation, AutoCloseable {
    private final EntityModelBinding binding;
    private final EntityModelDemand demand;

    public FullSelectionEntity(ClientDemandCoordinator.Resources resources) {
        binding = new EntityModelBinding(new EntityModelBinding.ModelAccess() {
            public ModelContent content(ModelId modelId) {
                return resources.content(modelId);
            }

            public ModelContent content(PublishedModelId modelId) {
                return resources.content(modelId);
            }

            public ResourceRequest resourceRequest(ModelId modelId, String targetId, String textureName) {
                return resources.resourceRequest(modelId, targetId, textureName, ModelResourcePurpose.FULL,
                    AbstractClientPlayer.class);
            }

            public ResourceRequest defaultResourceRequest(String targetId) {
                return resources.defaultResourceRequest(targetId, ModelResourcePurpose.FULL,
                    AbstractClientPlayer.class);
            }

            public void reportActiveModelFailure(ModelContent content, boolean fallbackAvailable) {
                resources.reportActiveModelFailure(content, fallbackAvailable);
            }
        });
        demand = new EntityModelDemand(this, WorkPriority.LOCAL_PLAYER, resources, () -> 0, ended -> {
        });
    }

    public void tick() {
        demand.advance(700);
    }

    public ModelId selectedModel() {
        return binding.modelHash();
    }

    public ModelRenderTarget installedTarget() {
        var holder = binding.resourceHolder();
        return holder == null ? null : holder.model;
    }

    public AnimatableEntity.InstallationRelation installationRelation() {
        return binding.relation("player", binding.selectedTexture());
    }

    @Override
    public ClientDemandCoordinator.Assignment assignment() {
        return binding.assignment("player", binding.selectedTexture(), "player", ModelResourceDemand.Mode.ONLINE,
            ModelResourcePurpose.FULL, AbstractClientPlayer.class);
    }

    @Override
    public boolean hasInstallation() {
        return binding.resourceHolder() != null;
    }

    @Override
    public boolean matches(ResourceRequest request, boolean full) {
        return binding.matches(request, full);
    }

    @Override
    public Throwable failure(ResourceRequest request) {
        return binding.failure(request);
    }

    @Override
    public ClientDemandCoordinator.InstallationResult install(ResourceRequest request, ResourceLease lease,
        boolean fallback, boolean full) {
        return DemandFixtures.accept(binding, request, lease, fallback, full, DemandFixtures::candidate);
    }

    @Override
    public void waitForAsyncUpdate() {}

    @Override
    public void selectModel(ModelId model, String texture, Object operation) {
        binding.select(model, "player", texture, operation);
    }

    @Override
    public boolean installedForSelection(Object operation) {
        return binding.installedForSelection(operation);
    }

    @Override
    public boolean matchesSelection(SelectionTarget target) {
        return binding.matchesSelection(target);
    }

    @Override
    public boolean resetRequested(long generation) {
        return false;
    }

    @Override
    public Throwable modelLoadFailure() {
        var installationFailure = binding.failure();
        return installationFailure == null ? demand.failure() : installationFailure;
    }

    @Override
    public void revokeAssignment() {
        binding.revokeAssignment();
        DemandFixtures.release(binding);
    }

    @Override
    public void forceWorldIntrinsic() {
        DemandFixtures.release(binding);
    }

    @Override
    public int entityId() {
        return 42;
    }

    @Override
    public PlayerAnimatableCapability.RoamingSnapshot roamingSnapshot(PublishedModelId model) {
        return PlayerAnimatableCapability.RoamingSnapshot.unavailable(model);
    }

    @Override
    public void close() {
        try (var owner = new DemandFixtures.Owner(binding); demand) {
        }
    }
}
