package tw.mirrorcast.tv;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.Matrix;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * Zero-copy OpenGL ES 2.0 Surface-to-Surface renderer:
 * VirtualDisplay -> SurfaceTexture (OES) -> crop/aspect/scale -> MediaCodec InputSurface.
 *
 * Handles dynamic portrait/landscape source aspect changes and renders steady 30 fps
 * frames even when the phone screen is static so CBR Filler NALs keep TV latency at ~2-3 s.
 */
public final class GlCropRenderer {
    public static final int ASPECT_CROP_LANDSCAPE_16_9 = 0;
    public static final int ASPECT_FIT = 1;
    public static final int ASPECT_STRETCH_16_9 = 2;

    private static final String VS =
            "attribute vec2 aPos;\n"
            + "attribute vec2 aTex;\n"
            + "uniform mat4 uStMatrix;\n"
            + "varying vec2 vTex;\n"
            + "void main() {\n"
            + "  gl_Position = vec4(aPos, 0.0, 1.0);\n"
            + "  vTex = (uStMatrix * vec4(aTex, 0.0, 1.0)).xy;\n"
            + "}\n";

    private static final String FS =
            "#extension GL_OES_EGL_image_external : require\n"
            + "precision mediump float;\n"
            + "uniform samplerExternalOES uTex;\n"
            + "varying vec2 vTex;\n"
            + "void main() {\n"
            + "  gl_FragColor = texture2D(uTex, vTex);\n"
            + "}\n";

    private final int outWidth;
    private final int outHeight;
    private final int aspectMode;

    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
    private int program = 0;
    private int texId = 0;
    private int aPosLoc;
    private int aTexLoc;
    private int uStMatrixLoc;

    private SurfaceTexture surfaceTexture;
    private Surface inputSurface;
    private final float[] stMatrix = new float[16];
    private final FloatBuffer posBuf = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
    private final FloatBuffer texBuf = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();

    private final Object frameLock = new Object();
    private boolean frameAvailable = false;
    private volatile int srcWidth;
    private volatile int srcHeight;

    public GlCropRenderer(Surface encoderSurface, int outWidth, int outHeight, int initSrcW, int initSrcH, int aspectMode) {
        this.outWidth = outWidth;
        this.outHeight = outHeight;
        this.srcWidth = Math.max(2, initSrcW);
        this.srcHeight = Math.max(2, initSrcH);
        this.aspectMode = aspectMode;
        initEgl(encoderSurface);
        initGl();
    }

    public Surface getVirtualDisplaySurface() {
        return inputSurface;
    }

    public void updateSourceSize(int w, int h) {
        int cw = Math.max(2, w);
        int ch = Math.max(2, h);
        this.srcWidth = cw;
        this.srcHeight = ch;
        if (surfaceTexture != null) {
            surfaceTexture.setDefaultBufferSize(cw, ch);
        }
    }

    public void renderFrame(long ptsNs) {
        synchronized (frameLock) {
            if (frameAvailable) {
                surfaceTexture.updateTexImage();
                surfaceTexture.getTransformMatrix(stMatrix);
                frameAvailable = false;
            }
        }
        updateQuadGeometry();

        GLES20.glViewport(0, 0, outWidth, outHeight);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

        GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        GLES20.glUniformMatrix4fv(uStMatrixLoc, 1, false, stMatrix, 0);

        posBuf.position(0);
        GLES20.glEnableVertexAttribArray(aPosLoc);
        GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 0, posBuf);

        texBuf.position(0);
        GLES20.glEnableVertexAttribArray(aTexLoc);
        GLES20.glVertexAttribPointer(aTexLoc, 2, GLES20.GL_FLOAT, false, 0, texBuf);

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsNs);
        EGL14.eglSwapBuffers(eglDisplay, eglSurface);
    }

    private void updateQuadGeometry() {
        float sw = srcWidth;
        float sh = srcHeight;
        float srcA = sw / sh;
        float outA = (float) outWidth / (float) outHeight;

        float sx = 1f, sy = 1f;
        float u0 = 0f, u1 = 1f, v0 = 0f, v1 = 1f;

        if (aspectMode == ASPECT_STRETCH_16_9) {
            sx = 1f;
            sy = 1f;
        } else if (aspectMode == ASPECT_CROP_LANDSCAPE_16_9 && sw > sh) {
            if (srcA > outA + 0.01f) {
                float uHalf = (outA / srcA) * 0.5f;
                u0 = 0.5f - uHalf;
                u1 = 0.5f + uHalf;
            } else if (srcA < outA - 0.01f) {
                float vHalf = (srcA / outA) * 0.5f;
                v0 = 0.5f - vHalf;
                v1 = 0.5f + vHalf;
            }
        } else {
            if (srcA > outA) {
                sy = outA / srcA;
            } else {
                sx = srcA / outA;
            }
        }

        posBuf.clear();
        posBuf.put(new float[]{
                -sx, -sy,
                 sx, -sy,
                -sx,  sy,
                 sx,  sy
        });
        texBuf.clear();
        texBuf.put(new float[]{
                u0, v0,
                u1, v0,
                u0, v1,
                u1, v1
        });
    }

    private void initEgl(Surface encoderSurface) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) throw new RuntimeException("eglGetDisplay failed");
        int[] ver = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)) throw new RuntimeException("eglInitialize failed");

        int[] attribList = {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                0x3142 /* EGL_RECORDABLE_ANDROID */, 1,
                EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] numConfigs = new int[1];
        if (!EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
            throw new RuntimeException("eglChooseConfig failed");
        }
        int[] ctxAttribs = { EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE };
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);
        if (eglContext == EGL14.EGL_NO_CONTEXT) throw new RuntimeException("eglCreateContext failed");

        int[] surfAttribs = { EGL14.EGL_NONE };
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], encoderSurface, surfAttribs, 0);
        if (eglSurface == EGL14.EGL_NO_SURFACE) throw new RuntimeException("eglCreateWindowSurface failed");

        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            throw new RuntimeException("eglMakeCurrent failed");
        }
    }

    private void initGl() {
        int vs = compileShader(GLES20.GL_VERTEX_SHADER, VS);
        int fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FS);
        program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, vs);
        GLES20.glAttachShader(program, fs);
        GLES20.glLinkProgram(program);
        int[] link = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, link, 0);
        if (link[0] != GLES20.GL_TRUE) {
            throw new RuntimeException("GL link error: " + GLES20.glGetProgramInfoLog(program));
        }
        aPosLoc = GLES20.glGetAttribLocation(program, "aPos");
        aTexLoc = GLES20.glGetAttribLocation(program, "aTex");
        uStMatrixLoc = GLES20.glGetUniformLocation(program, "uStMatrix");

        int[] tex = new int[1];
        GLES20.glGenTextures(1, tex, 0);
        texId = tex[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        Matrix.setIdentityM(stMatrix, 0);
        surfaceTexture = new SurfaceTexture(texId);
        surfaceTexture.setDefaultBufferSize(srcWidth, srcHeight);
        surfaceTexture.setOnFrameAvailableListener(st -> {
            synchronized (frameLock) {
                frameAvailable = true;
            }
        });
        inputSurface = new Surface(surfaceTexture);
    }

    private static int compileShader(int type, String src) {
        int id = GLES20.glCreateShader(type);
        GLES20.glShaderSource(id, src);
        GLES20.glCompileShader(id);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] != GLES20.GL_TRUE) {
            throw new RuntimeException("GL shader error: " + GLES20.glGetShaderInfoLog(id));
        }
        return id;
    }

    public void release() {
        try { if (inputSurface != null) inputSurface.release(); } catch (Exception ignored) { }
        inputSurface = null;
        try { if (surfaceTexture != null) surfaceTexture.release(); } catch (Exception ignored) { }
        surfaceTexture = null;
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface);
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext);
            EGL14.eglTerminate(eglDisplay);
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY;
        eglContext = EGL14.EGL_NO_CONTEXT;
        eglSurface = EGL14.EGL_NO_SURFACE;
    }
}
