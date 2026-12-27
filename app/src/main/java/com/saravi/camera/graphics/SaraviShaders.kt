package com.saravi.camera.graphics

/**
 * GLSL ES 3.0 shader suite powering Saravi's real-time flagship camera pipeline on Mali-G57 MC2 / Mali-G71:
 *  - Split GPU shader zoom (extends zoom smoothly to 10x on BOTH Rear and Selfie)
 *  - Action Mode gyro-compensated crop transform
 *  - Contrast-Adaptive Sharpening (CAS) scaled automatically with zoom level
 *  - Real-time Cinematic Mode rack-focus bokeh disc (variable f/1.4 to f/16 around tracked subject/tap)
 *  - Apple-style Photographic Styles (2D Tone x Color + YCbCr Skin-Tone Protection)
 *  - Portrait Lighting Studio rim/vignette enhancement + Saravi Log Flat profile
 */
object SaraviShaders {

    const val VERTEX_SHADER = """#version 300 es
        precision highp float;

        in vec4 aPosition;
        in vec2 aTexCoord;

        uniform mat4 uStMatrix;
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

            // Combined smooth shader zoom + Action Mode stabilization crop margin
            float totalScale = max(1.0, uShaderZoom) * max(1.0, uActionCrop);
            vec2 centered = (baseUv - 0.5) / totalScale + 0.5 + uStabOffset;
            centered = clamp(centered, 0.001, 0.999);

            vec4 mapped = uStMatrix * vec4(centered, 0.0, 1.0);
            vTexCoord = mapped.xy;
        }
    """

    const val FRAGMENT_SHADER = """#version 300 es
        #extension GL_OES_EGL_image_external_essl3 : require
        precision mediump float;

        uniform samplerExternalOES uCameraTex;
        uniform vec2 uTexelSize;

        // Zoom & Sharpening
        uniform float uShaderZoom;

        // Photographic Styles (iPhone 16/17 Pro 2D pad)
        uniform float uStyleTone;     // [-1.0 .. +1.0]
        uniform float uStyleColor;    // [-1.0 .. +1.0]
        uniform float uStyleWarmth;   // [-1.0 .. +1.0]
        uniform float uIsLogFlat;     // 0.0 or 1.0
        uniform float uIsMono;        // 0.0 or 1.0

        // Cinematic Mode / Portrait Bokeh & Studio Light
        uniform float uBokehStrength; // 0.0 (off / f16) .. 1.0 (f1.4)
        uniform vec2 uFocusPoint;     // Normalized screen UV [0..1]
        uniform vec2 uFocusRadii;     // Subject oval radii in screen UV
        uniform float uPortraitLight; // 0.0 off .. 1.0 studio key lift

        // Optional Peaking overlay (Pro Mode)
        uniform float uFocusPeaking;  // 0.0 off, 1.0 amber edge highlight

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
            float dist2 = dot(d, d);
            return clamp(1.0 - dist2 / 2.2, 0.0, 1.0);
        }

        vec3 sampleSoftBokeh(vec2 uv, float radiusPx) {
            vec2 stepUv = uTexelSize * radiusPx;
            vec3 acc = vec3(0.0);
            float wSum = 0.0;
            // 12-tap golden-angle disc bokeh kernel (fast on Mali-G57)
            const vec2 taps[12] = vec2[12](
                vec2( 0.00,  0.00),
                vec2( 0.32,  0.00),
                vec2(-0.23,  0.34),
                vec2( 0.04, -0.50),
                vec2( 0.44,  0.42),
                vec2(-0.62, -0.15),
                vec2( 0.25, -0.71),
                vec2(-0.42,  0.68),
                vec2( 0.85, -0.12),
                vec2(-0.82, -0.45),
                vec2( 0.15,  0.94),
                vec2(-0.18, -0.96)
            );
            for (int i = 0; i < 12; i++) {
                vec3 s = texture(uCameraTex, clamp(uv + taps[i] * stepUv, 0.001, 0.999)).rgb;
                // Slight highlight boost for creamy cinema bokeh discs
                float hw = 1.0 + max(0.0, luma(s) - 0.72) * 1.8;
                acc += s * hw;
                wSum += hw;
            }
            return acc / wSum;
        }

        void main() {
            vec3 center = texture(uCameraTex, vTexCoord).rgb;

            // 1. Contrast-Adaptive Sharpening scaled with zoom level
            float sharpAmt = clamp(0.18 + (uShaderZoom - 1.0) * 0.14, 0.18, 0.78);
            vec3 nU = texture(uCameraTex, clamp(vTexCoord + vec2(0.0, -uTexelSize.y), 0.001, 0.999)).rgb;
            vec3 nD = texture(uCameraTex, clamp(vTexCoord + vec2(0.0,  uTexelSize.y), 0.001, 0.999)).rgb;
            vec3 nL = texture(uCameraTex, clamp(vTexCoord + vec2(-uTexelSize.x, 0.0), 0.001, 0.999)).rgb;
            vec3 nR = texture(uCameraTex, clamp(vTexCoord + vec2( uTexelSize.x, 0.0), 0.001, 0.999)).rgb;
            vec3 avgN = (nU + nD + nL + nR) * 0.25;
            vec3 color = clamp(center + (center - avgN) * sharpAmt, 0.0, 1.0);

            // 2. Cinematic / Portrait Shallow Depth-of-Field Bokeh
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

            // 3. Photographic Styles Engine (2D Tone x Color + Skin Protection)
            if (uIsLogFlat > 0.5) {
                // Saravi Apple-Log inspired flat grading base
                color = mix(vec3(0.06), vec3(0.94), pow(clamp(color, 0.0, 1.0), vec3(0.82)));
                float y = luma(color);
                color = mix(vec3(y), color, 0.58);
            } else {
                // Tone curve (shadows/contrast)
                float gamma = clamp(1.0 - uStyleTone * 0.48, 0.54, 1.65);
                vec3 sCurve = color * color * (3.0 - 2.0 * color);
                float sMix = clamp(-uStyleTone, 0.0, 0.52);
                color = pow(clamp(mix(color, sCurve, sMix), 0.0001, 1.0), vec3(gamma));

                // Subtle warmth balance
                color.r = clamp(color.r + uStyleWarmth * 0.08, 0.0, 1.0);
                color.b = clamp(color.b - uStyleWarmth * 0.08, 0.0, 1.0);

                // Skin-tone-aware saturation adjustment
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

            // 4. Optional Pro Focus Peaking (amber edge indicator)
            if (uFocusPeaking > 0.5) {
                float g = abs(luma(nR) - luma(nL)) + abs(luma(nU) - luma(nD));
                float peak = smoothstep(0.16, 0.36, g);
                color = mix(color, vec3(1.0, 0.84, 0.04), peak * 0.85);
            }

            fragColor = vec4(color, 1.0);
        }
    """
}
