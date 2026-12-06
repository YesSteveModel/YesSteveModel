package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.expression.host.ExecutionFailure;
import com.elfmcys.ysm.format.schema.model.views.ModelInfoView;
import com.elfmcys.ysm.geckolib3.core.manager.AnimationData;
import com.elfmcys.ysm.geckolib3.geo.render.built.GeoBone;
import com.elfmcys.ysm.geckolib3.geo.render.built.GeoModel;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.resource.client.AcquireResult;
import com.elfmcys.ysm.model.resource.client.AnimationStore;
import com.elfmcys.ysm.model.resource.client.BakeProfile;
import com.elfmcys.ysm.model.resource.client.CommonAsset;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.resource.client.RenderTargetResources;
import com.elfmcys.ysm.model.resource.client.ResourceLease;
import com.elfmcys.ysm.model.resource.client.ResourceRequest;
import com.elfmcys.ysm.model.resource.client.TargetSoundResources;
import com.elfmcys.ysm.util.UnsafeUtil;
import it.unimi.dsi.fastutil.objects.ReferenceArrayList;
import it.unimi.dsi.fastutil.objects.ReferenceList;
import it.unimi.dsi.fastutil.objects.ReferenceLists;
import java.util.Map;
import net.minecraft.world.entity.Entity;

/** Installs a GUI store without geometry baking or a running Minecraft client. */
public abstract class GuiExpressionTestEntity extends AnimatableEntity<Entity> implements AutoCloseable {
    private final Models models;

    protected GuiExpressionTestEntity(Entity entity) {
        this(entity, new Models());
    }

    private GuiExpressionTestEntity(Entity entity, Models models) {
        super(entity, false, new EntityModelBinding(models));
        this.models = models;
    }

    public static ModelRenderTarget expressionTarget(AnimationStore store) throws InstantiationException {
        var metadata = store.metadata();
        var model = ModelId.fromHash(metadata.containerId());
        var identity = new ModelFileIdentity(model, metadata.containerId());
        var assets = new CommonAsset(Map.of(), TargetSoundResources.empty(identity));
        var info = (ModelInfoView)UnsafeUtil.getUnsafe().allocateInstance(ModelInfoView.class);
        return new ModelRenderTarget(model, metadata.targetId(), new RenderTargetResources() {}, assets, store, info);
    }

    public final ResourceLease installExpressionTarget(ModelRenderTarget target) {
        var request = new ResourceRequest(target.modelHash(), target.renderTargetId(), "",
            new BakeProfile("gui-expression-test"), target.animationStore().expressionBinding(), resourcePurpose());
        models.request = request;
        var lease = new ResourceLease() {
            private boolean closed;

            @Override
            public ModelResourcePurpose purpose() {
                return request.purpose();
            }

            @Override
            public AcquireResult poll() {
                return closed ? new AcquireResult.Ended() : new AcquireResult.Ready(target);
            }

            @Override
            public boolean isCurrent(ResourceRequest candidate) {
                return !closed && request.equals(candidate);
            }

            @Override
            public void cancelPending() {
                close();
            }

            @Override
            public void close() {
                closed = true;
            }
        };
        installReadyForPreview(request, lease);
        return lease;
    }

    public final <T> T updateExpressions(EntityExpressionRuntime.InvocationInputs inputs,
        EntityExpressionRuntime.Body<T> body) {
        try {
            return getExpressionRuntime().update(inputs, body);
        } catch (ExecutionFailure failure) {
            handleExpressionFailure(failure);
            throw failure;
        }
    }

    @Override
    protected final ModelResourcePurpose resourcePurpose() {
        return ModelResourcePurpose.GUI;
    }

    @Override
    protected final void prepareAnimationControllers(ModelRenderTarget target, AnimationData animations) {}

    @Override
    protected final GeoModel resolveGeoModel(ModelRenderTarget target, String texture) {
        try {
            return (EmptyGeometry)UnsafeUtil.getUnsafe().allocateInstance(EmptyGeometry.class);
        } catch (InstantiationException failure) {
            throw new AssertionError(failure);
        }
    }

    @Override
    public final void close() {
        retire();
    }

    private static final class Models implements EntityModelBinding.ModelAccess {
        private ResourceRequest request;

        @Override
        public ModelContent content(ModelId modelId) {
            return null;
        }

        @Override
        public ResourceRequest resourceRequest(ModelId modelId, String targetId, String textureName) {
            return request;
        }

        @Override
        public ResourceRequest defaultResourceRequest(String targetId) {
            return null;
        }

        @Override
        public void reportActiveModelFailure(ModelContent content, boolean fallbackAvailable) {}
    }

    private static final class EmptyGeometry extends GeoModel {
        private EmptyGeometry() {
            super(null, null, null, null);
        }

        @Override
        public ReferenceList<GeoBone> sortedBones() {
            return ReferenceLists.emptyList();
        }

        @Override
        public ReferenceList<ReferenceArrayList<GeoBone>> locatorMap() {
            return ReferenceLists.emptyList();
        }
    }
}
