package com.elfmcys.ysm.client.renderer.effects;

import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.joml.Vector4f;
import org.joml.Vector4fc;

/**
 * Ownership: one world call owns all values through both windows. Terrain fog becomes available after entities. Neither
 * the hand projection nor subsequent camera changes affect this view.
 */
public final class EffectView {
    private final Matrix4f view, invView, proj, invProj, viewProj, invViewProj;
    private final double cameraX, cameraY, cameraZ;
    private final Vector3f cameraForward;
    private final float near, far, partialTick;
    private final boolean shaderPack;
    private final long frameNumber;
    private final Vector4f fogColor = new Vector4f(0);
    private float fogStart, fogEnd;

    EffectView(Matrix4fc view, Matrix4fc projection, double cameraX, double cameraY, double cameraZ,
        Vector3fc cameraForward, float near, float far, float partialTick, boolean shaderPack, long frameNumber) {
        this.view = new Matrix4f(view);
        this.proj = new Matrix4f(projection);
        invView = this.view.invert(new Matrix4f());
        invProj = this.proj.invert(new Matrix4f());
        viewProj = this.proj.mul(this.view, new Matrix4f());
        invViewProj = invView.mul(invProj, new Matrix4f());
        this.cameraX = cameraX;
        this.cameraY = cameraY;
        this.cameraZ = cameraZ;
        this.cameraForward = new Vector3f(cameraForward).normalize();
        this.near = near;
        this.far = far;
        this.partialTick = partialTick;
        this.shaderPack = shaderPack;
        this.frameNumber = frameNumber;
    }

    void terrainFog(float[] color, float start, float end) {
        if (Float.isFinite(start) && start < Float.MAX_VALUE * 0.5f && Float.isFinite(end) && end > start
            && fogColor.set(color).isFinite()) {
            fogStart = start;
            fogEnd = end;
        } else {
            fogStart = fogEnd = 0;
            fogColor.zero();
        }
    }

    public Matrix4fc view() {
        return view;
    }

    public Matrix4fc invView() {
        return invView;
    }

    public Matrix4fc proj() {
        return proj;
    }

    public Matrix4fc invProj() {
        return invProj;
    }

    public Matrix4fc viewProj() {
        return viewProj;
    }

    public Matrix4fc invViewProj() {
        return invViewProj;
    }

    public double cameraX() {
        return cameraX;
    }

    public double cameraY() {
        return cameraY;
    }

    public double cameraZ() {
        return cameraZ;
    }

    public Vector3fc cameraForward() {
        return cameraForward;
    }

    public float near() {
        return near;
    }

    public float far() {
        return far;
    }

    public float partialTick() {
        return partialTick;
    }

    public boolean shaderPack() {
        return shaderPack;
    }

    public long frameNumber() {
        return frameNumber;
    }

    public Vector4fc fogColor() {
        return fogColor;
    }

    public float fogStart() {
        return fogStart;
    }

    public float fogEnd() {
        return fogEnd;
    }
}
