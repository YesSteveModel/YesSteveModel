vec4 ysm_temp_pass(vec2 uv) {
    vec4 sum = vec4(0.0);
    for (int i = -6; i <= 6; ++i) {
        vec2 p = uv + vec2(float(i) * u_invViewportSize.x, 0.0);
        float weight = float(7 - abs(i));
        // Keep foreground color out of the background average.
        if (ysm_sample_player_mask(p) != 7u)
            sum += vec4(ysm_sample_scene(p).rgb, 1.0) * weight;
    }
    return sum / 49.0;
}
