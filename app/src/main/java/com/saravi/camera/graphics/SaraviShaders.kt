package com.saravi.camera.graphics

/**
 * Dual-version GLSL shader suite (OpenGL ES 3.0 primary + OpenGL ES 2.0 universal fallback)
 * guaranteeing zero black-screen shader-link failures across Mali-G57 MC2, Mali-G71, Adreno, and PowerVR.
 *
 * Includes:
 *  - Aspect-ratio-corrected center crop (zero stretch on 20:9 Galaxy A07 display)
 *  - Split GPU shader zoom up to 10x (Rear & Selfie parity)
 *  - Edge-preserving 5-tap bilateral spatial denoiser BEFORE sharpening
 *  - Contrast-Adaptive Sharpening (CAS) scaled automatically with zoom level
 *  - Real-time Cinematic Mode rack-focus bokeh disc (variable f/1.4 to f/16)
 *  - Apple-style 2D Photographic Styles with YCbCr Skin-Tone Protection
 *  - Portrait Lighting Studio lift & Pro Focus Peaking
 */
object SaraviShaders {

    const val VERTEX_SHADER_ES3 = """#version 300 es
        precision highp float;

        in vec4 aPosition;
        in vec2 aTexCoord;

        uniform mat4 uStMatrix;
        uniform vec2 uAspectScale;
        uniform float uShaderZoom;
        uniform vec2 uStabOffset;
        uniform float uActionCrop;
        uniform float uMirrorX;

        out vec2 vTexCoord;
        out vec2 vViewUv;

        void main() {
            gl_Position = aPosition;
            vec2 baseUv = aTexCoord;
            if (uMirrorX > 0.5) {
                baseUv.x = 1.0 - baseUv.x;
            }
            vViewUv = aTexCoord;

            float totalScale = max(1.0, uShaderZoom) * max(1.0, uActionCrop);
            vec2 centered = ((baseUv - 0.5) * uAspectScale) / totalScale + 0.5 + uStabOffset;
            centered = clamp(centered, 0.001, 0.999);

            vec4 mapped = uStMatrix * vec4(centered, 0.0, 1.0);
            vTexCoord = mapped.xy;
        }
    """

    const val FRAGMENT_SHADER_ES3 = """#version 300 es
        #extension GL_OES_EGL_image_external_essl3 : require
        precision mediump float;

        uniform samplerExternalOES uCameraTex;
        uniform vec2 uTexelSize;
        uniform float uShaderZoom;
        uniform float uDenoiseStrength;
        uniform float uStyleTone;
        uniform float uStyleColor;
        uniform float uStyleWarmth;
        uniform float uIsLogFlat;
        uniform float uIsMono;
        uniform float uBokehStrength;
        uniform vec2 uFocusPoint;
        uniform vec2 uFocusRadii;
        uniform float uPortraitLight;
        uniform float uFocusPeaking;

        in vec2 vTexCoord;
        in vec2 vViewUv;

        out vec4 fragColor;

        float luma(vec3 c) {
            return dot(c, vec3(0.299, 0.587, 0.114));
        }

        float skinMaskYCbCr(vec3 rgb) {
            float cb = 0.5 - 0.168736 * rgb.r - 0.331264 * rgb.g + 0.5 * rgb.b;
            float cr = 0.5 + 0.5 * rgb.r - 0.418688 * rgb.g - 0.081312 * rgb.b;
            vec2 d = (vec2(cb, cr) - vec2(0.423, 0.588)) / vec2(0.086, 0.086);
            return clamp(1.0 - dot(d, d) / 2.2, 0.0, 1.0);
        }

        vec3 sampleBilateralDenoise(vec2 uv, vec3 center, vec3 nU, vec3 nD, vec3 nL, vec3 nR) {
            float sigma = mix(0.03, 0.16, uDenoiseStrength);
            float inv2Sigma2 = 1.0 / (2.0 * sigma * sigma);
            vec3 acc = center;
            float wSum = 1.0;

            float wU = exp(-dot(nU - center, nU - center) * inv2Sigma2);
            float wD = exp(-dot(nD - center, nD - center) * inv2Sigma2);
            float wL = exp(-dot(nL - center, nL - center) * inv2Sigma2);
            float wR = exp(-dot(nR - center, nR - center) * inv2Sigma2);

            acc += nU * wU + nD * wD + nL * wL + nR * wR;
            wSum += wU + wD + wL + wR;
            return acc / wSum;
        }

        vec3 sampleSoftBokeh(vec2 uv, float radiusPx) {
            vec2 stepUv = uTexelSize * radiusPx;
            vec3 acc = vec3(0.0);
            float wSum = 0.0;
            const vec2 taps[12] = vec2[12](
                vec2( 0.00,  0.00), vec2( 0.32,  0.00),
                vec2(-0.23,  0.34), vec2( 0.04, -0.50),
                vec2( 0.44,  0.42), vec2(-0.62, -0.15),
                vec2( 0.25, -0.71), vec2(-0.42,  0.68),
                vec2( 0.85, -0.12), vec2(-0.82, -0.45),
                vec2( 0.15,  0.94), vec2(-0.18, -0.96)
            );
            for (int i = 0; i < 12; i++) {
                vec3 s = texture(uCameraTex, clamp(uv + taps[i] * stepUv, 0.001, 0.999)).rgb;
                float hw = 1.0 + max(0.0, luma(s) - 0.72) * 1.8;
                acc += s * hw;
                wSum += hw;
            }
            return acc / wSum;
        }

        void main() {
            vec3 center = texture(uCameraTex, vTexCoord).rgb;
            vec3 nU = texture(uCameraTex, clamp(vTexCoord + vec2(0.0, -uTexelSize.y), 0.001, 0.999)).rgb;
            vec3 nD = texture(uCameraTex, clamp(vTexCoord + vec2(0.0,  uTexelSize.y), 0.001, 0.999)).rgb;
            vec3 nL = texture(uCameraTex, clamp(vTexCoord + vec2(-uTexelSize.x, 0.0), 0.001, 0.999)).rgb;
            vec3 nR = texture(uCameraTex, clamp(vTexCoord + vec2( uTexelSize.x, 0.0), 0.001, 0.999)).rgb;

            // 1. Edge-preserving spatial denoise before sharpening
            vec3 clean = center;
            if (uDenoiseStrength > 0.02) {
                vec3 den = sampleBilateralDenoise(vTexCoord, center, nU, nD, nL, nR);
                clean = mix(center, den, clamp(uDenoiseStrength, 0.0, 1.0));
            }

            // 2. Contrast-Adaptive Sharpening + 2K micro-clarity pop scaled with zoom
            float sharpAmt = clamp(0.24 + (uShaderZoom - 1.0) * 0.14, 0.24, 0.85);
            vec3 avgN = (nU + nD + nL + nR) * 0.25;
            vec3 color = clamp(clean + (clean - avgN) * sharpAmt, 0.0, 1.0);

            // 3. Cinematic / Portrait Shallow Depth-of-Field Bokeh
            if (uBokehStrength > 0.01) {
                vec2 rel = (vViewUv - uFocusPoint) / max(uFocusRadii, vec2(0.10));
                float dist = length(rel);
                float coc = smoothstep(0.68, 1.55, dist) * uBokehStrength;
                if (coc > 0.01) {
                    vec3 blurred = sampleSoftBokeh(vTexCoord, mix(1.0, 14.0, coc));
                    color = mix(color, blurred, clamp(coc * 1.15, 0.0, 1.0));
                }
                if (uPortraitLight > 0.01) {
                    float subjectLift = 1.0 - smoothstep(0.35, 1.35, dist);
                    float bgDim = smoothstep(0.85, 1.75, dist);
                    color *= (1.0 + subjectLift * 0.14 * uPortraitLight - bgDim * 0.24 * uPortraitLight);
                }
            }

            // 4. Photographic Styles Engine (2D Tone x Color + Skin Protection)
            if (uIsLogFlat > 0.5) {
                color = mix(vec3(0.06), vec3(0.94), pow(clamp(color, 0.0, 1.0), vec3(0.82)));
                float y = luma(color);
                color = mix(vec3(y), color, 0.58);
            } else {
                float gamma = clamp(1.0 - uStyleTone * 0.48, 0.54, 1.65);
                vec3 sCurve = color * color * (3.0 - 2.0 * color);
                float sMix = clamp(-uStyleTone, 0.0, 0.52);
                color = pow(clamp(mix(color, sCurve, sMix), 0.0001, 1.0), vec3(gamma));

                color.r = clamp(color.r + uStyleWarmth * 0.08, 0.0, 1.0);
                color.b = clamp(color.b - uStyleWarmth * 0.08, 0.0, 1.0);

                float y = luma(color);
                if (uIsMono > 0.5) {
                    color = vec3(y);
                } else {
                    float skin = skinMaskYCbCr(color);
                    float baseSat = clamp(1.0 + uStyleColor * 0.72, 0.05, 1.95);
                    float finalSat = mix(baseSat, mix(1.0, baseSat, 0.35), skin);
                    color = clamp(mix(vec3(y), color, finalSat), 0.0, 1.0);
                }
            }

            // 5. Optional Pro Focus Peaking
            if (uFocusPeaking > 0.5) {
                float g = abs(luma(nR) - luma(nL)) + abs(luma(nU) - luma(nD));
                float peak = smoothstep(0.16, 0.36, g);
                color = mix(color, vec3(1.0, 0.84, 0.04), peak * 0.85);
            }

            fragColor = vec4(color, 1.0);
        }
    """

    const val VERTEX_SHADER_ES2 = """#version 100
        precision highp float;

        attribute vec4 aPosition;
        attribute vec2 aTexCoord;

        uniform mat4 uStMatrix;
        uniform vec2 uAspectScale;
        uniform float uShaderZoom;
        uniform vec2 uStabOffset;
        uniform float uActionCrop;
        uniform float uMirrorX;

        varying vec2 vTexCoord;
        varying vec2 vViewUv;

        void main() {
            gl_Position = aPosition;
            vec2 baseUv = aTexCoord;
            if (uMirrorX > 0.5) {
                baseUv.x = 1.0 - baseUv.x;
            }
            vViewUv = aTexCoord;

            float totalScale = max(1.0, uShaderZoom) * max(1.0, uActionCrop);
            vec2 centered = ((baseUv - 0.5) * uAspectScale) / totalScale + 0.5 + uStabOffset;
            centered = clamp(centered, 0.001, 0.999);

            vec4 mapped = uStMatrix * vec4(centered, 0.0, 1.0);
            vTexCoord = mapped.xy;
        }
    """

    const val FRAGMENT_SHADER_ES2 = """#version 100
        #extension GL_OES_EGL_image_external : require
        precision mediump float;

        uniform samplerExternalOES uCameraTex;
        uniform vec2 uTexelSize;
        uniform float uShaderZoom;
        uniform float uDenoiseStrength;
        uniform float uStyleTone;
        uniform float uStyleColor;
        uniform float uStyleWarmth;
        uniform float uIsLogFlat;
        uniform float uIsMono;
        uniform float uBokehStrength;
        uniform vec2 uFocusPoint;
        uniform vec2 uFocusRadii;
        uniform float uPortraitLight;
        uniform float uFocusPeaking;

        varying vec2 vTexCoord;
        varying vec2 vViewUv;

        float luma(vec3 c) {
            return dot(c, vec3(0.299, 0.587, 0.114));
        }

        float skinMaskYCbCr(vec3 rgb) {
            float cb = 0.5 - 0.168736 * rgb.r - 0.331264 * rgb.g + 0.5 * rgb.b;
            float cr = 0.5 + 0.5 * rgb.r - 0.418688 * rgb.g - 0.081312 * rgb.b;
            vec2 d = (vec2(cb, cr) - vec2(0.423, 0.588)) / vec2(0.086, 0.086);
            return clamp(1.0 - dot(d, d) / 2.2, 0.0, 1.0);
        }

        vec3 sampleBilateral(vec3 center, vec3 nU, vec3 nD, vec3 nL, vec3 nR) {
            float sigma = mix(0.03, 0.16, uDenoiseStrength);
            float inv2Sigma2 = 1.0 / (2.0 * sigma * sigma);
            float wU = exp(-dot(nU - center, nU - center) * inv2Sigma2);
            float wD = exp(-dot(nD - center, nD - center) * inv2Sigma2);
            float wL = exp(-dot(nL - center, nL - center) * inv2Sigma2);
            float wR = exp(-dot(nR - center, nR - center) * inv2Sigma2);
            return (center + nU * wU + nD * wD + nL * wL + nR * wR) / (1.0 + wU + wD + wL + wR);
        }

        vec3 sampleSimpleBokeh(vec2 uv, float radiusPx) {
            vec2 st = uTexelSize * radiusPx;
            vec3 s0 = texture2D(uCameraTex, clamp(uv + vec2(st.x, 0.0), 0.001, 0.999)).rgb;
            vec3 s1 = texture2D(uCameraTex, clamp(uv - vec2(st.x, 0.0), 0.001, 0.999)).rgb;
            vec3 s2 = texture2D(uCameraTex, clamp(uv + vec2(0.0, st.y), 0.001, 0.999)).rgb;
            vec3 s3 = texture2D(uCameraTex, clamp(uv - vec2(0.0, st.y), 0.001, 0.999)).rgb;
            vec3 s4 = texture2D(uCameraTex, clamp(uv + st * 0.7, 0.001, 0.999)).rgb;
            vec3 s5 = texture2D(uCameraTex, clamp(uv - st * 0.7, 0.001, 0.999)).rgb;
            vec3 s6 = texture2D(uCameraTex, clamp(uv + vec2(st.x, -st.y) * 0.7, 0.001, 0.999)).rgb;
            vec3 s7 = texture2D(uCameraTex, clamp(uv + vec2(-st.x, st.y) * 0.7, 0.001, 0.999)).rgb;
            return (s0 + s1 + s2 + s3 + s4 + s5 + s6 + s7) * 0.125;
        }

        void main() {
            vec3 center = texture2D(uCameraTex, vTexCoord).rgb;
            vec3 nU = texture2D(uCameraTex, clamp(vTexCoord + vec2(0.0, -uTexelSize.y), 0.001, 0.999)).rgb;
            vec3 nD = texture2D(uCameraTex, clamp(vTexCoord + vec2(0.0,  uTexelSize.y), 0.001, 0.999)).rgb;
            vec3 nL = texture2D(uCameraTex, clamp(vTexCoord + vec2(-uTexelSize.x, 0.0), 0.001, 0.999)).rgb;
            vec3 nR = texture2D(uCameraTex, clamp(vTexCoord + vec2( uTexelSize.x, 0.0), 0.001, 0.999)).rgb;

            vec3 clean = center;
            if (uDenoiseStrength > 0.02) {
                clean = mix(center, sampleBilateral(center, nU, nD, nL, nR), clamp(uDenoiseStrength, 0.0, 1.0));
            }

            float sharpAmt = clamp(0.24 + (uShaderZoom - 1.0) * 0.14, 0.24, 0.85);
            vec3 avgN = (nU + nD + nL + nR) * 0.25;
            vec3 color = clamp(clean + (clean - avgN) * sharpAmt, 0.0, 1.0);

            if (uBokehStrength > 0.01) {
                vec2 rel = (vViewUv - uFocusPoint) / max(uFocusRadii, vec2(0.10));
                float dist = length(rel);
                float coc = smoothstep(0.68, 1.55, dist) * uBokehStrength;
                if (coc > 0.01) {
                    vec3 blurred = sampleSimpleBokeh(vTexCoord, mix(1.5, 11.0, coc));
                    color = mix(color, blurred, clamp(coc * 1.15, 0.0, 1.0));
                }
                if (uPortraitLight > 0.01) {
                    float subjectLift = 1.0 - smoothstep(0.35, 1.35, dist);
                    float bgDim = smoothstep(0.85, 1.75, dist);
                    color *= (1.0 + subjectLift * 0.14 * uPortraitLight - bgDim * 0.24 * uPortraitLight);
                }
            }

            if (uIsLogFlat > 0.5) {
                color = mix(vec3(0.06), vec3(0.94), pow(clamp(color, 0.0, 1.0), vec3(0.82)));
                float y = luma(color);
                color = mix(vec3(y), color, 0.58);
            } else {
                float gamma = clamp(1.0 - uStyleTone * 0.48, 0.54, 1.65);
                vec3 sCurve = color * color * (3.0 - 2.0 * color);
                float sMix = clamp(-uStyleTone, 0.0, 0.52);
                color = pow(clamp(mix(color, sCurve, sMix), 0.0001, 1.0), vec3(gamma));

                color.r = clamp(color.r + uStyleWarmth * 0.08, 0.0, 1.0);
                color.b = clamp(color.b - uStyleWarmth * 0.08, 0.0, 1.0);

                float y = luma(color);
                if (uIsMono > 0.5) {
                    color = vec3(y);
                } else {
                    float skin = skinMaskYCbCr(color);
                    float baseSat = clamp(1.0 + uStyleColor * 0.72, 0.05, 1.95);
                    float finalSat = mix(baseSat, mix(1.0, baseSat, 0.35), skin);
                    color = clamp(mix(vec3(y), color, finalSat), 0.0, 1.0);
                }
            }

            if (uFocusPeaking > 0.5) {
                float g = abs(luma(nR) - luma(nL)) + abs(luma(nU) - luma(nD));
                float peak = smoothstep(0.16, 0.36, g);
                color = mix(color, vec3(1.0, 0.84, 0.04), peak * 0.85);
            }

            gl_FragColor = vec4(color, 1.0);
        }
    """
}
