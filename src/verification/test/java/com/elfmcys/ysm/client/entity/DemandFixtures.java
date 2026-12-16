package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.model.selection.SelectionTarget;
import com.elfmcys.ysm.client.entity.EntityModelDemand;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.client.demand.ClientDemandCoordinator;
import com.elfmcys.ysm.client.demand.ModelResourceDemand;
import com.elfmcys.ysm.model.resource.client.*;
import java.util.IdentityHashMap;
import java.util.Map;

/** Drives the production tick owner while keeping pure binding installation factories injectable. */
final class DemandFixtures {
    static ClientDemandCoordinator.InstallationResult accept(EntityModelBinding binding, ResourceRequest request,
        ResourceLease lease, boolean fallback, boolean full, EntityModelBinding.ResourceFactory factory) {
        return binding.accept(request, lease, fallback, full, factory,
            com.elfmcys.ysm.diagnostics.RuntimeTrace.client().context(), 0, false);
    }

    interface ModelAccess extends EntityModelBinding.ModelAccess, ClientDemandCoordinator.Resources {
        @Override
        default com.elfmcys.ysm.model.catalog.content.ModelContent content(PublishedModelId modelId) {
            return EntityModelBinding.ModelAccess.super.content(modelId);
        }

        @Override
        default ResourceRequest resourceRequest(ModelId modelId, String target, String texture,
            ModelResourcePurpose purpose, Class<?> subject) {
            return EntityModelBinding.ModelAccess.super.resourceRequest(modelId, target, texture, purpose, subject);
        }

        @Override
        default ResourceRequest defaultResourceRequest(String target, ModelResourcePurpose purpose, Class<?> subject) {
            return EntityModelBinding.ModelAccess.super.defaultResourceRequest(target, purpose, subject);
        }

    }

    private static final Map<EntityModelBinding, Receiver> RECEIVERS = new IdentityHashMap<>();

    record Owner(EntityModelBinding binding) implements AutoCloseable {
        Owner(EntityModelBinding.ModelAccess models) {
            this(new EntityModelBinding(models));
        }

        @Override
        public void close() {
            DemandFixtures.close(binding);
        }
    }

    static EntityModelBinding.Candidate candidate(ModelRenderTarget target, boolean fallback) {
        return new EntityModelBinding.Candidate(new AnimationSession(new AnimationStore()),
            EntityModelBinding.Publication::publish);
    }

    static void advance(AnimatableEntity<?> owner) {
        owner.checkModelUpdate();
        var coordinator = owner.modelBinding.coordinator();
        if (coordinator != null)
            coordinator.tick();
    }

    static com.elfmcys.ysm.geckolib3.geo.GeoRenderData produce(AnimatableEntity<?> owner, float partial,
        com.elfmcys.ysm.geckolib3.geo.RenderContext context) {
        advance(owner);
        return owner.update(partial, context);
    }

    static void drive(EntityModelBinding binding, String target, String texture, String fallback,
        EntityModelBinding.ResourceFactory factory) {
        var receiver = RECEIVERS.computeIfAbsent(binding, Receiver::new);
        receiver.target = target;
        receiver.texture = texture;
        receiver.fallback = fallback;
        receiver.factory = factory;
        binding.coordinator().tick();
    }

    static void close(EntityModelBinding binding) {
        var receiver = RECEIVERS.remove(binding);
        if (receiver != null)
            receiver.scope.close();
        binding.revokeAssignment();
        binding.syncWorldUse(false);
        release(binding);
    }

    static void release(EntityModelBinding binding) {
        var retired = binding.detachInstallation();
        if (retired != null) {
            try (var resources = retired.resourceHolder(); var session = retired.session()) {
            }
        }
    }

    static void clear() {
        for (var binding : java.util.List.copyOf(RECEIVERS.keySet()))
            close(binding);
    }

    private static final class Receiver implements ClientDemandCoordinator.Installation {
        private final EntityModelBinding binding;
        private final EntityModelDemand scope;
        private String target;
        private String texture;
        private String fallback;
        private EntityModelBinding.ResourceFactory factory;

        private Receiver(EntityModelBinding binding) {
            this.binding = binding;
            scope = binding.coordinator().register(this);
        }

        public ClientDemandCoordinator.Assignment assignment() {
            return binding.assignment(target, texture, fallback, ModelResourceDemand.Mode.ONLINE,
                ModelResourcePurpose.FULL, null);
        }

        public boolean hasInstallation() {
            return binding.resourceHolder() != null;
        }

        public boolean matches(ResourceRequest request, boolean full) {
            return binding.matches(request, full);
        }

        public Throwable failure(ResourceRequest request) {
            return binding.failure(request);
        }

        public ClientDemandCoordinator.InstallationResult install(ResourceRequest request, ResourceLease lease,
            boolean intrinsic, boolean full) {
            return DemandFixtures.accept(binding, request, lease, intrinsic, full, factory);
        }
    }
}
