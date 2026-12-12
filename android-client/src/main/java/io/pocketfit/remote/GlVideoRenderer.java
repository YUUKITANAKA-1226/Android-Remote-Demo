package io.pocketfit.remote;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.SystemClock;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Choreographer;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * OpenGL ES renderer for the video stream (Issue #35).
 *
 * <p>The decoder outputs to a {@link SurfaceTexture}; this renderer draws each frame to the
 * display {@link Surface} with a quality upscale. That is the "finish on the display side"
 * pillar: the host can stream 720p and this side enlarges it to 1080p with a sharper
 * filter than the hardware composer's plain scaling.</p>
 *
 * <p>Upscale modes (tuning {@code use_gl_render}): 0 = direct display (no GL),
 * 1 = Catmull-Rom bicubic, 2 = AMD FSR 1 (EASU + RCAS, two passes),
 * 3 = Snapdragon GSR 1 (single pass), 4 = frame interpolation. FSR 1 and
 * GSR 1 first render the OES texture into a correctly-oriented 2D texture
 * (copy pass, applies the SurfaceTexture transform), then run the upscaler
 * on that plain 2D texture, so the upscaler shaders never have to deal with
 * the OES transform or orientation.</p>
 *
 * <p>Frame interpolation (tuning {@code use_interpolation}, independent of
 * the upscale mode, so it can combine with FSR like DLSS super-resolution
 * + frame generation): the host streams 1080p/30fps and this side
 * generates intermediate frames for a 60fps-equivalent display. It keeps the
 * previous frame in a second 2D texture and blends prev/cur on a
 * Choreographer vsync loop, one frame interval behind the decoder (~33ms
 * at 30fps, inside the 100ms cap). The blend writes an interpolated frame
 * texture, and the upscale then reads that texture as its source, so FSR
 * + interpolation is 720p/30fps in, interpolated 720p/60fps, upscaled to
 * the 1080p display. Scene cuts / text advances are detected by a
 * downsampled frame difference and suppress the blend (no ghosting).
 * The blend is a simple cross-fade, not motion-compensated interpolation:
 * it smooths slow motion and static scenes and ghosts on fast motion, so
 * it is a per-content choice, not a default. Combining it with FSR adds
 * almost no latency beyond the interpolation delay itself (~33ms); the
 * FSR passes are only ~1-3ms.</p>
 */
final class GlVideoRenderer {
    private static final String TAG = "PocketFitGL";

    static final int MODE_DIRECT = 0;
    static final int MODE_BICUBIC = 1;
    static final int MODE_FSR1 = 2;
    static final int MODE_SGSR1 = 3;
    // Frame interpolation is not a mode; it is an independent boolean
    // (tuning use_interpolation) that combines with any upscale mode.

    // Vertex shader for OES textures (bicubic + copy pass): applies the
    // SurfaceTexture transform matrix to the texture coordinate.
    private static final String VERTEX_OES =
            "attribute vec4 aPosition;\n"
            + "attribute vec2 aTexCoord;\n"
            + "uniform mat4 uTexMatrix;\n"
            + "varying highp vec2 vTexCoord;\n"
            + "void main() {\n"
            + "  gl_Position = aPosition;\n"
            + "  vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;\n"
            + "}\n";

    // Vertex shader for plain 2D textures (EASU / RCAS / SGSR passes).
    private static final String VERTEX_2D =
            "attribute vec4 aPosition;\n"
            + "attribute vec2 aTexCoord;\n"
            + "varying highp vec2 vTexCoord;\n"
            + "void main() {\n"
            + "  gl_Position = aPosition;\n"
            + "  vTexCoord = aTexCoord;\n"
            + "}\n";

    // Copy pass: OES texture -> correctly-oriented 2D texture (no scaling).
    private static final String FRAG_COPY =
            "#extension GL_OES_EGL_image_external : require\n"
            + "precision highp float;\n"
            + "uniform samplerExternalOES uTexture;\n"
            + "varying highp vec2 vTexCoord;\n"
            + "void main() {\n"
            + "  gl_FragColor = texture2D(uTexture, vTexCoord);\n"
            + "}\n";

    // Catmull-Rom bicubic upscale of an external OES texture. Sharper than the
    // hardware composer's bilinear scaling, which matters when the host streams 720p
    // and this side enlarges it to 1080p.
    // NOTE: highp is required, not mediump. The texel coordinate math divides
    // by uTexelSize (1/1280), producing values up to 1280; mediump (fp16)
    // quantizes those to whole integers, which collapses the interpolation
    // into nearest-neighbour sampling and makes text unreadable.
    private static final String FRAG_BICUBIC =
            "#extension GL_OES_EGL_image_external : require\n"
            + "precision highp float;\n"
            + "uniform samplerExternalOES uTexture;\n"
            + "uniform vec2 uTexelSize;\n"
            + "varying highp vec2 vTexCoord;\n"
            + "vec4 cubic(float x) {\n"
            + "  float x2 = x * x;\n"
            + "  float x3 = x2 * x;\n"
            + "  return vec4(-0.5 * x + x2 - 0.5 * x3,\n"
            + "              1.0 - 2.5 * x2 + 1.5 * x3,\n"
            + "              0.5 * x + 2.0 * x2 - 1.5 * x3,\n"
            + "              -0.5 * x2 + 0.5 * x3);\n"
            + "}\n"
            + "void main() {\n"
            + "  vec2 coord = vTexCoord / uTexelSize - 0.5;\n"
            + "  vec2 f = fract(coord);\n"
            + "  coord -= f;\n"
            + "  vec4 wx = cubic(f.x);\n"
            + "  vec4 wy = cubic(f.y);\n"
            + "  vec4 sum = vec4(0.0);\n"
            + "  for (int j = 0; j < 4; j++) {\n"
            + "    vec4 col = vec4(0.0);\n"
            + "    for (int i = 0; i < 4; i++) {\n"
            + "      vec2 tap = (coord + vec2(float(i - 1), float(j - 1))) * uTexelSize;\n"
            + "      col += texture2D(uTexture, tap) * wx[i];\n"
            + "    }\n"
            + "    sum += col * wy[j];\n"
            + "  }\n"
            + "  gl_FragColor = sum;\n"
            + "}\n";

    // AMD FSR 1 EASU (Edge-Adaptive Spatial Upsampling), pass 1 of 2.
    // Ported from AMD's reference (GPUOpen-Effects/FidelityFX-FSR ffx_fsr1.h,
    // FsrEasuF) via the Winlator GLSL port, adapted to GLSL ES 2.0:
    // texelFetch -> texture2D at texel centers (NEAREST filtering), ivec2 ->
    // vec2, #version 300 es / out vec4 -> ES 2.0 gl_FragColor. The input is a
    // plain 2D texture (the copy pass already applied the OES transform).
    // The gather emulation preserves Winlator's component order together with
    // the tap indices below; do not "fix" one without the other.
    private static final String FRAG_EASU =
            "precision highp float;\n"
            + "uniform sampler2D uTexture;\n"
            + "uniform vec2 uResolution;\n"
            + "uniform vec2 uSrcResolution;\n"
            + "#define AF1 float\n"
            + "#define AF2 vec2\n"
            + "#define AF3 vec3\n"
            + "#define AF4 vec4\n"
            + "#define AP1 bool\n"
            + "#define AF1_(a) float(a)\n"
            + "#define AF2_(a) vec2(AF1_(a))\n"
            + "#define AF3_(a) vec3(AF1_(a))\n"
            + "#define AF4_(a) vec4(AF1_(a))\n"
            + "float ARcpF1(float x) { return 1.0 / x; }\n"
            + "float APrxLoRcpF1(float x) { return 1.0 / x; }\n"
            + "float APrxLoRsqF1(float x) { return inversesqrt(x); }\n"
            + "float ASatF1(float x) { return clamp(x, 0.0, 1.0); }\n"
            + "vec3 AMin3F3(vec3 a, vec3 b, vec3 c) { return min(a, min(b, c)); }\n"
            + "vec3 AMax3F3(vec3 a, vec3 b, vec3 c) { return max(a, max(b, c)); }\n"
            + "vec4 FsrEasuRF(vec2 coord) {\n"
            + "  vec2 sz = uSrcResolution - vec2(1.0);\n"
            + "  vec2 f = coord * uSrcResolution - vec2(0.5);\n"
            + "  vec2 i0 = floor(f);\n"
            + "  vec2 i1 = i0 + vec2(1.0);\n"
            + "  return vec4(texture2D(uTexture, (clamp(vec2(i0.x, i1.y), vec2(0.0), sz) + vec2(0.5)) / uSrcResolution).r,\n"
            + "              texture2D(uTexture, (clamp(vec2(i1.x, i1.y), vec2(0.0), sz) + vec2(0.5)) / uSrcResolution).r,\n"
            + "              texture2D(uTexture, (clamp(vec2(i1.x, i0.y), vec2(0.0), sz) + vec2(0.5)) / uSrcResolution).r,\n"
            + "              texture2D(uTexture, (clamp(vec2(i0.x, i0.y), vec2(0.0), sz) + vec2(0.5)) / uSrcResolution).r);\n"
            + "}\n"
            + "vec4 FsrEasuGF(vec2 coord) {\n"
            + "  vec2 sz = uSrcResolution - vec2(1.0);\n"
            + "  vec2 f = coord * uSrcResolution - vec2(0.5);\n"
            + "  vec2 i0 = floor(f);\n"
            + "  vec2 i1 = i0 + vec2(1.0);\n"
            + "  return vec4(texture2D(uTexture, (clamp(vec2(i0.x, i1.y), vec2(0.0), sz) + vec2(0.5)) / uSrcResolution).g,\n"
            + "              texture2D(uTexture, (clamp(vec2(i1.x, i1.y), vec2(0.0), sz) + vec2(0.5)) / uSrcResolution).g,\n"
            + "              texture2D(uTexture, (clamp(vec2(i1.x, i0.y), vec2(0.0), sz) + vec2(0.5)) / uSrcResolution).g,\n"
            + "              texture2D(uTexture, (clamp(vec2(i0.x, i0.y), vec2(0.0), sz) + vec2(0.5)) / uSrcResolution).g);\n"
            + "}\n"
            + "vec4 FsrEasuBF(vec2 coord) {\n"
            + "  vec2 sz = uSrcResolution - vec2(1.0);\n"
            + "  vec2 f = coord * uSrcResolution - vec2(0.5);\n"
            + "  vec2 i0 = floor(f);\n"
            + "  vec2 i1 = i0 + vec2(1.0);\n"
            + "  return vec4(texture2D(uTexture, (clamp(vec2(i0.x, i1.y), vec2(0.0), sz) + vec2(0.5)) / uSrcResolution).b,\n"
            + "              texture2D(uTexture, (clamp(vec2(i1.x, i1.y), vec2(0.0), sz) + vec2(0.5)) / uSrcResolution).b,\n"
            + "              texture2D(uTexture, (clamp(vec2(i1.x, i0.y), vec2(0.0), sz) + vec2(0.5)) / uSrcResolution).b,\n"
            + "              texture2D(uTexture, (clamp(vec2(i0.x, i0.y), vec2(0.0), sz) + vec2(0.5)) / uSrcResolution).b);\n"
            + "}\n"
            + "void FsrEasuTapF(inout AF3 aC, inout AF1 aW, AF2 off, AF2 dir, AF2 len, AF1 lob, AF1 clp, AF3 c) {\n"
            + "  AF2 v;\n"
            + "  v.x = (off.x * dir.x) + (off.y * dir.y);\n"
            + "  v.y = (off.x * (-dir.y)) + (off.y * dir.x);\n"
            + "  v *= len;\n"
            + "  AF1 d2 = v.x * v.x + v.y * v.y;\n"
            + "  d2 = min(d2, clp);\n"
            + "  AF1 wB = AF1_(2.0 / 5.0) * d2 + AF1_(-1.0);\n"
            + "  AF1 wA = lob * d2 + AF1_(-1.0);\n"
            + "  wB *= wB;\n"
            + "  wA *= wA;\n"
            + "  wB = AF1_(25.0 / 16.0) * wB + AF1_(-(25.0 / 16.0 - 1.0));\n"
            + "  AF1 w = wB * wA;\n"
            + "  aC += c * w;\n"
            + "  aW += w;\n"
            + "}\n"
            + "void FsrEasuSetF(inout AF2 dir, inout AF1 len, AF2 pp, AP1 biS, AP1 biT, AP1 biU, AP1 biV, AF1 lA, AF1 lB, AF1 lC, AF1 lD, AF1 lE) {\n"
            + "  AF1 w = AF1_(0.0);\n"
            + "  if (biS) w = (AF1_(1.0) - pp.x) * (AF1_(1.0) - pp.y);\n"
            + "  if (biT) w = pp.x * (AF1_(1.0) - pp.y);\n"
            + "  if (biU) w = (AF1_(1.0) - pp.x) * pp.y;\n"
            + "  if (biV) w = pp.x * pp.y;\n"
            + "  AF1 dc = lD - lC;\n"
            + "  AF1 cb = lC - lB;\n"
            + "  AF1 lenX = max(abs(dc), abs(cb));\n"
            + "  lenX = APrxLoRcpF1(lenX);\n"
            + "  AF1 dirX = lD - lB;\n"
            + "  dir.x += dirX * w;\n"
            + "  lenX = ASatF1(abs(dirX) * lenX);\n"
            + "  lenX *= lenX;\n"
            + "  len += lenX * w;\n"
            + "  AF1 ec = lE - lC;\n"
            + "  AF1 ca = lC - lA;\n"
            + "  AF1 lenY = max(abs(ec), abs(ca));\n"
            + "  lenY = APrxLoRcpF1(lenY);\n"
            + "  AF1 dirY = lE - lA;\n"
            + "  dir.y += dirY * w;\n"
            + "  lenY = ASatF1(abs(dirY) * lenY);\n"
            + "  lenY *= lenY;\n"
            + "  len += lenY * w;\n"
            + "}\n"
            + "void FsrEasuF(out AF3 pix, AF2 ip, AF4 con0, AF4 con1, AF4 con2, AF4 con3) {\n"
            + "  AF2 pp = ip * con0.xy + con0.zw;\n"
            + "  AF2 fp = floor(pp);\n"
            + "  pp -= fp;\n"
            + "  AF2 p0 = fp * con1.xy + con1.zw;\n"
            + "  AF2 p1 = p0 + con2.xy;\n"
            + "  AF2 p2 = p0 + con2.zw;\n"
            + "  AF2 p3 = p0 + con3.xy;\n"
            + "  AF4 bczzR = FsrEasuRF(p0);\n"
            + "  AF4 bczzG = FsrEasuGF(p0);\n"
            + "  AF4 bczzB = FsrEasuBF(p0);\n"
            + "  AF4 ijfeR = FsrEasuRF(p1);\n"
            + "  AF4 ijfeG = FsrEasuGF(p1);\n"
            + "  AF4 ijfeB = FsrEasuBF(p1);\n"
            + "  AF4 klhgR = FsrEasuRF(p2);\n"
            + "  AF4 klhgG = FsrEasuGF(p2);\n"
            + "  AF4 klhgB = FsrEasuBF(p2);\n"
            + "  AF4 zzonR = FsrEasuRF(p3);\n"
            + "  AF4 zzonG = FsrEasuGF(p3);\n"
            + "  AF4 zzonB = FsrEasuBF(p3);\n"
            + "  AF4 bczzL = bczzB * AF4_(0.5) + (bczzR * AF4_(0.5) + bczzG);\n"
            + "  AF4 ijfeL = ijfeB * AF4_(0.5) + (ijfeR * AF4_(0.5) + ijfeG);\n"
            + "  AF4 klhgL = klhgB * AF4_(0.5) + (klhgR * AF4_(0.5) + klhgG);\n"
            + "  AF4 zzonL = zzonB * AF4_(0.5) + (zzonR * AF4_(0.5) + zzonG);\n"
            + "  AF1 bL = bczzL.x; AF1 cL = bczzL.y;\n"
            + "  AF1 iL = ijfeL.x; AF1 jL = ijfeL.y; AF1 fL = ijfeL.z; AF1 eL = ijfeL.w;\n"
            + "  AF1 kL = klhgL.x; AF1 lL = klhgL.y; AF1 hL = klhgL.z; AF1 gL = klhgL.w;\n"
            + "  AF1 oL = zzonL.z; AF1 nL = zzonL.w;\n"
            + "  AF2 dir = AF2_(0.0);\n"
            + "  AF1 len = AF1_(0.0);\n"
            + "  FsrEasuSetF(dir, len, pp, true, false, false, false, bL, eL, fL, gL, jL);\n"
            + "  FsrEasuSetF(dir, len, pp, false, true, false, false, cL, fL, gL, hL, kL);\n"
            + "  FsrEasuSetF(dir, len, pp, false, false, true, false, fL, iL, jL, kL, nL);\n"
            + "  FsrEasuSetF(dir, len, pp, false, false, false, true, gL, jL, kL, lL, oL);\n"
            + "  AF2 dir2 = dir * dir;\n"
            + "  AF1 dirR = dir2.x + dir2.y;\n"
            + "  AP1 zro = dirR < AF1_(1.0 / 32768.0);\n"
            + "  dirR = APrxLoRsqF1(dirR);\n"
            + "  dirR = zro ? AF1_(1.0) : dirR;\n"
            + "  dir.x = zro ? AF1_(1.0) : dir.x;\n"
            + "  dir *= AF2_(dirR);\n"
            + "  len = len * AF1_(0.5);\n"
            + "  len *= len;\n"
            + "  AF1 stretch = (dir.x * dir.x + dir.y * dir.y) * APrxLoRcpF1(max(abs(dir.x), abs(dir.y)));\n"
            + "  AF2 len2 = AF2(AF1_(1.0) + (stretch - AF1_(1.0)) * len, AF1_(1.0) + AF1_(-0.5) * len);\n"
            + "  AF1 lob = AF1_(0.5) + AF1_((1.0 / 4.0 - 0.04) - 0.5) * len;\n"
            + "  AF1 clp = APrxLoRcpF1(lob);\n"
            + "  AF3 min4 = min(AMin3F3(AF3(ijfeR.z, ijfeG.z, ijfeB.z), AF3(klhgR.w, klhgG.w, klhgB.w), AF3(ijfeR.y, ijfeG.y, ijfeB.y)), AF3(klhgR.x, klhgG.x, klhgB.x));\n"
            + "  AF3 max4 = max(AMax3F3(AF3(ijfeR.z, ijfeG.z, ijfeB.z), AF3(klhgR.w, klhgG.w, klhgB.w), AF3(ijfeR.y, ijfeG.y, ijfeB.y)), AF3(klhgR.x, klhgG.x, klhgB.x));\n"
            + "  AF3 aC = AF3_(0.0);\n"
            + "  AF1 aW = AF1_(0.0);\n"
            + "  FsrEasuTapF(aC, aW, AF2(0.0, -1.0) - pp, dir, len2, lob, clp, AF3(bczzR.x, bczzG.x, bczzB.x));\n"
            + "  FsrEasuTapF(aC, aW, AF2(1.0, -1.0) - pp, dir, len2, lob, clp, AF3(bczzR.y, bczzG.y, bczzB.y));\n"
            + "  FsrEasuTapF(aC, aW, AF2(-1.0, 1.0) - pp, dir, len2, lob, clp, AF3(ijfeR.x, ijfeG.x, ijfeB.x));\n"
            + "  FsrEasuTapF(aC, aW, AF2(0.0, 1.0) - pp, dir, len2, lob, clp, AF3(ijfeR.y, ijfeG.y, ijfeB.y));\n"
            + "  FsrEasuTapF(aC, aW, AF2(0.0, 0.0) - pp, dir, len2, lob, clp, AF3(ijfeR.z, ijfeG.z, ijfeB.z));\n"
            + "  FsrEasuTapF(aC, aW, AF2(-1.0, 0.0) - pp, dir, len2, lob, clp, AF3(ijfeR.w, ijfeG.w, ijfeB.w));\n"
            + "  FsrEasuTapF(aC, aW, AF2(1.0, 1.0) - pp, dir, len2, lob, clp, AF3(klhgR.x, klhgG.x, klhgB.x));\n"
            + "  FsrEasuTapF(aC, aW, AF2(2.0, 1.0) - pp, dir, len2, lob, clp, AF3(klhgR.y, klhgG.y, klhgB.y));\n"
            + "  FsrEasuTapF(aC, aW, AF2(2.0, 0.0) - pp, dir, len2, lob, clp, AF3(klhgR.z, klhgG.z, klhgB.z));\n"
            + "  FsrEasuTapF(aC, aW, AF2(1.0, 0.0) - pp, dir, len2, lob, clp, AF3(klhgR.w, klhgG.w, klhgB.w));\n"
            + "  FsrEasuTapF(aC, aW, AF2(1.0, 2.0) - pp, dir, len2, lob, clp, AF3(zzonR.z, zzonG.z, zzonB.z));\n"
            + "  FsrEasuTapF(aC, aW, AF2(0.0, 2.0) - pp, dir, len2, lob, clp, AF3(zzonR.w, zzonG.w, zzonB.w));\n"
            + "  pix = min(max4, max(min4, aC * AF3_(ARcpF1(aW))));\n"
            + "}\n"
            + "void main() {\n"
            + "  vec2 src = uSrcResolution;\n"
            + "  vec2 outp = uResolution;\n"
            + "  vec4 con0 = vec4(src.x / outp.x, src.y / outp.y, 0.5 * src.x / outp.x - 0.5, 0.5 * src.y / outp.y - 0.5);\n"
            + "  vec4 con1 = vec4(1.0 / src.x, 1.0 / src.y, 1.0 / src.x, -1.0 / src.y);\n"
            + "  vec4 con2 = vec4(-1.0 / src.x, 2.0 / src.y, 1.0 / src.x, 2.0 / src.y);\n"
            + "  vec4 con3 = vec4(0.0, 4.0 / src.y, 0.0, 0.0);\n"
            + "  vec2 ip = floor(gl_FragCoord.xy);\n"
            + "  vec3 c;\n"
            + "  FsrEasuF(c, ip, con0, con1, con2, con3);\n"
            + "  gl_FragColor = vec4(c, 1.0);\n"
            + "}\n";

    // AMD FSR 1 RCAS (Robust Contrast-Adaptive Sharpening), pass 2 of 2.
    // Ported from AMD's reference (FsrRcasF) via the Winlator GLSL port,
    // adapted to GLSL ES 2.0 (texelFetch/textureSize -> texture2D + uniform
    // size, ivec2 -> vec2). Input is the EASU output at display resolution.
    // Sharpness 0.75 matches the reference default (0.25 stops).
    private static final String FRAG_RCAS =
            "precision highp float;\n"
            + "uniform sampler2D uTexture;\n"
            + "uniform vec2 uResolution;\n"
            + "uniform float uSharpness;\n"
            + "#define AF1 float\n"
            + "#define AF2 vec2\n"
            + "#define AF3 vec3\n"
            + "#define AF1_(a) float(a)\n"
            + "float ARcpF1(float x) { return 1.0 / x; }\n"
            + "float APrxMedRcpF1(float x) { return 1.0 / x; }\n"
            + "float ASatF1(float x) { return clamp(x, 0.0, 1.0); }\n"
            + "float AMin3F1(float a, float b, float c) { return min(a, min(b, c)); }\n"
            + "float AMax3F1(float a, float b, float c) { return max(a, max(b, c)); }\n"
            + "#define FSR_RCAS_LIMIT (0.25 - (1.0 / 16.0))\n"
            + "vec4 FsrRcasLoadF(vec2 p) {\n"
            + "  vec2 c = clamp(p, vec2(0.0), uResolution - vec2(1.0));\n"
            + "  return texture2D(uTexture, (c + vec2(0.5)) / uResolution);\n"
            + "}\n"
            + "void FsrRcasF(out AF1 pixR, out AF1 pixG, out AF1 pixB, AF2 ip, float rcasScale) {\n"
            + "  vec2 sp = ip;\n"
            + "  AF3 b = FsrRcasLoadF(sp + vec2(0.0, -1.0)).rgb;\n"
            + "  AF3 d = FsrRcasLoadF(sp + vec2(-1.0, 0.0)).rgb;\n"
            + "  AF3 e = FsrRcasLoadF(sp).rgb;\n"
            + "  AF3 f = FsrRcasLoadF(sp + vec2(1.0, 0.0)).rgb;\n"
            + "  AF3 h = FsrRcasLoadF(sp + vec2(0.0, 1.0)).rgb;\n"
            + "  AF1 bR = b.r; AF1 bG = b.g; AF1 bB = b.b;\n"
            + "  AF1 dR = d.r; AF1 dG = d.g; AF1 dB = d.b;\n"
            + "  AF1 eR = e.r; AF1 eG = e.g; AF1 eB = e.b;\n"
            + "  AF1 fR = f.r; AF1 fG = f.g; AF1 fB = f.b;\n"
            + "  AF1 hR = h.r; AF1 hG = h.g; AF1 hB = h.b;\n"
            + "  AF1 bL = bB * AF1_(0.5) + (bR * AF1_(0.5) + bG);\n"
            + "  AF1 dL = dB * AF1_(0.5) + (dR * AF1_(0.5) + dG);\n"
            + "  AF1 eL = eB * AF1_(0.5) + (eR * AF1_(0.5) + eG);\n"
            + "  AF1 fL = fB * AF1_(0.5) + (fR * AF1_(0.5) + fG);\n"
            + "  AF1 hL = hB * AF1_(0.5) + (hR * AF1_(0.5) + hG);\n"
            + "  AF1 nz = AF1_(0.25) * bL + AF1_(0.25) * dL + AF1_(0.25) * fL + AF1_(0.25) * hL - eL;\n"
            + "  nz = ASatF1(abs(nz) * APrxMedRcpF1(AMax3F1(AMax3F1(bL, dL, eL), fL, hL) - AMin3F1(AMin3F1(bL, dL, eL), fL, hL)));\n"
            + "  nz = AF1_(-0.5) * nz + AF1_(1.0);\n"
            + "  AF1 mn4R = min(AMin3F1(bR, dR, fR), hR);\n"
            + "  AF1 mn4G = min(AMin3F1(bG, dG, fG), hG);\n"
            + "  AF1 mn4B = min(AMin3F1(bB, dB, fB), hB);\n"
            + "  AF1 mx4R = max(AMax3F1(bR, dR, fR), hR);\n"
            + "  AF1 mx4G = max(AMax3F1(bG, dG, fG), hG);\n"
            + "  AF1 mx4B = max(AMax3F1(bB, dB, fB), hB);\n"
            + "  AF2 peakC = AF2(1.0, -1.0 * 4.0);\n"
            + "  AF1 hitMinR = min(mn4R, eR) * ARcpF1(AF1_(4.0) * mx4R);\n"
            + "  AF1 hitMinG = min(mn4G, eG) * ARcpF1(AF1_(4.0) * mx4G);\n"
            + "  AF1 hitMinB = min(mn4B, eB) * ARcpF1(AF1_(4.0) * mx4B);\n"
            + "  AF1 hitMaxR = (peakC.x - max(mx4R, eR)) * ARcpF1(AF1_(4.0) * mn4R + peakC.y);\n"
            + "  AF1 hitMaxG = (peakC.x - max(mx4G, eG)) * ARcpF1(AF1_(4.0) * mn4G + peakC.y);\n"
            + "  AF1 hitMaxB = (peakC.x - max(mx4B, eB)) * ARcpF1(AF1_(4.0) * mn4B + peakC.y);\n"
            + "  AF1 lobeR = max(-hitMinR, hitMaxR);\n"
            + "  AF1 lobeG = max(-hitMinG, hitMaxG);\n"
            + "  AF1 lobeB = max(-hitMinB, hitMaxB);\n"
            + "  AF1 lobe = max(AF1_(-FSR_RCAS_LIMIT), min(AMax3F1(lobeR, lobeG, lobeB), AF1_(0.0))) * rcasScale;\n"
            + "  AF1 rcpL = APrxMedRcpF1(AF1_(4.0) * lobe + AF1_(1.0));\n"
            + "  pixR = (lobe * bR + lobe * dR + lobe * hR + lobe * fR + eR) * rcpL;\n"
            + "  pixG = (lobe * bG + lobe * dG + lobe * hG + lobe * fG + eG) * rcpL;\n"
            + "  pixB = (lobe * bB + lobe * dB + lobe * hB + lobe * fB + eB) * rcpL;\n"
            + "}\n"
            + "void main() {\n"
            + "  float stops = clamp(1.0 - uSharpness, 0.0, 2.0);\n"
            + "  float rcasScale = exp2(-stops);\n"
            + "  vec2 ip = floor(gl_FragCoord.xy);\n"
            + "  vec3 c;\n"
            + "  FsrRcasF(c.r, c.g, c.b, ip, rcasScale);\n"
            + "  gl_FragColor = vec4(c, 1.0);\n"
            + "}\n";

    // Snapdragon GSR 1 (single pass: edge-aware upscale + sharpening).
    // Ported from Qualcomm's official mobile shader
    // (SnapdragonGameStudios/snapdragon-gsr, sgsr/v1/include/glsl/
    // sgsr1_shader_mobile_edge_direction.frag, BSD-3-Clause) with edge
    // direction enabled, adapted to GLSL ES 2.0: textureGather ->
    // texture2D emulation (green channel, GL gather order), textureLod ->
    // texture2D, #version 300 es / layout / out vec4 -> ES 2.0.
    // OperationMode 1 (RGBA): the green channel drives edge detection and
    // the same delta is applied to all three channels.
    private static final String FRAG_SGSR =
            "precision highp float;\n"
            + "uniform sampler2D uTexture;\n"
            + "uniform vec4 uViewportInfo;\n"
            + "varying highp vec2 vTexCoord;\n"
            + "float fastLanczos2(float x) {\n"
            + "  float wA = x - 4.0;\n"
            + "  float wB = x * wA - wA;\n"
            + "  wA *= wA;\n"
            + "  return wB * wA;\n"
            + "}\n"
            + "vec2 weightY(float dx, float dy, float c, vec3 data) {\n"
            + "  float std = data.x;\n"
            + "  vec2 dir = data.yz;\n"
            + "  float edgeDis = (dx * dir.y) + (dy * dir.x);\n"
            + "  float x = ((dx * dx) + (dy * dy)) + ((edgeDis * edgeDis) * ((clamp((c * c) * std, 0.0, 1.0) * 0.7) - 1.0));\n"
            + "  float w = fastLanczos2(x);\n"
            + "  return vec2(w, w * c);\n"
            + "}\n"
            + "vec2 edgeDirection(vec4 left, vec4 right) {\n"
            + "  float rxLz = right.x - left.z;\n"
            + "  float rwLy = right.w - left.y;\n"
            + "  vec2 delta;\n"
            + "  delta.x = rxLz + rwLy;\n"
            + "  delta.y = rxLz - rwLy;\n"
            + "  float lengthInv = inversesqrt(delta.x * delta.x + 3.075740e-05 + delta.y * delta.y);\n"
            + "  return delta * lengthInv;\n"
            + "}\n"
            + "vec4 gatherG(vec2 coord) {\n"
            + "  vec2 inSize = uViewportInfo.zw;\n"
            + "  vec2 f = coord * inSize - vec2(0.5);\n"
            + "  vec2 i0 = floor(f);\n"
            + "  vec2 sz = inSize - vec2(1.0);\n"
            + "  return vec4(texture2D(uTexture, (clamp(i0, vec2(0.0), sz) + vec2(0.5)) / inSize).g,\n"
            + "              texture2D(uTexture, (clamp(i0 + vec2(1.0, 0.0), vec2(0.0), sz) + vec2(0.5)) / inSize).g,\n"
            + "              texture2D(uTexture, (clamp(i0 + vec2(0.0, 1.0), vec2(0.0), sz) + vec2(0.5)) / inSize).g,\n"
            + "              texture2D(uTexture, (clamp(i0 + vec2(1.0, 1.0), vec2(0.0), sz) + vec2(0.5)) / inSize).g);\n"
            + "}\n"
            + "void main() {\n"
            + "  vec4 color = vec4(texture2D(uTexture, vTexCoord).rgb, 1.0);\n"
            + "  vec2 imgCoord = vTexCoord * uViewportInfo.zw + vec2(-0.5, 0.5);\n"
            + "  vec2 imgCoordPixel = floor(imgCoord);\n"
            + "  vec2 coord = imgCoordPixel * uViewportInfo.xy;\n"
            + "  vec2 pl = imgCoord - imgCoordPixel;\n"
            + "  vec4 left = gatherG(coord);\n"
            + "  float edgeVote = abs(left.z - left.y) + abs(color.g - left.y) + abs(color.g - left.z);\n"
            + "  if (edgeVote > 8.0 / 255.0) {\n"
            + "    coord.x += uViewportInfo.x;\n"
            + "    vec4 right = gatherG(coord + vec2(uViewportInfo.x, 0.0));\n"
            + "    vec4 upDown;\n"
            + "    upDown.xy = gatherG(coord + vec2(0.0, -uViewportInfo.y)).wz;\n"
            + "    upDown.zw = gatherG(coord + vec2(0.0, uViewportInfo.y)).yx;\n"
            + "    float mean = (left.y + left.z + right.x + right.w) * 0.25;\n"
            + "    left -= vec4(mean);\n"
            + "    right -= vec4(mean);\n"
            + "    upDown -= vec4(mean);\n"
            + "    color.w = color.g - mean;\n"
            + "    float sum = abs(left.x) + abs(left.y) + abs(left.z) + abs(left.w)\n"
            + "              + abs(right.x) + abs(right.y) + abs(right.z) + abs(right.w)\n"
            + "              + abs(upDown.x) + abs(upDown.y) + abs(upDown.z) + abs(upDown.w);\n"
            + "    float sumMean = 1.014185e+01 / sum;\n"
            + "    float std = sumMean * sumMean;\n"
            + "    vec3 data = vec3(std, edgeDirection(left, right));\n"
            + "    vec2 aWY = weightY(pl.x, pl.y + 1.0, upDown.x, data);\n"
            + "    aWY += weightY(pl.x - 1.0, pl.y + 1.0, upDown.y, data);\n"
            + "    aWY += weightY(pl.x - 1.0, pl.y - 2.0, upDown.z, data);\n"
            + "    aWY += weightY(pl.x, pl.y - 2.0, upDown.w, data);\n"
            + "    aWY += weightY(pl.x + 1.0, pl.y - 1.0, left.x, data);\n"
            + "    aWY += weightY(pl.x, pl.y - 1.0, left.y, data);\n"
            + "    aWY += weightY(pl.x, pl.y, left.z, data);\n"
            + "    aWY += weightY(pl.x + 1.0, pl.y, left.w, data);\n"
            + "    aWY += weightY(pl.x - 1.0, pl.y - 1.0, right.x, data);\n"
            + "    aWY += weightY(pl.x - 2.0, pl.y - 1.0, right.y, data);\n"
            + "    aWY += weightY(pl.x - 2.0, pl.y, right.z, data);\n"
            + "    aWY += weightY(pl.x - 1.0, pl.y, right.w, data);\n"
            + "    float finalY = aWY.y / aWY.x;\n"
            + "    float maxY = max(max(left.y, left.z), max(right.x, right.w));\n"
            + "    float minY = min(min(left.y, left.z), min(right.x, right.w));\n"
            + "    float deltaY = clamp(2.0 * finalY, minY, maxY) - color.w;\n"
            + "    deltaY = clamp(deltaY, -23.0 / 255.0, 23.0 / 255.0);\n"
            + "    color.x = clamp(color.x + deltaY, 0.0, 1.0);\n"
            + "    color.y = clamp(color.y + deltaY, 0.0, 1.0);\n"
            + "    color.z = clamp(color.z + deltaY, 0.0, 1.0);\n"
            + "  }\n"
            + "  color.w = 1.0;\n"
            + "  gl_FragColor = color;\n"
            + "}\n";

    // Frame interpolation (Issue #35): 1080p/30fps in, 60fps-equivalent out.
    // Blend (cross-fade) between the previous and current frame. This is a
    // simple temporal blend, not motion-compensated interpolation: it smooths
    // slow motion and static scenes, and ghosts on fast motion, which is why
    // scene cuts / text advances suppress the blend (see sceneCut).
    // Copy 2D texture -> 2D texture (cur -> prev).
    private static final String FRAG_COPY_2D =
            "precision highp float;\n"
            + "uniform sampler2D uTexture;\n"
            + "varying highp vec2 vTexCoord;\n"
            + "void main() {\n"
            + "  gl_FragColor = texture2D(uTexture, vTexCoord);\n"
            + "}\n";

    // Blend prev and cur 2D textures: mix(prev, cur, uBlend).
    private static final String FRAG_BLEND =
            "precision highp float;\n"
            + "uniform sampler2D uPrev;\n"
            + "uniform sampler2D uCur;\n"
            + "uniform float uBlend;\n"
            + "varying highp vec2 vTexCoord;\n"
            + "void main() {\n"
            + "  vec3 p = texture2D(uPrev, vTexCoord).rgb;\n"
            + "  vec3 c = texture2D(uCur, vTexCoord).rgb;\n"
            + "  gl_FragColor = vec4(mix(p, c, uBlend), 1.0);\n"
            + "}\n";

    // Absolute per-pixel difference between prev and cur, for scene-cut
    // detection. Rendered to a tiny FBO and read back; a large mean means
    // the two frames are unrelated (cut / text advance) and blending would
    // ghost, so the blend is suppressed for that pair.
    private static final String FRAG_DIFF =
            "precision highp float;\n"
            + "uniform sampler2D uPrev;\n"
            + "uniform sampler2D uCur;\n"
            + "varying highp vec2 vTexCoord;\n"
            + "void main() {\n"
            + "  vec3 p = texture2D(uPrev, vTexCoord).rgb;\n"
            + "  vec3 c = texture2D(uCur, vTexCoord).rgb;\n"
            + "  vec3 d = abs(c - p);\n"
            + "  gl_FragColor = vec4(d, 1.0);\n"
            + "}\n";

    // Catmull-Rom bicubic for a plain 2D texture (same math as FRAG_BICUBIC,
    // but a sampler2D with plain texcoords, no OES transform). Used when
    // interpolation is on: the bicubic then reads the blended frame.
    private static final String FRAG_BICUBIC_2D =
            "precision highp float;\n"
            + "uniform sampler2D uTexture;\n"
            + "uniform vec2 uTexelSize;\n"
            + "varying highp vec2 vTexCoord;\n"
            + "vec4 cubic(float x) {\n"
            + "  float x2 = x * x;\n"
            + "  float x3 = x2 * x;\n"
            + "  return vec4(-0.5 * x + x2 - 0.5 * x3,\n"
            + "              1.0 - 2.5 * x2 + 1.5 * x3,\n"
            + "              0.5 * x + 2.0 * x2 - 1.5 * x3,\n"
            + "              -0.5 * x2 + 0.5 * x3);\n"
            + "}\n"
            + "void main() {\n"
            + "  vec2 coord = vTexCoord / uTexelSize - 0.5;\n"
            + "  vec2 f = fract(coord);\n"
            + "  coord -= f;\n"
            + "  vec4 wx = cubic(f.x);\n"
            + "  vec4 wy = cubic(f.y);\n"
            + "  vec4 sum = vec4(0.0);\n"
            + "  for (int j = 0; j < 4; j++) {\n"
            + "    vec4 col = vec4(0.0);\n"
            + "    for (int i = 0; i < 4; i++) {\n"
            + "      vec2 tap = (coord + vec2(float(i - 1), float(j - 1))) * uTexelSize;\n"
            + "      col += texture2D(uTexture, tap) * wx[i];\n"
            + "    }\n"
            + "    sum += col * wy[j];\n"
            + "  }\n"
            + "  gl_FragColor = sum;\n"
            + "}\n";

    private static final float[] QUAD = {
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 1f, 1f,
    };

    private final Surface displaySurface;
    private final int streamWidth, streamHeight;
    private final int mode;
    private final HandlerThread glThread;
    private final Handler glHandler;
    private final CountDownLatch ready = new CountDownLatch(1);

    private volatile Surface inputSurface;
    private volatile RuntimeException failure;

    private EGLDisplay eglDisplay;
    private EGLContext eglContext;
    private EGLSurface eglSurface;
    private SurfaceTexture surfaceTexture;
    private int textureId;
    private final float[] texMatrix = new float[16];

    // Programs (built per mode).
    private int bicubicProgram;
    private int copyProgram;
    private int easuProgram;
    private int rcasProgram;
    private int sgsrProgram;

    // Intermediate 2D textures + FBOs (FSR1 / SGSR1).
    private int normTex, normFbo;       // 720p, correctly-oriented copy of the OES frame
    private int easuTex, easuFbo;       // 1080p, EASU output (FSR1 only)
    private int easuFboW, easuFboH;     // current size of the EASU FBO

    // Frame interpolation state. Independent of the upscale mode (it can
    // combine with FSR, like DLSS super-resolution + frame generation):
    // normTex/normFbo hold the current frame; prevTex/prevFbo hold the
    // previous frame; the blend writes the interpolated frame to
    // interpTex/interpFbo, and the upscale then reads interpTex as its
    // source. The display is one frame interval behind the decoder (that
    // is the interpolation delay, ~33ms at 30fps, inside the 100ms cap):
    // at display time t we show mix(prev, cur, alpha), where alpha goes
    // 0 -> 1 between the display times of prev and cur. Scene cuts set
    // sceneCut and force alpha = 1 (show cur directly, no ghosting).
    private final boolean interpolate;
    private int prevTex, prevFbo;
    private int interpTex, interpFbo;
    private int copy2dProgram, blendProgram, diffProgram, bicubic2dProgram;
    private int diffTex, diffFbo;       // 16x16, scene-cut detection
    private static final int DIFF_SIZE = 16;
    private final FrameTiming timing;
    private final boolean traceFrames = Log.isLoggable(StreamStats.WIFI_DIAGNOSTICS, Log.DEBUG);
    private FrameTiming.Frame sourceFrame;
    private long previousQueuedNs;
    private long blended, cuts, discontinuities, skipped, sourceFrames;
    private long lateBeforeSwap, lateAfterSwap;
    private long lastPresentedSource = -1;
    private float lastBlend = -1f;
    private final ByteBuffer differences = ByteBuffer.allocateDirect(DIFF_SIZE * DIFF_SIZE * 4)
            .order(ByteOrder.nativeOrder());
    private volatile boolean hasPrev;
    private volatile boolean sceneCut;
    private volatile long prevFrameTimeNs, curFrameTimeNs;
    private volatile long frameIntervalNs = 33_333_333L; // 30fps default
    private Choreographer choreographer;
    private volatile boolean interpRunning;
    private final Choreographer.FrameCallback interpCallback = this::onInterpVsync;

    private volatile long framesDrawn;
    // Diagnostic: record the first GL error seen after each stage, so a
    // per-frame 0x501 from SurfaceTexture can be traced to its source.
    private final boolean[] errorLogged = new boolean[24];

    private void checkGlError(int stage, String label) {
        int err = GLES20.glGetError();
        if (err != GLES20.GL_NO_ERROR && !errorLogged[stage]) {
            errorLogged[stage] = true;
            Log.w(TAG, "GL error after " + label + ": 0x" + Integer.toHexString(err));
        }
    }

    GlVideoRenderer(Surface displaySurface, int streamWidth, int streamHeight, int mode, boolean interpolate, FrameTiming timing) {
        this.timing = timing;
        this.displaySurface = displaySurface;
        this.streamWidth = streamWidth;
        this.streamHeight = streamHeight;
        this.mode = mode;
        this.interpolate = interpolate;
        glThread = new HandlerThread("PocketFit GL");
        glThread.start();
        glHandler = new Handler(glThread.getLooper());
        glHandler.post(this::initGl);
        try {
            if (!ready.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("GL init timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("GL init interrupted", e);
        }
        if (failure != null) throw failure;
        if (inputSurface == null) throw new IllegalStateException("GL input surface not created");
    }

    /** Surface the decoder renders into. */
    Surface inputSurface() { return inputSurface; }

    long framesDrawn() { return framesDrawn; }

    int mode() { return mode; }

    private void initGl() {
        try {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] version = new int[2];
            if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
                throw new IllegalStateException("eglInitialize failed");
            }
            int[] configAttribs = {
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    0x3142, 1, // EGL_RECORDABLE_ANDROID
                    EGL14.EGL_NONE,
            };
            EGLConfig[] configs = new EGLConfig[1];
            int[] numConfigs = new int[1];
            if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0)
                    || numConfigs[0] == 0) {
                throw new IllegalStateException("eglChooseConfig failed");
            }
            int[] contextAttribs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
            eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, contextAttribs, 0);
            if (eglContext == EGL14.EGL_NO_CONTEXT) {
                throw new IllegalStateException("eglCreateContext failed");
            }
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], displaySurface, new int[]{EGL14.EGL_NONE}, 0);
            if (eglSurface == EGL14.EGL_NO_SURFACE) {
                throw new IllegalStateException("eglCreateWindowSurface failed");
            }
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                throw new IllegalStateException("eglMakeCurrent failed");
            }
            int[] textures = new int[1];
            GLES20.glGenTextures(1, textures, 0);
            textureId = textures[0];
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
            // NEAREST, not LINEAR: the upscaler shaders do their own interpolation
            // from point samples. LINEAR would bilinearly interpolate every tap
            // and add extra blur on top of the upscaler filter.
            GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
            GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            // Upscale programs (mode 0-3). Mode 0 (direct) needs no upscale
            // program; when interpolating with mode 0 the blended frame is
            // drawn directly to the display.
            if (mode == MODE_BICUBIC) {
                bicubicProgram = buildProgram(VERTEX_OES, FRAG_BICUBIC);
                if (interpolate) bicubic2dProgram = buildProgram(VERTEX_2D, FRAG_BICUBIC_2D);
            } else if (mode == MODE_FSR1) {
                copyProgram = buildProgram(VERTEX_OES, FRAG_COPY);
                easuProgram = buildProgram(VERTEX_2D, FRAG_EASU);
                rcasProgram = buildProgram(VERTEX_2D, FRAG_RCAS);
                normTex = createTexture2D(streamWidth, streamHeight);
                normFbo = createFbo(normTex);
            } else if (mode == MODE_SGSR1) {
                copyProgram = buildProgram(VERTEX_OES, FRAG_COPY);
                sgsrProgram = buildProgram(VERTEX_2D, FRAG_SGSR);
                normTex = createTexture2D(streamWidth, streamHeight);
                normFbo = createFbo(normTex);
            } else if (mode != MODE_DIRECT) {
                throw new IllegalStateException("Unknown GL upscale mode: " + mode);
            }
            if (interpolate) {
                // Interpolation needs the OES->2D copy (FSR/SGSR already
                // built it; bicubic/direct did not), the 2D copy, blend and
                // diff programs, and the prev/interp textures.
                if (copyProgram == 0) copyProgram = buildProgram(VERTEX_OES, FRAG_COPY);
                if (normTex == 0) {
                    normTex = createTexture2D(streamWidth, streamHeight);
                    normFbo = createFbo(normTex);
                }
                copy2dProgram = buildProgram(VERTEX_2D, FRAG_COPY_2D);
                blendProgram = buildProgram(VERTEX_2D, FRAG_BLEND);
                diffProgram = buildProgram(VERTEX_2D, FRAG_DIFF);
                prevTex = createTexture2D(streamWidth, streamHeight);
                prevFbo = createFbo(prevTex);
                interpTex = createTexture2D(streamWidth, streamHeight);
                interpFbo = createFbo(interpTex);
                diffTex = createTexture2D(DIFF_SIZE, DIFF_SIZE);
                diffFbo = createFbo(diffTex);
            }
            surfaceTexture = new SurfaceTexture(textureId);
            surfaceTexture.setDefaultBufferSize(streamWidth, streamHeight);
            surfaceTexture.setOnFrameAvailableListener(tex -> drawFrame(), glHandler);
            inputSurface = new Surface(surfaceTexture);
            if (interpolate) {
                choreographer = Choreographer.getInstance();
                interpRunning = true;
                choreographer.postFrameCallback(interpCallback);
            }
            Log.i(TAG, "GL renderer ready: " + streamWidth + "x" + streamHeight + " mode=" + mode + " interp=" + interpolate);
        } catch (RuntimeException e) {
            failure = e;
            Log.e(TAG, "GL init failed", e);
        } finally {
            ready.countDown();
        }
    }

    private int createTexture2D(int w, int h) {
        int[] tex = new int[1];
        GLES20.glGenTextures(1, tex, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[0]);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        GLES20.glTexParameterf(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
        GLES20.glTexParameterf(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        return tex[0];
    }

    private int createFbo(int tex) {
        int[] fbo = new int[1];
        GLES20.glGenFramebuffers(1, fbo, 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0]);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, tex, 0);
        int status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            throw new IllegalStateException("FBO incomplete: " + status);
        }
        return fbo[0];
    }

    private void ensureEasuFbo(int w, int h) {
        if (easuFbo != 0 && easuFboW == w && easuFboH == h) return;
        if (easuFbo != 0) {
            GLES20.glDeleteFramebuffers(1, new int[]{easuFbo}, 0);
            GLES20.glDeleteTextures(1, new int[]{easuTex}, 0);
        }
        easuTex = createTexture2D(w, h);
        easuFbo = createFbo(easuTex);
        easuFboW = w;
        easuFboH = h;
    }

    private void drawFrame() {
        if (surfaceTexture == null || eglDisplay == null) return;
        try {
            surfaceTexture.updateTexImage();
            checkGlError(0, "updateTexImage");
            surfaceTexture.getTransformMatrix(texMatrix);
            var next = timing.find(surfaceTexture.getTimestamp() / 1000);
            if (next != null && (next == sourceFrame || next.expired(SystemClock.elapsedRealtimeNanos()))) {
                skipped++;
                return;
            }
            boolean changed = sourceFrame != null && next != null && sourceFrame.generation() != next.generation();
            previousQueuedNs = sourceFrame == null ? 0 : sourceFrame.queuedNs();
            sourceFrame = next;
            sourceFrames++;
            if (interpolate) {
                // Interpolation: shift cur -> prev, fill cur from the new OES
                // frame, update timing and scene-cut state. The display is
                // driven by the Choreographer vsync loop, not here.
                onInterpFrameArrived(changed);
                return;
            }
            int[] size = querySurfaceSize();
            int outW = size[0], outH = size[1];
            if (mode == MODE_BICUBIC) {
                drawBicubic(outW, outH);
                checkGlError(1, "bicubic");
            } else if (mode == MODE_FSR1) {
                drawCopyPass();
                checkGlError(2, "copy pass");
                ensureEasuFbo(outW, outH);
                drawEasu(normTex, outW, outH);
                checkGlError(3, "easu");
                drawRcas(outW, outH);
                checkGlError(4, "rcas");
            } else if (mode == MODE_SGSR1) {
                drawCopyPass();
                checkGlError(5, "copy pass (sgsr)");
                drawSgsr(normTex, outW, outH);
                checkGlError(6, "sgsr");
            }
            present(1f);
            checkGlError(7, "swapBuffers");
        } catch (RuntimeException e) {
            Log.e(TAG, "GL draw failed", e);
        }
    }

    /** Renders the fullscreen quad with the given program and texture unit 0 bound. */
    private void drawQuad(int program) {
        FloatBuffer quad = ByteBuffer.allocateDirect(QUAD.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        quad.put(QUAD).position(0);
        int posLoc = GLES20.glGetAttribLocation(program, "aPosition");
        int coordLoc = GLES20.glGetAttribLocation(program, "aTexCoord");
        // A location of -1 means the linker optimized the attribute out
        // (EASU/RCAS use gl_FragCoord, not vTexCoord, so aTexCoord is dead).
        // Passing -1 to the attrib calls raises GL_INVALID_VALUE (0x501).
        if (posLoc >= 0) {
            GLES20.glEnableVertexAttribArray(posLoc);
        }
        if (coordLoc >= 0) {
            GLES20.glEnableVertexAttribArray(coordLoc);
        }
        if (posLoc >= 0) {
            quad.position(0);
            GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 16, quad);
        }
        if (coordLoc >= 0) {
            quad.position(2);
            GLES20.glVertexAttribPointer(coordLoc, 2, GLES20.GL_FLOAT, false, 16, quad);
        }
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        if (posLoc >= 0) {
            GLES20.glDisableVertexAttribArray(posLoc);
        }
        if (coordLoc >= 0) {
            GLES20.glDisableVertexAttribArray(coordLoc);
        }
    }

    private void drawBicubic(int outW, int outH) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glViewport(0, 0, outW, outH);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glUseProgram(bicubicProgram);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(bicubicProgram, "uTexture"), 0);
        GLES20.glUniform2f(GLES20.glGetUniformLocation(bicubicProgram, "uTexelSize"),
                1f / streamWidth, 1f / streamHeight);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(bicubicProgram, "uTexMatrix"), 1, false, texMatrix, 0);
        drawQuad(bicubicProgram);
    }

    /** Copy pass: OES texture -> correctly-oriented 2D texture at stream size. */
    private void drawCopyPass() {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, normFbo);
        GLES20.glViewport(0, 0, streamWidth, streamHeight);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glUseProgram(copyProgram);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(copyProgram, "uTexture"), 0);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(copyProgram, "uTexMatrix"), 1, false, texMatrix, 0);
        drawQuad(copyProgram);
    }

    /** FSR EASU: 2D stream-size texture -> FBO at display size. */
    private void drawEasu(int srcTex, int outW, int outH) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, easuFbo);
        GLES20.glViewport(0, 0, outW, outH);
        checkGlError(10, "easu viewport/fbo");
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glUseProgram(easuProgram);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, srcTex);
        checkGlError(11, "easu bindTexture");
        GLES20.glUniform1i(GLES20.glGetUniformLocation(easuProgram, "uTexture"), 0);
        GLES20.glUniform2f(GLES20.glGetUniformLocation(easuProgram, "uResolution"), outW, outH);
        GLES20.glUniform2f(GLES20.glGetUniformLocation(easuProgram, "uSrcResolution"), streamWidth, streamHeight);
        checkGlError(12, "easu uniforms");
        drawQuad(easuProgram);
        checkGlError(13, "easu drawQuad");
    }

    /** FSR RCAS: 2D display-size texture -> display surface. */
    private void drawRcas(int outW, int outH) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glViewport(0, 0, outW, outH);
        checkGlError(14, "rcas viewport/fbo");
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glUseProgram(rcasProgram);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, easuTex);
        checkGlError(15, "rcas bindTexture");
        GLES20.glUniform1i(GLES20.glGetUniformLocation(rcasProgram, "uTexture"), 0);
        GLES20.glUniform2f(GLES20.glGetUniformLocation(rcasProgram, "uResolution"), outW, outH);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(rcasProgram, "uSharpness"), 0.75f);
        checkGlError(16, "rcas uniforms");
        drawQuad(rcasProgram);
        checkGlError(17, "rcas drawQuad");
    }

    /** SGSR 1: 2D stream-size texture -> display surface (single pass). */
    private void drawSgsr(int srcTex, int outW, int outH) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glViewport(0, 0, outW, outH);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glUseProgram(sgsrProgram);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, srcTex);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(sgsrProgram, "uTexture"), 0);
        GLES20.glUniform4f(GLES20.glGetUniformLocation(sgsrProgram, "uViewportInfo"),
                1f / streamWidth, 1f / streamHeight, streamWidth, streamHeight);
        drawQuad(sgsrProgram);
    }

    // ---- Frame interpolation ----

    /** Copy a 2D texture into an FBO (cur -> prev). */
    private void drawCopy2d(int srcTex, int dstFbo) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, dstFbo);
        GLES20.glViewport(0, 0, streamWidth, streamHeight);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glUseProgram(copy2dProgram);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, srcTex);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(copy2dProgram, "uTexture"), 0);
        drawQuad(copy2dProgram);
    }

    /**
     * Called on the GL thread when a new decoded frame arrives (interpolation on).
     * Shifts cur -> prev, fills cur from the OES frame, updates timing and
     * runs scene-cut detection. Does not draw to the display; the
     * Choreographer vsync loop does that.
     */
    private void onInterpFrameArrived(boolean discontinuity) {
        long nowNs = System.nanoTime();
        if (hasPrev) {
            drawCopy2d(normTex, prevFbo);
        }
        drawCopyPass();
        if (hasPrev) {
            long interval = nowNs - curFrameTimeNs;
            prevFrameTimeNs = curFrameTimeNs;
            boolean gap = FrameTiming.suppressBlend(interval, frameIntervalNs, discontinuity);
            if (gap) discontinuities++;
            if (!gap && interval > 8_000_000L) frameIntervalNs = (frameIntervalNs * 3 + interval) / 4;
            sceneCut = gap || detectSceneCut();
            if (!gap && sceneCut) cuts++;
        }
        curFrameTimeNs = nowNs;
        hasPrev = true;
    }

    /**
     * Scene-cut detection: renders |cur - prev| to a 16x16 FBO and reads it
     * back. Returns true when the mean difference is large (a cut or a text
     * advance), in which case blending would ghost and is suppressed.
     */
    private boolean detectSceneCut() {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, diffFbo);
        GLES20.glViewport(0, 0, DIFF_SIZE, DIFF_SIZE);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glUseProgram(diffProgram);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, prevTex);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(diffProgram, "uPrev"), 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, normTex);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(diffProgram, "uCur"), 1);
        drawQuad(diffProgram);
        ByteBuffer px = differences;
        px.clear();
        GLES20.glReadPixels(0, 0, DIFF_SIZE, DIFF_SIZE, GLES20.GL_RGBA,
                GLES20.GL_UNSIGNED_BYTE, px);
        long sum = 0;
        int strong = 0;
        for (int i = 0; i < DIFF_SIZE * DIFF_SIZE; i++) {
            int delta = (px.get(i * 4) & 0xFF) + (px.get(i * 4 + 1) & 0xFF) + (px.get(i * 4 + 2) & 0xFF);
            sum += delta;
            if (delta >= 3 * 128) strong++;
        }
        return FrameTiming.sceneChange(sum, strong, DIFF_SIZE * DIFF_SIZE);
    }

    /**
     * Choreographer vsync callback (interpolation on). Draws the display frame:
     * a blend of prev and cur, or cur directly on a scene cut / before the
     * first frame pair. The display runs one frame interval behind the
     * decoder, which is the interpolation delay (~33ms at 30fps).
     */
    private void onInterpVsync(long frameTimeNanos) {
        if (!interpRunning) return;
        // Choreographer was obtained on the GL looper. Posting again can
        // queue a stale vsync behind a newer SurfaceTexture callback.
        try {
            if (hasPrev) drawInterpDisplay(frameTimeNanos);
        } catch (RuntimeException e) {
            Log.e(TAG, "GL interp draw failed", e);
        }
        if (interpRunning) choreographer.postFrameCallback(interpCallback);
    }

    private int[] querySurfaceSize() {
        int[] size = new int[2];
        EGL14.eglQuerySurface(eglDisplay, eglSurface, EGL14.EGL_WIDTH, size, 0);
        EGL14.eglQuerySurface(eglDisplay, eglSurface, EGL14.EGL_HEIGHT, size, 1);
        return size;
    }

    private void drawInterpDisplay(long nowNs) {
        if (surfaceTexture == null || eglDisplay == null) return;
        int[] size = querySurfaceSize();
        int outW = size[0], outH = size[1];
        if (outW <= 0 || outH <= 0) return;
        long elapsed = SystemClock.elapsedRealtimeNanos();
        boolean previousExpired = previousQueuedNs != 0 && elapsed - previousQueuedNs >= FrameTiming.BUDGET_NS;
        float blend = FrameTiming.blend(nowNs, prevFrameTimeNs, curFrameTimeNs,
                frameIntervalNs, sceneCut || previousExpired);
        if (lastPresentedSource == sourceFrames && lastBlend == blend) return;
        // Blend prev/cur into the interpolated frame texture at stream size.
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, interpFbo);
        GLES20.glViewport(0, 0, streamWidth, streamHeight);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glUseProgram(blendProgram);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, hasPrev ? prevTex : normTex);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(blendProgram, "uPrev"), 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, normTex);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(blendProgram, "uCur"), 1);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(blendProgram, "uBlend"), blend);
        drawQuad(blendProgram);
        // Display the interpolated frame through the upscale mode.
        if (mode == MODE_BICUBIC) {
            drawBicubic2d(interpTex, outW, outH);
        } else if (mode == MODE_FSR1) {
            ensureEasuFbo(outW, outH);
            drawEasu(interpTex, outW, outH);
            drawRcas(outW, outH);
        } else if (mode == MODE_SGSR1) {
            drawSgsr(interpTex, outW, outH);
        } else {
            // Direct: draw the interpolated frame to the display as-is.
            drawTexture2d(interpTex, outW, outH);
        }
        present(blend);
    }

    private void present(float blend) {
        // Rendering or waiting for vsync may have consumed the remaining budget.
        // Withhold the back buffer so the last good image stays on screen.
        long submitNs = SystemClock.elapsedRealtimeNanos();
        if (FrameTiming.pastDisplayDeadline(sourceFrame, previousQueuedNs, blend, submitNs)) {
            lateBeforeSwap++;
            if (sourceFrame != null && sourceFrame.expired(submitNs)) {
                hasPrev = false;
                prevFrameTimeNs = 0;
            }
            return;
        }
        if (!EGL14.eglSwapBuffers(eglDisplay, eglSurface)) return;
        long now = SystemClock.elapsedRealtimeNanos();
        if (FrameTiming.pastDisplayDeadline(sourceFrame, previousQueuedNs, blend, now)) lateAfterSwap++;
        lastPresentedSource = sourceFrames;
        lastBlend = blend;
        framesDrawn++;
        if (blend > 0f && blend < 1f) blended++;
        if (traceFrames && sourceFrame != null) {
            Log.d(StreamStats.WIFI_DIAGNOSTICS, now / 1_000_000 + ",swap," + sourceFrame.id()
                    + "," + blend + "," + (now - sourceFrame.queuedNs()) / 1000
                    + "," + (submitNs - sourceFrame.queuedNs()) / 1000 + "," + (now - submitNs) / 1000);
        }
    }

    /** Draw a plain 2D texture to the display surface (no upscale). */
    private void drawTexture2d(int srcTex, int outW, int outH) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glViewport(0, 0, outW, outH);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glUseProgram(copy2dProgram);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, srcTex);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(copy2dProgram, "uTexture"), 0);
        drawQuad(copy2dProgram);
    }

    /** Bicubic upscale of a plain 2D texture (used with interpolation). */
    private void drawBicubic2d(int srcTex, int outW, int outH) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glViewport(0, 0, outW, outH);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glUseProgram(bicubic2dProgram);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, srcTex);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(bicubic2dProgram, "uTexture"), 0);
        GLES20.glUniform2f(GLES20.glGetUniformLocation(bicubic2dProgram, "uTexelSize"),
                1f / streamWidth, 1f / streamHeight);
        drawQuad(bicubic2dProgram);
    }

    private int buildProgram(String vertSrc, String fragSrc) {
        int vert = compileShader(GLES20.GL_VERTEX_SHADER, vertSrc);
        int frag = compileShader(GLES20.GL_FRAGMENT_SHADER, fragSrc);
        int prog = GLES20.glCreateProgram();
        GLES20.glAttachShader(prog, vert);
        GLES20.glAttachShader(prog, frag);
        GLES20.glLinkProgram(prog);
        int[] linked = new int[1];
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linked, 0);
        if (linked[0] == 0) {
            String log = GLES20.glGetProgramInfoLog(prog);
            GLES20.glDeleteProgram(prog);
            throw new IllegalStateException("GL link failed: " + log);
        }
        return prog;
    }

    private int compileShader(int type, String source) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] compiled = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
        if (compiled[0] == 0) {
            String log = GLES20.glGetShaderInfoLog(shader);
            GLES20.glDeleteShader(shader);
            throw new IllegalStateException("GL compile failed: " + log);
        }
        return shader;
    }

    void release() {
        interpRunning = false;
        if (choreographer != null) choreographer.removeFrameCallback(interpCallback);
        glHandler.post(() -> {
            try {
                Log.i(TAG, "Display: sources=" + sourceFrames + " swaps=" + framesDrawn
                        + " blended=" + blended + " cuts=" + cuts + " gaps=" + discontinuities + " skipped=" + skipped
                        + " lateBeforeSwap=" + lateBeforeSwap + " lateAfterSwap=" + lateAfterSwap);
                if (surfaceTexture != null) surfaceTexture.release();
                if (inputSurface != null) inputSurface.release();
                if (normFbo != 0) GLES20.glDeleteFramebuffers(1, new int[]{normFbo}, 0);
                if (normTex != 0) GLES20.glDeleteTextures(1, new int[]{normTex}, 0);
                if (easuFbo != 0) GLES20.glDeleteFramebuffers(1, new int[]{easuFbo}, 0);
                if (easuTex != 0) GLES20.glDeleteTextures(1, new int[]{easuTex}, 0);
                if (prevFbo != 0) GLES20.glDeleteFramebuffers(1, new int[]{prevFbo}, 0);
                if (prevTex != 0) GLES20.glDeleteTextures(1, new int[]{prevTex}, 0);
                if (interpFbo != 0) GLES20.glDeleteFramebuffers(1, new int[]{interpFbo}, 0);
                if (interpTex != 0) GLES20.glDeleteTextures(1, new int[]{interpTex}, 0);
                if (diffFbo != 0) GLES20.glDeleteFramebuffers(1, new int[]{diffFbo}, 0);
                if (diffTex != 0) GLES20.glDeleteTextures(1, new int[]{diffTex}, 0);
                if (eglDisplay != null) {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                    if (eglSurface != null) EGL14.eglDestroySurface(eglDisplay, eglSurface);
                    if (eglContext != null) EGL14.eglDestroyContext(eglDisplay, eglContext);
                    EGL14.eglTerminate(eglDisplay);
                }
            } catch (RuntimeException e) {
                Log.e(TAG, "GL release failed", e);
            } finally {
                glThread.quitSafely();
            }
        });
    }
}
