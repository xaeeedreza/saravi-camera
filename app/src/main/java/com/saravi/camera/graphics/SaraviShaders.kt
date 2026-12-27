package com.saravi.camera.graphics

/**
 * Saravi v3.0.0 Dual-Version GLSL Cinema Shader Suite (ES 3.0 primary + ES 2.0 universal fallback).
 * Mali-G57 / Helio G99 hardened:
 *  - ZERO pow(negative, 2.0) NaN traps (all squares use explicit x*x)
 *  - ZERO GLSL 300 array constructor syntax issues (unrolled 13-tap Golden-Angle Disc Bokeh)
 *  - Exact ES3 == ES2 uniform parity including ML Kit AI mask (uMaskTex/uHasAiMask),
 *    object color-affinity isolation (uTapColor), local micro-contrast (uClaheBoost),
 *    Zebra overexposure stripes (uZebraEnabled), ACES Filmic highlight shoulder,
 *    Canon EOS R5 II 3x3 matrix, and Sobel Focus Peaking!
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

    val FRAGMENT_SHADER_ES3 = """
#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;

        uniform samplerExternalOES uCameraTex;
        uniform sampler2D uMaskTex;
        uniform float uHasAiMask;
        uniform sampler2D uBlurTex;
        uniform float uHasBlurTex;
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
        uniform vec3 uTapColor;
        uniform float uClaheBoost;
        uniform float uSharpBoost;
        uniform float uPortraitLight;
        uniform float uFocusPeaking;
        uniform float uZebraEnabled;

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

        vec3 acesShoulder(vec3 x) {
            vec3 a = x * (2.51 * x + 0.03);
            vec3 b = x * (2.43 * x + 0.59) + 0.14;
            return clamp(a / max(b, vec3(0.001)), 0.0, 1.0);
        }

        vec3 applyCanonR5Matrix(vec3 rgb) {
            return clamp(vec3(
                dot(rgb, vec3(1.055, -0.042, -0.013)),
                dot(rgb, vec3(-0.024, 1.044, -0.020)),
                dot(rgb, vec3(-0.008, -0.052, 1.060))
            ), 0.0, 1.0);
        }

        vec3 sampleOpticalCA(vec2 uv) {
            vec2 shift = (uv - 0.5) * 0.0013;
            float r = texture(uCameraTex, clamp(uv - shift, 0.001, 0.999)).r;
            float g = texture(uCameraTex, uv).g;
            float b = texture(uCameraTex, clamp(uv + shift, 0.001, 0.999)).b;
            return vec3(r, g, b);
        }

        vec3 sampleDiscBokeh13(vec2 uv, float radiusPx) {
            vec2 st = uTexelSize * radiusPx;
            vec3 acc = vec3(0.0);
            float wSum = 0.0;
            vec3 s; float hw;

            s = texture(uCameraTex, clamp(uv, 0.001, 0.999)).rgb; hw = 1.0 + max(0.0, luma(s) - 0.72) * 1.8; acc += s * hw; wSum += hw;
            s = texture(uCameraTex, clamp(uv + st * vec2( 0.36,  0.00), 0.001, 0.999)).rgb; hw = 1.0 + max(0.0, luma(s) - 0.72) * 1.8; acc += s * hw; wSum += hw;
            s = texture(uCameraTex, clamp(uv + st * vec2(-0.26,  0.34), 0.001, 0.999)).rgb; hw = 1.0 + max(0.0, luma(s) - 0.72) * 1.8; acc += s * hw; wSum += hw;
            s = texture(uCameraTex, clamp(uv + st * vec2( 0.04, -0.50), 0.001, 0.999)).rgb; hw = 1.0 + max(0.0, luma(s) - 0.72) * 1.8; acc += s * hw; wSum += hw;
            s = texture(uCameraTex, clamp(uv + st * vec2( 0.42,  0.40), 0.001, 0.999)).rgb; hw = 1.0 + max(0.0, luma(s) - 0.72) * 1.8; acc += s * hw; wSum += hw;
            s = texture(uCameraTex, clamp(uv + st * vec2(-0.62, -0.14), 0.001, 0.999)).rgb; hw = 1.0 + max(0.0, luma(s) - 0.72) * 1.8; acc += s * hw; wSum += hw;
            s = texture(uCameraTex, clamp(uv + st * vec2( 0.56, -0.45), 0.001, 0.999)).rgb; hw = 1.0 + max(0.0, luma(s) - 0.72) * 1.8; acc += s * hw; wSum += hw;
            s = texture(uCameraTex, clamp(uv + st * vec2(-0.22,  0.74), 0.001, 0.999)).rgb; hw = 1.0 + max(0.0, luma(s) - 0.72) * 1.8; acc += s * hw; wSum += hw;
            s = texture(uCameraTex, clamp(uv + st * vec2(-0.66, -0.52), 0.001, 0.999)).rgb; hw = 1.0 + max(0.0, luma(s) - 0.72) * 1.8; acc += s * hw; wSum += hw;
            s = texture(uCameraTex, clamp(uv + st * vec2( 0.90,  0.04), 0.001, 0.999)).rgb; hw = 1.0 + max(0.0, luma(s) - 0.72) * 1.8; acc += s * hw; wSum += hw;
            s = texture(uCameraTex, clamp(uv + st * vec2(-0.84,  0.46), 0.001, 0.999)).rgb; hw = 1.0 + max(0.0, luma(s) - 0.72) * 1.8; acc += s * hw; wSum += hw;
            s = texture(uCameraTex, clamp(uv + st * vec2( 0.34,  0.90), 0.001, 0.999)).rgb; hw = 1.0 + max(0.0, luma(s) - 0.72) * 1.8; acc += s * hw; wSum += hw;
            s = texture(uCameraTex, clamp(uv + st * vec2( 0.14, -0.96), 0.001, 0.999)).rgb; hw = 1.0 + max(0.0, luma(s) - 0.72) * 1.8; acc += s * hw; wSum += hw;
            return acc / max(wSum, 0.001);
        }

        float computeDualPlaneCoc(vec2 uv, vec3 yccC) {
            if (uBokehStrength <= 0.01) return 0.0;
            vec2 rel = (uv - uFocusPoint) / max(uFocusRadii, vec2(0.08));
            float radialDist = length(rel);
            float coreZone = 1.0 - smoothstep(0.62, 1.18, radialDist);

            // Edge-aware color affinity around tapped object (isolates ANY tapped object, not only faces)
            vec3 tapYcc = rgbToYCbCr(uTapColor);
            float colorAffinity = 1.0 - smoothstep(0.05, 0.22, length(yccC.yz - tapYcc.yz) * 1.5 + abs(yccC.x - tapYcc.x) * 0.45);
            float tapZone = max(coreZone, colorAffinity * (1.0 - smoothstep(0.75, 1.55, radialDist)) * 0.85);

            // Optional ML Kit AI person matte (flip Y because Bitmap mask origin is top-left)
            float aiMask = 0.0;
            if (uHasAiMask > 0.5) {
                aiMask = texture(uMaskTex, vec2(uv.x, 1.0 - uv.y)).r;
            }
            float focusZone = (uHasAiMask > 0.5)
                ? max(smoothstep(0.30, 0.65, aiMask), coreZone * 0.60)
                : tapZone;

            if (uFocusPlaneMode > 1.5) {
                // FAR_FG_BLUR: blur ONLY the tapped spot/subject; rest of frame stays 100% sharp
                return focusZone * uBokehStrength;
            } else {
                // AUTO_SUBJECT or NEAR_BG_BLUR: tapped spot stays 100% sharp; blur outside into creamy bokeh
                return (1.0 - focusZone) * uBokehStrength;
            }
        }

        void main() {
            vec3 center = sampleOpticalCA(vTexCoord);
            vec3 nU = texture(uCameraTex, clamp(vTexCoord + vec2(0.0, -uTexelSize.y), 0.001, 0.999)).rgb;
            vec3 nD = texture(uCameraTex, clamp(vTexCoord + vec2(0.0,  uTexelSize.y), 0.001, 0.999)).rgb;
            vec3 nL = texture(uCameraTex, clamp(vTexCoord + vec2(-uTexelSize.x, 0.0), 0.001, 0.999)).rgb;
            vec3 nR = texture(uCameraTex, clamp(vTexCoord + vec2( uTexelSize.x, 0.0), 0.001, 0.999)).rgb;

            // 1. Decoupled YCbCr High-ISO Chroma Denoise + Bilateral Luma Denoise (NaN-free!)
            float effNr = clamp(uDenoiseStrength + uLowLightGain * 0.26, 0.0, 1.0);
            vec3 yccC = rgbToYCbCr(center);
            vec3 yccU = rgbToYCbCr(nU);
            vec3 yccD = rgbToYCbCr(nD);
            vec3 yccL = rgbToYCbCr(nL);
            vec3 yccR = rgbToYCbCr(nR);

            float sigmaL = mix(0.03, 0.14, effNr);
            float inv2S2 = 1.0 / (2.0 * sigmaL * sigmaL);
            float dU = yccU.x - yccC.x;
            float dD = yccD.x - yccC.x;
            float dL = yccL.x - yccC.x;
            float dR = yccR.x - yccC.x;
            float wU = exp(-(dU * dU) * inv2S2);
            float wD = exp(-(dD * dD) * inv2S2);
            float wL = exp(-(dL * dL) * inv2S2);
            float wR = exp(-(dR * dR) * inv2S2);
            float wSum = 1.0 + wU + wD + wL + wR;

            float cleanY = (yccC.x + yccU.x * wU + yccD.x * wD + yccL.x * wL + yccR.x * wR) / wSum;
            vec2 avgCbCr = (yccC.yz * 1.4 + yccU.yz + yccD.yz + yccL.yz + yccR.yz) / 5.4;
            vec2 cleanCbCr = mix(yccC.yz, avgCbCr, clamp(effNr * 0.95 + 0.10, 0.0, 1.0));
            vec3 color = yCbCrToRgb(vec3(mix(yccC.x, cleanY, effNr), cleanCbCr));

            // 2. Optical MTF Deconvolution + Local Micro-Contrast (auto-evolved uSharpBoost)
            vec3 avgN = (nU + nD + nL + nR) * 0.25;
            float sharpAmt = clamp(uSharpBoost + (uShaderZoom - 1.0) * 0.16, 0.22, 1.05);
            color = clamp(color + (color - avgN) * sharpAmt, 0.0, 1.0);
            if (uClaheBoost > 0.01) {
                vec3 wideBlur = (
                    texture(uCameraTex, clamp(vTexCoord + uTexelSize * vec2( 4.0,  0.0), 0.001, 0.999)).rgb +
                    texture(uCameraTex, clamp(vTexCoord + uTexelSize * vec2(-4.0,  0.0), 0.001, 0.999)).rgb +
                    texture(uCameraTex, clamp(vTexCoord + uTexelSize * vec2( 0.0,  4.0), 0.001, 0.999)).rgb +
                    texture(uCameraTex, clamp(vTexCoord + uTexelSize * vec2( 0.0, -4.0), 0.001, 0.999)).rgb
                ) * 0.25;
                color = clamp(color + (color - wideBlur) * (0.28 * uClaheBoost), 0.0, 1.0);
            }

            // 3. 2-Pass GPU FBO 121-Tap Separable Selective-Focus Bokeh (with disc fallback)
            float coc = computeDualPlaneCoc(vViewUv, yccC);
            if (coc > 0.02) {
                vec3 blurred = (uHasBlurTex > 0.5)
                    ? texture(uBlurTex, vViewUv).rgb
                    : sampleDiscBokeh13(vTexCoord, mix(4.0, 30.0, coc));
                color = mix(color, blurred, clamp(coc, 0.0, 1.0));
            }
            if (uPortraitLight > 0.01) {
                vec2 rel = (vViewUv - uFocusPoint) / max(uFocusRadii, vec2(0.10));
                float d = length(rel);
                color *= (1.0 + (1.0 - smoothstep(0.35, 1.35, d)) * 0.12 * uPortraitLight - smoothstep(0.85, 1.75, d) * 0.20 * uPortraitLight);
            }

            // 4. Autonomous ISO 3200/6400 Shadow Push + ACES Filmic Highlight Shoulder
            if (uLowLightGain > 0.02) {
                float liftGamma = mix(1.0, 0.72, uLowLightGain);
                color = pow(clamp(color, 0.0001, 1.0), vec3(liftGamma));
                vec3 filmic = acesShoulder(color * (1.0 + 0.35 * uLowLightGain));
                color = mix(color, filmic, 0.48 * uLowLightGain);
            }

            // 5. Canon EOS R5 Mark II Color Matrix + Photographic Styles
            color = applyCanonR5Matrix(color);
            if (uIsLogFlat > 0.5) {
                color = mix(vec3(0.06), vec3(0.94), pow(clamp(color, 0.0001, 1.0), vec3(0.82)));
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

            // 6. Subtle EF-S 18-55mm IS STM vignette + organic 35mm fine grain
            vec2 vigVec = vViewUv - 0.5;
            color *= clamp(1.0 - dot(vigVec, vigVec) * 0.22, 0.82, 1.0);
            if (uLowLightGain > 0.15) {
                float grain = hash12(gl_FragCoord.xy + vec2(uOpticalTime * 17.3, uOpticalTime * 9.7)) - 0.5;
                color = clamp(color + grain * (0.020 * uLowLightGain), 0.0, 1.0);
            }

            // 7. Pro Focus Peaking (Sobel Edges)
            if (uFocusPeaking > 0.5) {
                float g = abs(luma(nR) - luma(nL)) + abs(luma(nU) - luma(nD));
                color = mix(color, vec3(0.20, 0.98, 0.55), smoothstep(0.13, 0.30, g) * 0.88);
            }

            // 8. Zebra Overexposure Stripes (luma >= 0.95)
            if (uZebraEnabled > 0.5 && luma(color) >= 0.95) {
                float stripe = step(0.5, fract((gl_FragCoord.x + gl_FragCoord.y + uOpticalTime * 32.0) * 0.08));
                color = mix(color, vec3(1.0, 0.15, 0.12), stripe * 0.58);
            }

            fragColor = vec4(color, 1.0);
        }
    """.trimIndent()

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

    val FRAGMENT_SHADER_ES2 = """
#version 100
#extension GL_OES_EGL_image_external : require
precision mediump float;

        uniform samplerExternalOES uCameraTex;
        uniform sampler2D uMaskTex;
        uniform float uHasAiMask;
        uniform sampler2D uBlurTex;
        uniform float uHasBlurTex;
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
        uniform vec3 uTapColor;
        uniform float uClaheBoost;
        uniform float uSharpBoost;
        uniform float uPortraitLight;
        uniform float uFocusPeaking;
        uniform float uZebraEnabled;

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

        vec3 sampleDiscBokeh9(vec2 uv, float radiusPx) {
            vec2 st = uTexelSize * radiusPx;
            vec3 acc = texture2D(uCameraTex, clamp(uv, 0.001, 0.999)).rgb;
            acc += texture2D(uCameraTex, clamp(uv + st * vec2( 0.48,  0.00), 0.001, 0.999)).rgb;
            acc += texture2D(uCameraTex, clamp(uv + st * vec2(-0.48,  0.00), 0.001, 0.999)).rgb;
            acc += texture2D(uCameraTex, clamp(uv + st * vec2( 0.00,  0.48), 0.001, 0.999)).rgb;
            acc += texture2D(uCameraTex, clamp(uv + st * vec2( 0.00, -0.48), 0.001, 0.999)).rgb;
            acc += texture2D(uCameraTex, clamp(uv + st * vec2( 0.72,  0.72), 0.001, 0.999)).rgb;
            acc += texture2D(uCameraTex, clamp(uv + st * vec2(-0.72,  0.72), 0.001, 0.999)).rgb;
            acc += texture2D(uCameraTex, clamp(uv + st * vec2( 0.72, -0.72), 0.001, 0.999)).rgb;
            acc += texture2D(uCameraTex, clamp(uv + st * vec2(-0.72, -0.72), 0.001, 0.999)).rgb;
            return acc / 9.0;
        }

        void main() {
            vec2 shift = (vTexCoord - 0.5) * 0.0013;
            vec3 center = vec3(
                texture2D(uCameraTex, clamp(vTexCoord - shift, 0.001, 0.999)).r,
                texture2D(uCameraTex, vTexCoord).g,
                texture2D(uCameraTex, clamp(vTexCoord + shift, 0.001, 0.999)).b
            );
            vec3 nU = texture2D(uCameraTex, clamp(vTexCoord + vec2(0.0, -uTexelSize.y), 0.001, 0.999)).rgb;
            vec3 nD = texture2D(uCameraTex, clamp(vTexCoord + vec2(0.0,  uTexelSize.y), 0.001, 0.999)).rgb;
            vec3 nL = texture2D(uCameraTex, clamp(vTexCoord + vec2(-uTexelSize.x, 0.0), 0.001, 0.999)).rgb;
            vec3 nR = texture2D(uCameraTex, clamp(vTexCoord + vec2( uTexelSize.x, 0.0), 0.001, 0.999)).rgb;

            float effNr = clamp(uDenoiseStrength + uLowLightGain * 0.26, 0.0, 1.0);
            vec3 yccC = rgbToYCbCr(center);
            vec3 yccAvg = (yccC + rgbToYCbCr(nU) + rgbToYCbCr(nD) + rgbToYCbCr(nL) + rgbToYCbCr(nR)) * 0.2;
            vec3 color = yCbCrToRgb(vec3(mix(yccC.x, yccAvg.x, effNr * 0.45), mix(yccC.yz, yccAvg.yz, effNr)));

            float sharpAmt = clamp(uSharpBoost + (uShaderZoom - 1.0) * 0.16 + uClaheBoost * 0.18, 0.22, 1.05);
            vec3 avgN = (nU + nD + nL + nR) * 0.25;
            color = clamp(color + (color - avgN) * sharpAmt, 0.0, 1.0);

            if (uBokehStrength > 0.02) {
                vec2 rel = (vViewUv - uFocusPoint) / max(uFocusRadii, vec2(0.08));
                float radialDist = length(rel);
                float coreZone = 1.0 - smoothstep(0.62, 1.18, radialDist);
                vec3 tapYcc = rgbToYCbCr(uTapColor);
                float colorAffinity = 1.0 - smoothstep(0.05, 0.22, length(yccC.yz - tapYcc.yz) * 1.5 + abs(yccC.x - tapYcc.x) * 0.45);
                float tapZone = max(coreZone, colorAffinity * (1.0 - smoothstep(0.75, 1.55, radialDist)) * 0.85);
                float aiMask = (uHasAiMask > 0.5) ? texture2D(uMaskTex, vec2(vViewUv.x, 1.0 - vViewUv.y)).r : 0.0;
                float focusZone = (uHasAiMask > 0.5)
                    ? max(smoothstep(0.30, 0.65, aiMask), coreZone * 0.60)
                    : tapZone;
                float coc = (uFocusPlaneMode > 1.5)
                    ? focusZone * uBokehStrength
                    : (1.0 - focusZone) * uBokehStrength;
                if (coc > 0.02) {
                    vec3 blurred = (uHasBlurTex > 0.5)
                        ? texture2D(uBlurTex, vViewUv).rgb
                        : sampleDiscBokeh9(vTexCoord, mix(4.0, 26.0, coc));
                    color = mix(color, blurred, clamp(coc, 0.0, 1.0));
                }
            }

            if (uPortraitLight > 0.01) {
                vec2 relP = (vViewUv - uFocusPoint) / max(uFocusRadii, vec2(0.10));
                float dP = length(relP);
                color *= (1.0 + (1.0 - smoothstep(0.35, 1.35, dP)) * 0.12 * uPortraitLight - smoothstep(0.85, 1.75, dP) * 0.20 * uPortraitLight);
            }

            if (uLowLightGain > 0.02) {
                color = pow(clamp(color, 0.0001, 1.0), vec3(mix(1.0, 0.72, uLowLightGain)));
            }

            color = clamp(vec3(
                dot(color, vec3(1.055, -0.042, -0.013)),
                dot(color, vec3(-0.024, 1.044, -0.020)),
                dot(color, vec3(-0.008, -0.052, 1.060))
            ), 0.0, 1.0);

            if (uIsLogFlat > 0.5) {
                color = mix(vec3(0.06), vec3(0.94), pow(clamp(color, 0.0001, 1.0), vec3(0.82)));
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

            if (uLowLightGain > 0.15) {
                float grainSeed = fract(sin(dot(vViewUv * (120.0 + uOpticalTime * 0.1), vec2(12.9898, 78.233))) * 43758.5453);
                color = clamp(color + (grainSeed - 0.5) * 0.020 * uLowLightGain, 0.0, 1.0);
            }

            vec2 vigVec = vViewUv - 0.5;
            color *= clamp(1.0 - dot(vigVec, vigVec) * 0.22, 0.82, 1.0);

            if (uFocusPeaking > 0.5) {
                float g = abs(luma(nR) - luma(nL)) + abs(luma(nU) - luma(nD));
                color = mix(color, vec3(0.20, 0.98, 0.55), smoothstep(0.13, 0.30, g) * 0.88);
            }

            if (uZebraEnabled > 0.5 && luma(color) >= 0.95) {
                float stripe = step(0.5, fract((gl_FragCoord.x + gl_FragCoord.y + uOpticalTime * 32.0) * 0.08));
                color = mix(color, vec3(1.0, 0.15, 0.12), stripe * 0.58);
            }

            gl_FragColor = vec4(color, 1.0);
        }
    """.trimIndent()

    val PASSTHROUGH_VERTEX_ES2 = """
#version 100
precision highp float;
attribute vec4 aPosition;
attribute vec2 aTexCoord;
uniform mat4 uStMatrix;
uniform vec2 uAspectScale;
uniform float uShaderZoom;
uniform float uMirrorX;
uniform float uFlipY;
varying vec2 vTexCoord;
void main() {
    gl_Position = aPosition;
    vec2 baseUv = aTexCoord;
    if (uMirrorX > 0.5) { baseUv.x = 1.0 - baseUv.x; }
    if (uFlipY > 0.5) { baseUv.y = 1.0 - baseUv.y; }
    vec2 centered = ((baseUv - 0.5) * uAspectScale) / max(1.0, uShaderZoom) + 0.5;
    centered = clamp(centered, 0.001, 0.999);
    vec4 mapped = uStMatrix * vec4(centered, 0.0, 1.0);
    vTexCoord = mapped.xy;
}
""".trimIndent()

    val PASSTHROUGH_FRAGMENT_ES2 = """
#version 100
#extension GL_OES_EGL_image_external : require
precision mediump float;
uniform samplerExternalOES uCameraTex;
varying vec2 vTexCoord;
void main() {
    gl_FragColor = vec4(texture2D(uCameraTex, vTexCoord).rgb, 1.0);
}
""".trimIndent()

    // ----- 2-Pass GPU FBO Separable Blur Shaders (True 121-Tap Creamy Bokeh on GLES2 & GLES3) -----
    val BLUR_COPY_FRAGMENT_ES3 = """
#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
uniform samplerExternalOES uCameraTex;
in vec2 vTexCoord;
out vec4 fragColor;
void main() {
    fragColor = vec4(texture(uCameraTex, vTexCoord).rgb, 1.0);
}
""".trimIndent()

    val BLUR_COPY_FRAGMENT_ES2 = """
#version 100
#extension GL_OES_EGL_image_external : require
precision mediump float;
uniform samplerExternalOES uCameraTex;
varying vec2 vTexCoord;
void main() {
    gl_FragColor = vec4(texture2D(uCameraTex, vTexCoord).rgb, 1.0);
}
""".trimIndent()

    val SEP_BLUR_VERTEX_ES3 = """
#version 300 es
precision highp float;
in vec4 aPosition;
in vec2 aTexCoord;
out vec2 vUv;
void main() {
    gl_Position = aPosition;
    vUv = aTexCoord;
}
""".trimIndent()

    val SEP_BLUR_FRAGMENT_ES3 = """
#version 300 es
precision mediump float;
uniform sampler2D uSourceTex;
uniform vec2 uTexelStep;
in vec2 vUv;
out vec4 fragColor;
void main() {
    vec3 sum = vec3(0.0);
    sum += texture(uSourceTex, clamp(vUv - uTexelStep * 5.0, 0.001, 0.999)).rgb * 0.036;
    sum += texture(uSourceTex, clamp(vUv - uTexelStep * 4.0, 0.001, 0.999)).rgb * 0.056;
    sum += texture(uSourceTex, clamp(vUv - uTexelStep * 3.0, 0.001, 0.999)).rgb * 0.082;
    sum += texture(uSourceTex, clamp(vUv - uTexelStep * 2.0, 0.001, 0.999)).rgb * 0.106;
    sum += texture(uSourceTex, clamp(vUv - uTexelStep * 1.0, 0.001, 0.999)).rgb * 0.125;
    sum += texture(uSourceTex, clamp(vUv, 0.001, 0.999)).rgb * 0.190;
    sum += texture(uSourceTex, clamp(vUv + uTexelStep * 1.0, 0.001, 0.999)).rgb * 0.125;
    sum += texture(uSourceTex, clamp(vUv + uTexelStep * 2.0, 0.001, 0.999)).rgb * 0.106;
    sum += texture(uSourceTex, clamp(vUv + uTexelStep * 3.0, 0.001, 0.999)).rgb * 0.082;
    sum += texture(uSourceTex, clamp(vUv + uTexelStep * 4.0, 0.001, 0.999)).rgb * 0.056;
    sum += texture(uSourceTex, clamp(vUv + uTexelStep * 5.0, 0.001, 0.999)).rgb * 0.036;
    fragColor = vec4(sum, 1.0);
}
""".trimIndent()

    val SEP_BLUR_VERTEX_ES2 = """
#version 100
precision highp float;
attribute vec4 aPosition;
attribute vec2 aTexCoord;
varying vec2 vUv;
void main() {
    gl_Position = aPosition;
    vUv = aTexCoord;
}
""".trimIndent()

    val SEP_BLUR_FRAGMENT_ES2 = """
#version 100
precision mediump float;
uniform sampler2D uSourceTex;
uniform vec2 uTexelStep;
varying vec2 vUv;
void main() {
    vec3 sum = vec3(0.0);
    sum += texture2D(uSourceTex, clamp(vUv - uTexelStep * 5.0, 0.001, 0.999)).rgb * 0.036;
    sum += texture2D(uSourceTex, clamp(vUv - uTexelStep * 4.0, 0.001, 0.999)).rgb * 0.056;
    sum += texture2D(uSourceTex, clamp(vUv - uTexelStep * 3.0, 0.001, 0.999)).rgb * 0.082;
    sum += texture2D(uSourceTex, clamp(vUv - uTexelStep * 2.0, 0.001, 0.999)).rgb * 0.106;
    sum += texture2D(uSourceTex, clamp(vUv - uTexelStep * 1.0, 0.001, 0.999)).rgb * 0.125;
    sum += texture2D(uSourceTex, clamp(vUv, 0.001, 0.999)).rgb * 0.190;
    sum += texture2D(uSourceTex, clamp(vUv + uTexelStep * 1.0, 0.001, 0.999)).rgb * 0.125;
    sum += texture2D(uSourceTex, clamp(vUv + uTexelStep * 2.0, 0.001, 0.999)).rgb * 0.106;
    sum += texture2D(uSourceTex, clamp(vUv + uTexelStep * 3.0, 0.001, 0.999)).rgb * 0.082;
    sum += texture2D(uSourceTex, clamp(vUv + uTexelStep * 4.0, 0.001, 0.999)).rgb * 0.056;
    sum += texture2D(uSourceTex, clamp(vUv + uTexelStep * 5.0, 0.001, 0.999)).rgb * 0.036;
    gl_FragColor = vec4(sum, 1.0);
}
""".trimIndent()
}
