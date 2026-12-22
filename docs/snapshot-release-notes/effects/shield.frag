void ysm_fragment(out vec4 surface, out vec3 light) {
    const float opacity = 0.13;
    float visible = ysm_camera_fade(0.35, 1.65);
    float gap = ysm_depth_fade(0.32);
    float contact = 1.0 - smoothstep(0.0, 1.0, gap);
    vec3 ice = vec3(0.06, 0.68, 1.0);
    surface = vec4(ice, opacity * visible * gap);
    light = vec3(0.08, 0.8, 1.0) * (0.55 * contact * visible);
}
