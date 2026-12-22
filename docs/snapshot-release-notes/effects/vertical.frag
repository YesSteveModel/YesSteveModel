vec4 ysm_temp_pass(vec2 uv) {
    vec4 sum = vec4(0.0);
    for (int i = -6; i <= 6; ++i) {
        vec2 p = uv + vec2(0.0, float(i) / ysm_temp_size().y);
        sum += ysm_sample_temp(p) * float(7 - abs(i));
    }
    return sum / 49.0;
}
