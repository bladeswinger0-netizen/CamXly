package com.camxly.app

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * OpenGL ES 3.0 viewfinder: draws the camera texture upright and runs the blueprint's
 * 3x3 Sobel focus-peaking and zebra shader live on the GPU.
 */
class PreviewRenderer(private val onTexture: (SurfaceTexture) -> Unit) : GLSurfaceView.Renderer {
    @Volatile var peaking = false
    @Volatile var zebra = false
    @Volatile var zoom = 1f
    @Volatile var rotation = 90
    @Volatile var mirror = false
    @Volatile var texelX = 1f / 1440f
    @Volatile var texelY = 1f / 1080f
    var view: GLSurfaceView? = null

    private var texId = 0
    private var program = 0
    private var surfaceTexture: SurfaceTexture? = null
    private val texMatrix = FloatArray(16)
    private val quad = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0)
    }

    private val vertex = """#version 300 es
        in vec4 aPos;
        uniform mat4 uTex;
        uniform float uZoom;
        uniform int uRot;
        uniform float uMirror;
        out vec2 vUv;
        void main() {
            gl_Position = aPos;
            vec2 p = aPos.xy * 0.5 + 0.5;
            if (uMirror > 0.5) p.x = 1.0 - p.x;
            p = (p - 0.5) / uZoom + 0.5;
            vec2 st;
            if (uRot == 90) st = vec2(1.0 - p.y, p.x);
            else if (uRot == 270) st = vec2(p.y, 1.0 - p.x);
            else if (uRot == 180) st = vec2(1.0 - p.x, 1.0 - p.y);
            else st = p;
            vUv = (uTex * vec4(st, 0.0, 1.0)).xy;
        }
    """.trimIndent()

    private val fragment = """#version 300 es
        #extension GL_OES_EGL_image_external_essl3 : require
        precision mediump float;
        in vec2 vUv;
        out vec4 fragColor;
        uniform samplerExternalOES uCamTex;
        uniform vec2 uTexel;
        uniform float uPeaking;
        uniform float uZebra;
        float luma(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }
        void main() {
            vec3 rgb = texture(uCamTex, vUv).rgb;
            float c = luma(rgb);
            if (uPeaking > 0.5) {
                float tl = luma(texture(uCamTex, vUv + vec2(-uTexel.x, -uTexel.y)).rgb);
                float tr = luma(texture(uCamTex, vUv + vec2( uTexel.x, -uTexel.y)).rgb);
                float bl = luma(texture(uCamTex, vUv + vec2(-uTexel.x,  uTexel.y)).rgb);
                float br = luma(texture(uCamTex, vUv + vec2( uTexel.x,  uTexel.y)).rgb);
                float edge = length(vec2((tr + br) - (tl + bl), (bl + br) - (tl + tr)));
                if (edge > 0.22) rgb = mix(rgb, vec3(0.1, 1.0, 0.35), 0.75);
            }
            if (uZebra > 0.5 && c > 0.98) {
                if (fract((gl_FragCoord.x + gl_FragCoord.y) / 14.0) < 0.5) rgb = mix(rgb, vec3(1.0, 0.2, 0.3), 0.7);
            }
            fragColor = vec4(rgb, 1.0);
        }
    """.trimIndent()

    private fun compile(type: Int, src: String): Int {
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, src)
        GLES30.glCompileShader(s)
        return s
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        val tex = IntArray(1)
        GLES30.glGenTextures(1, tex, 0)
        texId = tex[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, compile(GLES30.GL_VERTEX_SHADER, vertex))
        GLES30.glAttachShader(program, compile(GLES30.GL_FRAGMENT_SHADER, fragment))
        GLES30.glLinkProgram(program)
        val st = SurfaceTexture(texId)
        st.setOnFrameAvailableListener { view?.requestRender() }
        surfaceTexture = st
        onTexture(st)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES30.glViewport(0, 0, width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        val st = surfaceTexture ?: return
        try {
            st.updateTexImage()
            st.getTransformMatrix(texMatrix)
        } catch (_: Throwable) {
            return
        }
        GLES30.glUseProgram(program)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uCamTex"), 0)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(program, "uTex"), 1, false, texMatrix, 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uZoom"), zoom)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uRot"), rotation)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uMirror"), if (mirror) 1f else 0f)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(program, "uTexel"), texelX, texelY)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uPeaking"), if (peaking) 1f else 0f)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uZebra"), if (zebra) 1f else 0f)
        val pos = GLES30.glGetAttribLocation(program, "aPos")
        GLES30.glEnableVertexAttribArray(pos)
        GLES30.glVertexAttribPointer(pos, 2, GLES30.GL_FLOAT, false, 0, quad)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(pos)
    }
}
