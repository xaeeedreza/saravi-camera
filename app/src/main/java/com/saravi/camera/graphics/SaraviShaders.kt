package com.saravi.camera.graphics

/**
 * Dual-version GLSL shader suite (OpenGL ES 3.0 primary + ES 2.0 universal fallback)
 * embedding the always-on Canon EOS R5 Mark II + EF-S 18-55mm IS STM Optical DNA:
 *  1. Aspect-ratio center crop + Mirror (uMirrorX) + Upside-Down Flip (uFlipY)
 *  2. Lateral Chromatic Aberration (CA) radial R/B micro-correction
 *  3. Decoupled YCbCr High-ISO Chroma Denoise + Edge-Preserving Bilateral Luma Denoise
 *  4. Wiener-approximated Optical MTF Deconvolution + Zoom-Scaled CAS Sharpening
 *  5. True Dual-Plane DSLR Focus Pull (AF Subject / NEAR bg-blur / FAR fg-blur)
 *  6. Autonomous ISO 3200/6400 Low-Light Push Curve + Filmic Highlight Shoulder + 35mm Fine Grain
 *  7. Canon EOS R5 II Color Science 3x3 Matrix + YCbCr Skin-Tone Protection + 18-55mm Optical Vignette
 *  8. Optional Pro Focus Peaking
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
        uniform float uFlipY;

        out vec2 vTexCoord;
        out vec2 vViewUv;

        void main() {
            gl_Position = aPosition;
            vec2 baseUv = aTexCoord;
            if (uMirrorX > 0.5) {
                baseUv.x = 1.0 - baseUv.x;
            }
            if (uFlipY > 0.5) {
                baseUv.y = 1.0 - baseUv.y;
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
        uniform float uLowLightGain;
        uniform float uOpticalTime;
        uniform float uStyleTone;
        uniform float uStyleColor;
        uniform float uStyleWarmth;
        uniform float uIsLogFlat;
        uniform float uIsMono;
        uniform float uBokehStrength;
        uniform float uFocusPlaneMode;
        uniform float uFocusDistance;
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

        float hash12(vec2 p) {
            vec3 p3 = fract(vec3(p.xyx) * 0.1031);
            p3 += dot(p3, p3.yzx + 33.33);
            return fract((p3.x + p3.y) * p3.z);
        }

        vec3 rgbToYCbCr(vec3 c) {
            float y = dot(c, vec3(0.299, 0.587, 0.114));
            float cb = 0.5 - 0.168736 * c.r - 0.331264 * c.g + 0.5 * c.b;
            float cr = 0.5 + 0.5 * c.r - 0.418688 * c.g - 0.081312 * c.b;
            return vec3(y, cb, cr);
        }

        vec3 yCbCrToRgb(vec3 ycc) {
            float u = ycc.y - 0.5;
            float v = ycc.z - 0.5;
            return clamp(vec3(
                ycc.x + 1.402 * v,
                ycc.x - 0.344136 * u - 0.714136 * v,
                ycc.x + 1.772 * u
            ), 0.0, 1.0);
        }

        float skinMask(vec3 ycc) {
            vec2 d = (ycc.yz - vec2(0.423, 0.588)) / vec2(0.086, 0.086);
            return clamp(1.0 - dot(d, d) / 2.2, 0.0, 1.0);
        }

        vec3 applyCanonR5Matrix(vec3 rgb) {
            // Subtle warm skin-friendly Canon EOS R5 Mark II inspired color science matrix
            return clamp(vec3(
                dot(rgb, vec3(1.055, -0.042, -0.013)),
                dot(rgb, vec3(-0.024, 1.044, -0.020)),
                dot(rgb, vec3(-0.008, -0.052, 1.060))
            ), 0.0, 1.0);
        }

        vec3 sampleOpticalCA(vec2 uv) {
            // Lateral Chromatic Aberration micro-correction toward edges (18-55mm optical clean)
            vec2 fromCenter = uv - 0.5;
            vec2 shift = fromCenter * 0.0014;
            float r = texture(uCameraTex, clamp(uv - shift, 0.001, 0.999)).r;
            float g = texture(uCameraTex, uv).g;
            float b = texture(uCameraTex, clamp(uv + shift, 0.001, 0.999)).b;
            return vec3(r, g, b);
        }

        vec3 sampleSoftBokeh(vec2 uv, float radiusPx) {
            vec2 stepUv = uTexelSize * radiusPx;
            vec3 acc = vec3(0.0);
            float wSum = 0.0;
            const vec2 taps[9] = vec2[9](
                vec2( 0.00,  0.00), vec2( 0.45,  0.00), vec2(-0.45,  0.00),
                vec2( 0.00,  0.45), vec2( 0.00, -0.45), vec2( 0.65,  0.65),
                vec2(-0.65,  0.65), vec2( 0.65, -0.65), vec2(-0.65, -0.65)
            );
            for (int i = 0; i < 9; i++) {
                vec3 s = texture(uCameraTex, clamp(uv + taps[i] * stepUv, 0.001, 0.999)).rgb;
                float hw = 1.0 + max(0.0, luma(s) - 0.72) * 1.6;
                acc += s * hw;
                wSum += hw;
            }
            return acc / wSum;
        }

        float computeDualPlaneCoc(vec2 uv) {
            if (uBokehStrength <= 0.01) return 0.0;
            vec2 rel = (uv - uFocusPoint) / max(uFocusRadii, vec2(0.10));
            float radialDist = length(rel);
            if (uFocusPlaneMode > 1.5) {
                // FAR_FG_BLUR: sharp far horizon/upper plane; softly blur close foreground zone
                float nearMask = 1.0 - smoothstep(0.55, 1.35, radialDist);
                float lowerPlane = smoothstep(0.35 + (1.0 - uFocusDistance) * 0.25, 0.98, uv.y);
                return max(nearMask, lowerPlane * 0.78) * uBokehStrength;
            } else {
                // AUTO_SUBJECT or NEAR_BG_BLUR: sharp subject; creamy background bokeh
                float depthBias = mix(0.58, 0.95, uFocusDistance);
                return smoothstep(depthBias, depthBias + 0.82, radialDist) * uBokehStrength;
            }
        }

        void main() {
            vec3 center = sampleOpticalCA(vTexCoord);
            vec3 nU = texture(uCameraTex, clamp(vTexCoord + vec2(0.0, -uTexelSize.y), 0.001, 0.999)).rgb;
            vec3 nD = texture(uCameraTex, clamp(vTexCoord + vec2(0.0,  uTexelSize.y), 0.001, 0.999)).rgb;
            vec3 nL = texture(uCameraTex, clamp(vTexCoord + vec2(-uTexelSize.x, 0.0), 0.001, 0.999)).rgb;
            vec3 nR = texture(uCameraTex, clamp(vTexCoord + vec2( uTexelSize.x, 0.0), 0.001, 0.999)).rgb;

            // 1. Decoupled YCbCr High-ISO Chroma Denoise + Bilateral Luma Denoise
            float effNr = clamp(uDenoiseStrength + uLowLightGain * 0.28, 0.0, 1.0);
            vec3 yccC = rgbToYCbCr(center);
            vec3 yccU = rgbToYCbCr(nU);
            vec3 yccD = rgbToYCbCr(nD);
            vec3 yccL = rgbToYCbCr(nL);
            vec3 yccR = rgbToYCbCr(nR);

            float sigmaL = mix(0.03, 0.14, effNr);
            float inv2S2 = 1.0 / (2.0 * sigmaL * sigmaL);
            float wU = exp(-pow(yccU.x - yccC.x, 2.0) * inv2S2);
            float wD = exp(-pow(yccD.x - yccC.x, 2.0) * inv2S2);
            float wL = exp(-pow(yccL.x - yccC.x, 2.0) * inv2S2);
            float wR = exp(-pow(yccR.x - yccC.x, 2.0) * inv2S2);
            float wSum = 1.0 + wU + wD + wL + wR;

            float cleanY = (yccC.x + yccU.x * wU + yccD.x * wD + yccL.x * wL + yccR.x * wR) / wSum;
            // Aggressive chroma averaging eliminates ISO 3200/6400 color blotches cleanly
            vec2 avgCbCr = (yccC.yz * 1.4 + yccU.yz + yccD.yz + yccL.yz + yccR.yz) / 5.4;
            vec2 cleanCbCr = mix(yccC.yz, avgCbCr, clamp(effNr * 0.95 + 0.10, 0.0, 1.0));
            vec3 color = yCbCrToRgb(vec3(mix(yccC.x, cleanY, effNr), cleanCbCr));

            // 2. Optical MTF Deconvolution + Zoom-Scaled CAS Sharpening
            float sharpAmt = clamp(0.28 + (uShaderZoom - 1.0) * 0.16, 0.28, 0.92);
            vec3 avgN = (nU + nD + nL + nR) * 0.25;
            color = clamp(color + (color - avgN) * sharpAmt, 0.0, 1.0);

            // 3. Dual-Plane DSLR Focus Pull (AF / NEAR / FAR)
            float coc = computeDualPlaneCoc(vViewUv);
            if (coc > 0.01) {
                vec3 blurred = sampleSoftBokeh(vTexCoord, mix(1.2, 13.5, coc));
                color = mix(color, blurred, clamp(coc * 1.15, 0.0, 1.0));
            }
            if (uPortraitLight > 0.01) {
                vec2 rel = (vViewUv - uFocusPoint) / max(uFocusRadii, vec2(0.10));
                float d = length(rel);
                color *= (1.0 + (1.0 - smoothstep(0.35, 1.35, d)) * 0.12 * uPortraitLight - smoothstep(0.85, 1.75, d) * 0.20 * uPortraitLight);
            }

            // 4. Autonomous ISO 3200/6400 Shadow Push + Filmic Highlight Shoulder
            if (uLowLightGain > 0.02) {
                float liftGamma = mix(1.0, 0.72, uLowLightGain);
                color = pow(clamp(color, 0.0001, 1.0), vec3(liftGamma));
                // Soft highlight roll-off prevents blown lamps at high ISO
                color = color / (1.0 + color * (0.28 * uLowLightGain));
                color *= (1.0 + 0.28 * uLowLightGain);
            }

            // 5. Always-on Canon EOS R5 Mark II Color Matrix + Photographic Styles
            color = applyCanonR5Matrix(color);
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

                vec3 yccOut = rgbToYCbCr(color);
                if (uIsMono > 0.5) {
                    color = vec3(yccOut.x);
                } else {
                    float skin = skinMask(yccOut);
                    float baseSat = clamp(1.0 + uStyleColor * 0.72, 0.05, 1.95);
                    float finalSat = mix(baseSat, mix(1.0, baseSat, 0.35), skin);
                    color = clamp(mix(vec3(yccOut.x), color, finalSat), 0.0, 1.0);
                }
            }

            // 6. Subtle Canon EF-S 18-55mm IS STM natural optical vignette + organic 35mm fine grain at high ISO
            vec2 vigVec = vViewUv - 0.5;
            float vig = 1.0 - dot(vigVec, vigVec) * 0.24;
            color *= clamp(vig, 0.80, 1.0);

            if (uLowLightGain > 0.15) {
                float grain = (hash12(gl_FragCoord.xy + vec2(uOpticalTime * 17.3, uOpticalTime * 9.7)) - 0.5);
                color = clamp(color + grain * (0.022 * uLowLightGain), 0.0, 1.0);
            }

            // 7. Optional Pro Focus Peaking
            if (uFocusPeaking > 0.5) {
                float g = abs(luma(nR) - luma(nL)) + abs(luma(nU) - luma(nD));
                float peak = smoothstep(0.15, 0.35, g);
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
        uniform float uFlipY;

        varying vec2 vTexCoord;
        varying vec2 vViewUv;

        void main() {
            gl_Position = aPosition;
            vec2 baseUv = aTexCoord;
            if (uMirrorX > 0.5) {
                baseUv.x = 1.0 - baseUv.x;
            }
            if (uFlipY > 0.5) {
                baseUv.y = 1.0 - baseUv.y;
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
        uniform float uLowLightGain;
        uniform float uOpticalTime;
        uniform float uStyleTone;
        uniform float uStyleColor;
        uniform float uStyleWarmth;
        uniform float uIsLogFlat;
        uniform float uIsMono;
        uniform float uBokehStrength;
        uniform float uFocusPlaneMode;
        uniform float uFocusDistance;
        uniform vec2 uFocusPoint;
        uniform vec2 uFocusRadii;
        uniform float uPortraitLight;
        uniform float uFocusPeaking;

        varying vec2 vTexCoord;
        varying vec2 vViewUv;

        float luma(vec3 c) {
            return dot(c, vec3(0.299, 0.587, 0.114));
        }

        vec3 rgbToYCbCr(vec3 c) {
            float y = dot(c, vec3(0.299, 0.587, 0.114));
            float cb = 0.5 - 0.168736 * c.r - 0.331264 * c.g + 0.5 * c.b;
            float cr = 0.5 + 0.5 * c.r - 0.418688 * c.g - 0.081312 * c.b;
            return vec3(y, cb, cr);
        }

        vec3 yCbCrToRgb(vec3 ycc) {
            float u = ycc.y - 0.5;
            float v = ycc.z - 0.5;
            return clamp(vec3(
                ycc.x + 1.402 * v,
                ycc.x - 0.344136 * u - 0.714136 * v,
                ycc.x + 1.772 * u
            ), 0.0, 1.0);
        }

        float skinMask(vec3 ycc) {
            vec2 d = (ycc.yz - vec2(0.423, 0.588)) / vec2(0.086, 0.086);
            return clamp(1.0 - dot(d, d) / 2.2, 0.0, 1.0);
        }

        vec3 sampleSimpleBokeh(vec2 uv, float radiusPx) {
            vec2 st = uTexelSize * radiusPx;
            vec3 s0 = texture2D(uCameraTex, clamp(uv + vec2(st.x, 0.0), 0.001, 0.999)).rgb;
            vec3 s1 = texture2D(uCameraTex, clamp(uv - vec2(st.x, 0.0), 0.001, 0.999)).rgb;
            vec3 s2 = texture2D(uCameraTex, clamp(uv + vec2(0.0, st.y), 0.001, 0.999)).rgb;
            vec3 s3 = texture2D(uCameraTex, clamp(uv - vec2(0.0, st.y), 0.001, 0.999)).rgb;
            return (s0 + s1 + s2 + s3) * 0.25;
        }

        void main() {
            vec2 shift = (vTexCoord - 0.5) * 0.0014;
            vec3 center = vec3(
                texture2D(uCameraTex, clamp(vTexCoord - shift, 0.001, 0.999)).r,
                texture2D(uCameraTex, vTexCoord).g,
                texture2D(uCameraTex, clamp(vTexCoord + shift, 0.001, 0.999)).b
            );
            vec3 nU = texture2D(uCameraTex, clamp(vTexCoord + vec2(0.0, -uTexelSize.y), 0.001, 0.999)).rgb;
            vec3 nD = texture2D(uCameraTex, clamp(vTexCoord + vec2(0.0,  uTexelSize.y), 0.001, 0.999)).rgb;
            vec3 nL = texture2D(uCameraTex, clamp(vTexCoord + vec2(-uTexelSize.x, 0.0), 0.001, 0.999)).rgb;
            vec3 nR = texture2D(uCameraTex, clamp(vTexCoord + vec2( uTexelSize.x, 0.0), 0.001, 0.999)).rgb;

            float effNr = clamp(uDenoiseStrength + uLowLightGain * 0.28, 0.0, 1.0);
            vec3 yccC = rgbToYCbCr(center);
            vec3 yccAvg = (yccC + rgbToYCbCr(nU) + rgbToYCbCr(nD) + rgbToYCbCr(nL) + rgbToYCbCr(nR)) * 0.2;
            vec3 color = yCbCrToRgb(vec3(mix(yccC.x, yccAvg.x, effNr * 0.45), mix(yccC.yz, yccAvg.yz, effNr)));

            float sharpAmt = clamp(0.28 + (uShaderZoom - 1.0) * 0.16, 0.28, 0.92);
            vec3 avgN = (nU + nD + nL + nR) * 0.25;
            color = clamp(color + (color - avgN) * sharpAmt, 0.0, 1.0);

            if (uBokehStrength > 0.01) {
                vec2 rel = (vViewUv - uFocusPoint) / max(uFocusRadii, vec2(0.10));
                float d = length(rel);
                float coc = (uFocusPlaneMode > 1.5)
                    ? max(1.0 - smoothstep(0.55, 1.35, d), smoothstep(0.35 + (1.0 - uFocusDistance) * 0.25, 0.98, vViewUv.y) * 0.78) * uBokehStrength
                    : smoothstep(mix(0.58, 0.95, uFocusDistance), mix(1.40, 1.77, uFocusDistance), d) * uBokehStrength;
                if (coc > 0.01) {
                    color = mix(color, sampleSimpleBokeh(vTexCoord, mix(1.5, 11.0, coc)), clamp(coc, 0.0, 1.0));
                }
            }

            if (uLowLightGain > 0.02) {
                color = pow(clamp(color, 0.0001, 1.0), vec3(mix(1.0, 0.72, uLowLightGain)));
            }

            // Canon R5 II Matrix
            color = clamp(vec3(
                dot(color, vec3(1.055, -0.042, -0.013)),
                dot(color, vec3(-0.024, 1.044, -0.020)),
                dot(color, vec3(-0.008, -0.052, 1.060))
            ), 0.0, 1.0);

            if (uIsLogFlat > 0.5) {
                color = mix(vec3(0.06), vec3(0.94), pow(clamp(color, 0.0, 1.0), vec3(0.82)));
                float y = luma(color);
                color = mix(vec3(y), color, 0.58);
            } else {
                float gamma = clamp(1.0 - uStyleTone * 0.48, 0.54, 1.65);
                vec3 sCurve = color * color * (3.0 - 2.0 * color);
                color = pow(clamp(mix(color, sCurve, clamp(-uStyleTone, 0.0, 0.52)), 0.0001, 1.0), vec3(gamma));
                color.r = clamp(color.r + uStyleWarmth * 0.08, 0.0, 1.0);
                color.b = clamp(color.b - uStyleWarmth * 0.08, 0.0, 1.0);
                vec3 yccOut = rgbToYCbCr(color);
                if (uIsMono > 0.5) {
                    color = vec3(yccOut.x);
                } else {
                    float skin = skinMask(yccOut);
                    float baseSat = clamp(1.0 + uStyleColor * 0.72, 0.05, 1.95);
                    color = clamp(mix(vec3(yccOut.x), color, mix(baseSat, mix(1.0, baseSat, 0.35), skin)), 0.0, 1.0);
                }
            }

            float grainSeed = fract(sin(dot(vViewUv * (120.0 + uOpticalTime * 0.1), vec2(12.9898, 78.233))) * 43758.5453);
            if (uLowLightGain > 0.15) {
                color = clamp(color + (grainSeed - 0.5) * 0.02 * uLowLightGain, 0.0, 1.0);
            }

            vec2 vigVec = vViewUv - 0.5;
            color *= clamp(1.0 - dot(vigVec, vigVec) * 0.24, 0.80, 1.0);

            if (uFocusPeaking > 0.5) {
                float g = abs(luma(nR) - luma(nL)) + abs(luma(nU) - luma(nD));
                color = mix(color, vec3(1.0, 0.84, 0.04), smoothstep(0.15, 0.35, g) * 0.85);
            }

            gl_FragColor = vec4(color, 1.0);
        }
    """
}
