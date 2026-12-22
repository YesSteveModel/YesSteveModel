vec3 lookupSlice(vec2 rg, float sliceIndex) {
    vec2 center = vec2(sliceIndex * 16.0 + rg.x, rg.y) + 0.5;
    return ysm_sample_tex0(center / vec2(256.0, 16.0)).rgb;
}

vec4 ysm_composite(vec2 uv) {
    const float strength = 1.0;
    vec4 scene = ysm_sample_scene(uv);
    if (strength == 0.0) return scene;
    vec3 p = clamp(scene.rgb, 0.0, 1.0) * 15.0;
    float lo = floor(p.b);
    vec3 lower = lookupSlice(p.rg, lo);
    vec3 upper = lookupSlice(p.rg, min(lo + 1.0, 15.0));
    return vec4(mix(scene.rgb, mix(lower, upper, fract(p.b)), strength), 1.0);
}
