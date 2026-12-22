vec4 ysm_composite(vec2 uv) {
    vec4 scene = ysm_sample_scene(uv);
    vec4 blur = ysm_sample_temp2(uv);
    if (ysm_sample_player_mask(uv) == 7u || blur.a < 0.001)
        return scene;
    return vec4(mix(scene.rgb, blur.rgb / blur.a, 0.85), 1.0);
}
