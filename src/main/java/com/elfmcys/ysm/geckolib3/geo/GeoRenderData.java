package com.elfmcys.ysm.geckolib3.geo;

import com.elfmcys.ysm.geckolib3.geo.animated.GeoModelState;
import com.elfmcys.ysm.geckolib3.model.provider.data.EntityModelData;
import net.minecraft.resources.ResourceLocation;

public class GeoRenderData {
    public final GeoModelState modelState;

    public GeoRenderData() {
        modelState = new GeoModelState();
    }

    /** A pass borrows the completed pose without changing the contexts seen by other borrowers. */
    protected GeoRenderData(GeoRenderData pose, RenderContext pass) {
        modelState = pose.modelState;
        owner = pose.owner;
        installation = pose.installation;
        texture = pose.texture;
        widthScale = pose.widthScale;
        heightScale = pose.heightScale;
        renderLayersFirst = pose.renderLayersFirst;
        ctx = pass;
        physicsSample = pose.physicsSample;
        physicsRoot = pass.observesWorldPhysics() ? pose.physicsRoot : null;
        partialTicks = pose.partialTicks;
        animationData = pose.animationData;
    }

    public Object owner;
    public Object installation;
    public ResourceLocation texture;
    public float widthScale;
    public float heightScale;
    public boolean renderLayersFirst;
    public RenderContext ctx;
    public Object physicsSample;
    public PhysicsRenderRoot physicsRoot;

    public float partialTicks;
    public EntityModelData animationData;
}
