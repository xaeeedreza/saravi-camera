package com.saravi.camera.graphics

/**
 * Saravi v3.4.0 Khronos-Compliant Dual-Version GLSL Cinema Shader Suite (ES 3.0 + ES 2.0).
 * Critical linker-hardened guarantees:
 *  - ZERO uniform names shared between ANY Vertex Shader and Fragment Shader (eliminates the
 *    GLSL ES 1.00/3.00 highp-vs-mediump uShaderZoom link crash on Mali/Samsung GPUs!).
 *  - Fragment uniform budget packed into 7 vec4s + 3 samplers (10 total <= ES 2.0 minimum 16).
 *  - Dedicated BLUR_COPY_VERTEX_ES3/ES2 emitting ONLY vTexCoord (exact varying parity).
 *  - Specular-highlight energy boost in blur copy for authentic prime-lens bokeh orbs.
 *  - 4-mode selective depth field: AF, BG blur, FG blur, and TILT linear focal plane +
 *    joint bilateral color/luma subject isolation + AMD FidelityFX CAS inside the focused zone.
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

    val FRAGMENT_SHADER_ES3 = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;

uniform samplerExternalOES uCameraTex;
uniform sampler2D uMaskTex;
uniform sampler2D uBlurTex;
uniform vec4 uTexelBlur;
uniform vec4 uOpticalParams;
uniform vec4 uStyleParams;
uniform vec4 uFocusConfig;
uniform vec4 uFocusGeom;
uniform vec4 uTapColorData;
uniform vec4 uEnhanceFlags;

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
    vec2 st = uTexelBlur.xy * radiusPx;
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

float computeFocusCoc(vec2 uv, vec3 yccC) {
    float bokeh = uFocusConfig.x;
    if (bokeh <= 0.01) return 0.0;
    float mode = uFocusConfig.y;
    if (mode > 2.5) {
        // Mode 3: TILT_PLANE — linear Canon TS-E / cinema focal plane band
        float bandDist = abs(uv.y - uFocusGeom.y) / max(uFocusGeom.w * 0.65, 0.06);
        float planeSharp = 1.0 - smoothstep(0.45, 1.35, bandDist);
        return (1.0 - planeSharp) * bokeh;
    }

    vec2 rel = (uv - uFocusGeom.xy) / max(uFocusGeom.zw, vec2(0.08));
    float radialDist = length(rel);
    float coreZone = 1.0 - smoothstep(0.55, 1.15, radialDist);

    // Joint bilateral color + luminance affinity snaps mask to tapped object boundaries
    vec3 tapYcc = rgbToYCbCr(uTapColorData.rgb);
    float chromaDiff = length(yccC.yz - tapYcc.yz) * 1.85;
    float lumaDiff = abs(yccC.x - tapYcc.x) * 0.55;
    float colorAffinity = 1.0 - smoothstep(0.06, 0.24, chromaDiff + lumaDiff);
    float outerReach = 1.0 - smoothstep(0.65, 1.75, radialDist);
    float objectZone = clamp(max(coreZone * (0.45 + 0.55 * colorAffinity), colorAffinity * outerReach * 0.95), 0.0, 1.0);
    objectZone = max(objectZone, 1.0 - smoothstep(0.32, 0.68, radialDist));

    float aiMask = 0.0;
    if (uTexelBlur.w > 0.5) {
        aiMask = texture(uMaskTex, vec2(uv.x, 1.0 - uv.y)).r;
    }
    float focusZone = (uTexelBlur.w > 0.5)
        ? max(smoothstep(0.30, 0.65, aiMask), objectZone * 0.65)
        : objectZone;

    if (mode > 1.5) {
        // Mode 2: FAR_FG_BLUR — blur tapped spot/foreground, outside stays sharp
        return focusZone * bokeh;
    }
    // Mode 0/1: AUTO_SUBJECT / NEAR_BG_BLUR — tapped subject sharp, outside creamy bokeh
    return (1.0 - focusZone) * bokeh;
}

void main() {
    vec2 texel = uTexelBlur.xy;
    float fragZoom = uOpticalParams.x;
    float denoiseStrength = uOpticalParams.y;
    float lowLightGain = uOpticalParams.z;
    float opticalTime = uOpticalParams.w;
    float styleTone = uStyleParams.x;
    float styleColor = uStyleParams.y;
    float styleWarmth = uStyleParams.z;
    float styleFlags = uStyleParams.w;
    float portraitLight = uFocusConfig.w;
    float claheBoost = uEnhanceFlags.x;
    float sharpBoost = uEnhanceFlags.y;
    float focusPeaking = uEnhanceFlags.z;
    float zebraEnabled = uEnhanceFlags.w;

    vec3 center = sampleOpticalCA(vTexCoord);
    vec3 nU = texture(uCameraTex, clamp(vTexCoord + vec2(0.0, -texel.y), 0.001, 0.999)).rgb;
    vec3 nD = texture(uCameraTex, clamp(vTexCoord + vec2(0.0,  texel.y), 0.001, 0.999)).rgb;
    vec3 nL = texture(uCameraTex, clamp(vTexCoord + vec2(-texel.x, 0.0), 0.001, 0.999)).rgb;
    vec3 nR = texture(uCameraTex, clamp(vTexCoord + vec2( texel.x, 0.0), 0.001, 0.999)).rgb;

    // 1. Decoupled YCbCr High-ISO Chroma Denoise + Bilateral Luma Denoise
    float effNr = clamp(denoiseStrength + lowLightGain * 0.26, 0.0, 1.0);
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

    // 2. Selective-Focus Circle of Confusion (CoC)
    float coc = computeFocusCoc(vViewUv, yccC);

    // 3. AMD FidelityFX CAS inside the focused zone (zero halo ringing) + local micro-contrast
    float sharpAmt = clamp(sharpBoost + (fragZoom - 1.0) * 0.16, 0.22, 1.0);
    vec3 mn = min(color, min(min(nU, nD), min(nL, nR)));
    vec3 mx = max(color, max(max(nU, nD), max(nL, nR)));
    vec3 casAmp = sqrt(clamp(min(mn, vec3(1.0) - mx) / max(mx, vec3(0.001)), 0.0, 1.0));
    float casPeak = -1.0 / (8.0 - sharpAmt * 3.0);
    vec3 casW = casAmp * casPeak;
    vec3 casColor = clamp((color + casW * (nU + nD + nL + nR)) / max(vec3(0.05), vec3(1.0) + 4.0 * casW), 0.0, 1.0);
    float sharpMask = clamp(1.0 - coc, 0.0, 1.0);
    color = mix(color, casColor, sharpMask);

    if (claheBoost > 0.01 && sharpMask > 0.05) {
        vec3 wideBlur = (
            texture(uCameraTex, clamp(vTexCoord + texel * vec2( 4.0,  0.0), 0.001, 0.999)).rgb +
            texture(uCameraTex, clamp(vTexCoord + texel * vec2(-4.0,  0.0), 0.001, 0.999)).rgb +
            texture(uCameraTex, clamp(vTexCoord + texel * vec2( 0.0,  4.0), 0.001, 0.999)).rgb +
            texture(uCameraTex, clamp(vTexCoord + texel * vec2( 0.0, -4.0), 0.001, 0.999)).rgb
        ) * 0.25;
        color = clamp(color + (color - wideBlur) * (0.28 * claheBoost * sharpMask), 0.0, 1.0);
    }

    // 4. 3-Tier Ping-Pong GPU FBO Separable Gaussian Bokeh Blend
    if (coc > 0.01) {
        vec3 blurred = (uTexelBlur.z > 0.5)
            ? texture(uBlurTex, vViewUv).rgb
            : sampleDiscBokeh13(vTexCoord, mix(4.0, 30.0, coc));
        float blendAmt = smoothstep(0.0, 0.92, clamp(coc, 0.0, 1.0));
        color = mix(color, blurred, blendAmt);
    }

    if (portraitLight > 0.01) {
        vec2 rel = (vViewUv - uFocusGeom.xy) / max(uFocusGeom.zw, vec2(0.10));
        float d = length(rel);
        color *= (1.0 + (1.0 - smoothstep(0.35, 1.35, d)) * 0.12 * portraitLight - smoothstep(0.85, 1.75, d) * 0.20 * portraitLight);
    }

    // 5. Autonomous ISO 3200/6400 Shadow Push + ACES Filmic Highlight Shoulder
    if (lowLightGain > 0.02) {
        float liftGamma = mix(1.0, 0.72, lowLightGain);
        color = pow(clamp(color, 0.0001, 1.0), vec3(liftGamma));
        vec3 filmic = acesShoulder(color * (1.0 + 0.35 * lowLightGain));
        color = mix(color, filmic, 0.48 * lowLightGain);
    }

    // 6. Canon EOS R5 Mark II Color Matrix + Photographic Styles
    color = applyCanonR5Matrix(color);
    if (styleFlags > 0.5 && styleFlags < 1.5) {
        color = mix(vec3(0.06), vec3(0.94), pow(clamp(color, 0.0001, 1.0), vec3(0.82)));
        float y = luma(color);
        color = mix(vec3(y), color, 0.58);
    } else {
        float gamma = clamp(1.0 - styleTone * 0.48, 0.54, 1.65);
        vec3 sCurve = color * color * (3.0 - 2.0 * color);
        float sMix = clamp(-styleTone, 0.0, 0.52);
        color = pow(clamp(mix(color, sCurve, sMix), 0.0001, 1.0), vec3(gamma));

        color.r = clamp(color.r + styleWarmth * 0.08, 0.0, 1.0);
        color.b = clamp(color.b - styleWarmth * 0.08, 0.0, 1.0);

        vec3 yccOut = rgbToYCbCr(color);
        if (styleFlags > 1.5) {
            color = vec3(yccOut.x);
        } else {
            float skin = skinMask(yccOut);
            float baseSat = clamp(1.0 + styleColor * 0.72, 0.05, 1.95);
            float finalSat = mix(baseSat, mix(1.0, baseSat, 0.35), skin);
            color = clamp(mix(vec3(yccOut.x), color, finalSat), 0.0, 1.0);
        }
    }

    // 7. Subtle EF-S 18-55mm IS STM vignette + organic 35mm fine grain
    vec2 vigVec = vViewUv - 0.5;
    color *= clamp(1.0 - dot(vigVec, vigVec) * 0.22, 0.82, 1.0);
    if (lowLightGain > 0.15) {
        float grain = hash12(gl_FragCoord.xy + vec2(opticalTime * 17.3, opticalTime * 9.7)) - 0.5;
        color = clamp(color + grain * (0.020 * lowLightGain), 0.0, 1.0);
    }

    // 8. Pro Focus Peaking (Sobel Edges)
    if (focusPeaking > 0.5) {
        float g = abs(luma(nR) - luma(nL)) + abs(luma(nU) - luma(nD));
        color = mix(color, vec3(0.20, 0.98, 0.55), smoothstep(0.13, 0.30, g) * 0.88);
    }

    // 9. Zebra Overexposure Stripes (luma >= 0.95)
    if (zebraEnabled > 0.5 && luma(color) >= 0.95) {
        float stripe = step(0.5, fract((gl_FragCoord.x + gl_FragCoord.y + opticalTime * 32.0) * 0.08));
        color = mix(color, vec3(1.0, 0.15, 0.12), stripe * 0.58);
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

    val FRAGMENT_SHADER_ES2 = """#version 100
#extension GL_OES_EGL_image_external : require
precision mediump float;

uniform samplerExternalOES uCameraTex;
uniform sampler2D uMaskTex;
uniform sampler2D uBlurTex;
uniform vec4 uTexelBlur;
uniform vec4 uOpticalParams;
uniform vec4 uStyleParams;
uniform vec4 uFocusConfig;
uniform vec4 uFocusGeom;
uniform vec4 uTapColorData;
uniform vec4 uEnhanceFlags;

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
    vec2 st = uTexelBlur.xy * radiusPx;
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

float computeFocusCoc(vec2 uv, vec3 yccC) {
    float bokeh = uFocusConfig.x;
    if (bokeh <= 0.01) return 0.0;
    float mode = uFocusConfig.y;
    if (mode > 2.5) {
        // Mode 3: TILT_PLANE — linear Canon TS-E / cinema focal plane band
        float bandDist = abs(uv.y - uFocusGeom.y) / max(uFocusGeom.w * 0.65, 0.06);
        float planeSharp = 1.0 - smoothstep(0.45, 1.35, bandDist);
        return (1.0 - planeSharp) * bokeh;
    }

    vec2 rel = (uv - uFocusGeom.xy) / max(uFocusGeom.zw, vec2(0.08));
    float radialDist = length(rel);
    float coreZone = 1.0 - smoothstep(0.55, 1.15, radialDist);

    vec3 tapYcc = rgbToYCbCr(uTapColorData.rgb);
    float chromaDiff = length(yccC.yz - tapYcc.yz) * 1.85;
    float lumaDiff = abs(yccC.x - tapYcc.x) * 0.55;
    float colorAffinity = 1.0 - smoothstep(0.06, 0.24, chromaDiff + lumaDiff);
    float outerReach = 1.0 - smoothstep(0.65, 1.75, radialDist);
    float objectZone = clamp(max(coreZone * (0.45 + 0.55 * colorAffinity), colorAffinity * outerReach * 0.95), 0.0, 1.0);
    objectZone = max(objectZone, 1.0 - smoothstep(0.32, 0.68, radialDist));

    float aiMask = (uTexelBlur.w > 0.5) ? texture2D(uMaskTex, vec2(uv.x, 1.0 - uv.y)).r : 0.0;
    float focusZone = (uTexelBlur.w > 0.5)
        ? max(smoothstep(0.30, 0.65, aiMask), objectZone * 0.65)
        : objectZone;

    if (mode > 1.5) {
        return focusZone * bokeh;
    }
    return (1.0 - focusZone) * bokeh;
}

void main() {
    vec2 texel = uTexelBlur.xy;
    float fragZoom = uOpticalParams.x;
    float denoiseStrength = uOpticalParams.y;
    float lowLightGain = uOpticalParams.z;
    float opticalTime = uOpticalParams.w;
    float styleTone = uStyleParams.x;
    float styleColor = uStyleParams.y;
    float styleWarmth = uStyleParams.z;
    float styleFlags = uStyleParams.w;
    float portraitLight = uFocusConfig.w;
    float claheBoost = uEnhanceFlags.x;
    float sharpBoost = uEnhanceFlags.y;
    float focusPeaking = uEnhanceFlags.z;
    float zebraEnabled = uEnhanceFlags.w;

    vec2 shift = (vTexCoord - 0.5) * 0.0013;
    vec3 center = vec3(
        texture2D(uCameraTex, clamp(vTexCoord - shift, 0.001, 0.999)).r,
        texture2D(uCameraTex, vTexCoord).g,
        texture2D(uCameraTex, clamp(vTexCoord + shift, 0.001, 0.999)).b
    );
    vec3 nU = texture2D(uCameraTex, clamp(vTexCoord + vec2(0.0, -texel.y), 0.001, 0.999)).rgb;
    vec3 nD = texture2D(uCameraTex, clamp(vTexCoord + vec2(0.0,  texel.y), 0.001, 0.999)).rgb;
    vec3 nL = texture2D(uCameraTex, clamp(vTexCoord + vec2(-texel.x, 0.0), 0.001, 0.999)).rgb;
    vec3 nR = texture2D(uCameraTex, clamp(vTexCoord + vec2( texel.x, 0.0), 0.001, 0.999)).rgb;

    float effNr = clamp(denoiseStrength + lowLightGain * 0.26, 0.0, 1.0);
    vec3 yccC = rgbToYCbCr(center);
    vec3 yccAvg = (yccC + rgbToYCbCr(nU) + rgbToYCbCr(nD) + rgbToYCbCr(nL) + rgbToYCbCr(nR)) * 0.2;
    vec3 color = yCbCrToRgb(vec3(mix(yccC.x, yccAvg.x, effNr * 0.45), mix(yccC.yz, yccAvg.yz, effNr)));

    float coc = computeFocusCoc(vViewUv, yccC);

    // AMD FidelityFX CAS inside the focused zone (zero white-edge halo)
    float sharpAmt = clamp(sharpBoost + (fragZoom - 1.0) * 0.16 + claheBoost * 0.18, 0.22, 1.0);
    vec3 mn = min(color, min(min(nU, nD), min(nL, nR)));
    vec3 mx = max(color, max(max(nU, nD), max(nL, nR)));
    vec3 casAmp = sqrt(clamp(min(mn, vec3(1.0) - mx) / max(mx, vec3(0.001)), 0.0, 1.0));
    float casPeak = -1.0 / (8.0 - sharpAmt * 3.0);
    vec3 casW = casAmp * casPeak;
    vec3 casColor = clamp((color + casW * (nU + nD + nL + nR)) / max(vec3(0.05), vec3(1.0) + 4.0 * casW), 0.0, 1.0);
    color = mix(color, casColor, clamp(1.0 - coc, 0.0, 1.0));

    // 3-Tier Ping-Pong GPU FBO Separable Gaussian Bokeh Blend
    if (coc > 0.01) {
        vec3 blurred = (uTexelBlur.z > 0.5)
            ? texture2D(uBlurTex, vViewUv).rgb
            : sampleDiscBokeh9(vTexCoord, mix(4.0, 26.0, coc));
        float blendAmt = smoothstep(0.0, 0.92, clamp(coc, 0.0, 1.0));
        color = mix(color, blurred, blendAmt);
    }

    if (portraitLight > 0.01) {
        vec2 relP = (vViewUv - uFocusGeom.xy) / max(uFocusGeom.zw, vec2(0.10));
        float dP = length(relP);
        color *= (1.0 + (1.0 - smoothstep(0.35, 1.35, dP)) * 0.12 * portraitLight - smoothstep(0.85, 1.75, dP) * 0.20 * portraitLight);
    }

    if (lowLightGain > 0.02) {
        color = pow(clamp(color, 0.0001, 1.0), vec3(mix(1.0, 0.72, lowLightGain)));
    }

    color = clamp(vec3(
        dot(color, vec3(1.055, -0.042, -0.013)),
        dot(color, vec3(-0.024, 1.044, -0.020)),
        dot(color, vec3(-0.008, -0.052, 1.060))
    ), 0.0, 1.0);

    if (styleFlags > 0.5 && styleFlags < 1.5) {
        color = mix(vec3(0.06), vec3(0.94), pow(clamp(color, 0.0001, 1.0), vec3(0.82)));
        float y = luma(color);
        color = mix(vec3(y), color, 0.58);
    } else {
        float gamma = clamp(1.0 - styleTone * 0.48, 0.54, 1.65);
        vec3 sCurve = color * color * (3.0 - 2.0 * color);
        color = pow(clamp(mix(color, sCurve, clamp(-styleTone, 0.0, 0.52)), 0.0001, 1.0), vec3(gamma));
        color.r = clamp(color.r + styleWarmth * 0.08, 0.0, 1.0);
        color.b = clamp(color.b - styleWarmth * 0.08, 0.0, 1.0);
        vec3 yccOut = rgbToYCbCr(color);
        if (styleFlags > 1.5) {
            color = vec3(yccOut.x);
        } else {
            float skin = skinMask(yccOut);
            float baseSat = clamp(1.0 + styleColor * 0.72, 0.05, 1.95);
            color = clamp(mix(vec3(yccOut.x), color, mix(baseSat, mix(1.0, baseSat, 0.35), skin)), 0.0, 1.0);
        }
    }

    if (lowLightGain > 0.15) {
        float grainSeed = fract(sin(dot(vViewUv * (120.0 + opticalTime * 0.1), vec2(12.9898, 78.233))) * 43758.5453);
        color = clamp(color + (grainSeed - 0.5) * 0.020 * lowLightGain, 0.0, 1.0);
    }

    vec2 vigVec = vViewUv - 0.5;
    color *= clamp(1.0 - dot(vigVec, vigVec) * 0.22, 0.82, 1.0);

    if (focusPeaking > 0.5) {
        float g = abs(luma(nR) - luma(nL)) + abs(luma(nU) - luma(nD));
        color = mix(color, vec3(0.20, 0.98, 0.55), smoothstep(0.13, 0.30, g) * 0.88);
    }

    if (zebraEnabled > 0.5 && luma(color) >= 0.95) {
        float stripe = step(0.5, fract((gl_FragCoord.x + gl_FragCoord.y + opticalTime * 32.0) * 0.08));
        color = mix(color, vec3(1.0, 0.15, 0.12), stripe * 0.58);
    }

    gl_FragColor = vec4(color, 1.0);
}
"""

    const val PASSTHROUGH_VERTEX_ES2 = """#version 100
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
"""

    const val PASSTHROUGH_FRAGMENT_ES2 = """#version 100
#extension GL_OES_EGL_image_external : require
precision mediump float;
uniform samplerExternalOES uCameraTex;
varying vec2 vTexCoord;
void main() {
    gl_FragColor = vec4(texture2D(uCameraTex, vTexCoord).rgb, 1.0);
}
"""

    // ----- Dedicated Blur-Copy Shaders (EXACT varying parity + Specular Bokeh Orb Bloom) -----
    const val BLUR_COPY_VERTEX_ES3 = """#version 300 es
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

void main() {
    gl_Position = aPosition;
    vec2 baseUv = aTexCoord;
    if (uMirrorX > 0.5) {
        baseUv.x = 1.0 - baseUv.x;
    }
    if (uFlipY > 0.5) {
        baseUv.y = 1.0 - baseUv.y;
    }
    float totalScale = max(1.0, uShaderZoom) * max(1.0, uActionCrop);
    vec2 centered = ((baseUv - 0.5) * uAspectScale) / totalScale + 0.5 + uStabOffset;
    centered = clamp(centered, 0.001, 0.999);
    vec4 mapped = uStMatrix * vec4(centered, 0.0, 1.0);
    vTexCoord = mapped.xy;
}
"""

    const val BLUR_COPY_FRAGMENT_ES3 = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
uniform samplerExternalOES uCameraTex;
in vec2 vTexCoord;
out vec4 fragColor;
void main() {
    vec3 c = texture(uCameraTex, vTexCoord).rgb;
    float hi = max(0.0, dot(c, vec3(0.299, 0.587, 0.114)) - 0.72);
    c = min(c + c * hi * 0.65, vec3(1.0));
    fragColor = vec4(c, 1.0);
}
"""

    const val BLUR_COPY_VERTEX_ES2 = """#version 100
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

void main() {
    gl_Position = aPosition;
    vec2 baseUv = aTexCoord;
    if (uMirrorX > 0.5) {
        baseUv.x = 1.0 - baseUv.x;
    }
    if (uFlipY > 0.5) {
        baseUv.y = 1.0 - baseUv.y;
    }
    float totalScale = max(1.0, uShaderZoom) * max(1.0, uActionCrop);
    vec2 centered = ((baseUv - 0.5) * uAspectScale) / totalScale + 0.5 + uStabOffset;
    centered = clamp(centered, 0.001, 0.999);
    vec4 mapped = uStMatrix * vec4(centered, 0.0, 1.0);
    vTexCoord = mapped.xy;
}
"""

    const val BLUR_COPY_FRAGMENT_ES2 = """#version 100
#extension GL_OES_EGL_image_external : require
precision mediump float;
uniform samplerExternalOES uCameraTex;
varying vec2 vTexCoord;
void main() {
    vec3 c = texture2D(uCameraTex, vTexCoord).rgb;
    float hi = max(0.0, dot(c, vec3(0.299, 0.587, 0.114)) - 0.72);
    c = min(c + c * hi * 0.65, vec3(1.0));
    gl_FragColor = vec4(c, 1.0);
}
"""

    // ----- 3-Tier Ping-Pong Separable 11-Tap Gaussian Blur Shaders -----
    const val SEP_BLUR_VERTEX_ES3 = """#version 300 es
precision highp float;
in vec4 aPosition;
in vec2 aTexCoord;
out vec2 vUv;
void main() {
    gl_Position = aPosition;
    vUv = aTexCoord;
}
"""

    const val SEP_BLUR_FRAGMENT_ES3 = """#version 300 es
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
"""

    const val SEP_BLUR_VERTEX_ES2 = """#version 100
precision highp float;
attribute vec4 aPosition;
attribute vec2 aTexCoord;
varying vec2 vUv;
void main() {
    gl_Position = aPosition;
    vUv = aTexCoord;
}
"""

    const val SEP_BLUR_FRAGMENT_ES2 = """#version 100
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
"""
}
