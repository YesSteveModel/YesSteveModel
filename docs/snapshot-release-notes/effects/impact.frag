vec4 ysm_composite(vec2 uv) {
    vec2 delta = (uv - 0.5) * u_viewportSize;
    float t = u_fxProgress;
    float envelope = 4.0 * t * (1.0 - t) * clamp(u_fxArgs.x, 0.0, 1.0);
    float radius = length(delta) / u_viewportSize.y;
    float wave = 1.0 - smoothstep(0.0, 0.09, abs(radius - 0.58 * t));
    vec2 direction = delta / max(length(delta), 1.0);
    vec2 offset = direction * (wave * envelope * 14.0) * u_invViewportSize;
    return ysm_sample_scene(uv - offset);
}
