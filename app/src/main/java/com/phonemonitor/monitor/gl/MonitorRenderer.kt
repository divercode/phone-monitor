package com.phonemonitor.monitor.gl

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import com.phonemonitor.monitor.lut.Lut3D
import com.phonemonitor.monitor.scope.FalseColor
import com.phonemonitor.monitor.scope.ScopeProcessor
import com.phonemonitor.monitor.settings.MonitorSettings
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * 监看渲染器（GLES 2.0）。
 *
 * 数据流：UVC 采集卡 → SurfaceTexture（外部 OES 纹理）→ 本渲染器
 *        → LUT 三线性套用 → 伪色 → 斑马/峰值/网格 → 屏幕。
 *
 * 示波器（直方图/波形/矢量）：每隔几帧把画面画到 256×144 的离屏缓冲，下一帧读回，
 * 交给 [ScopeProcessor] 在后台线程统计。
 *
 * 没有采集卡时绘制内置测试图案（uTestPattern = 1），用于验证 LUT 管线。
 */
class MonitorRenderer(
    private val settings: MonitorSettings,
    private val lutProvider: () -> Lut3D?,
    private val scopeProcessor: ScopeProcessor,
    private val onSurfaceTextureReady: (SurfaceTexture) -> Unit,
    private val onFps: (Float) -> Unit = {},
) : GLSurfaceView.Renderer, SurfaceTexture.OnFrameAvailableListener {

    /** 由 GLSurfaceView 注入：请求下一帧渲染（RENDERMODE_WHEN_DIRTY 模式） */
    var requestRender: () -> Unit = {}

    /** Activity 在 UVC 设备就绪后调用（任意线程），渲染线程下一帧生效 */
    @Volatile
    var requestedPreviewSize: Pair<Int, Int>? = null

    private var program: GlProgram? = null
    private var oesTextureId = 0
    private var surfaceTexture: SurfaceTexture? = null
    private val frameAvailable = AtomicBoolean(false)
    private val texMatrix = FloatArray(16)

    private var previewWidth = 1920
    private var previewHeight = 1080

    private var viewportW = 1
    private var viewportH = 1

    private var quadPositions: FloatBuffer? = null
    private var quadTexCoords: FloatBuffer? = null

    // LUT 纹理状态
    private var lutTextureId = 0
    private var uploadedLut: Lut3D? = null
    private var uLutSize = 33f
    private var uLutStride = 35f
    private var uLutDim = 210f
    private var uLutTiles = 6f

    // 伪色查找表纹理（256×1），刻度变化时重新上传
    private var falseColorTextureId = 0
    private var uploadedFalseColorScale: FalseColor.Scale? = null

    // 示波器离屏缓冲（宽 256 = 波形的列数）
    private val histW = 256
    private val histH = 144
    private var histFbo = 0
    private var histTex = 0
    private val histPixels =
        ByteBuffer.allocateDirect(histW * histH * 4).order(ByteOrder.nativeOrder())
    private var frameCounter = 0

    // 帧率统计：每 30 帧汇报一次
    private var fpsFrameCount = 0
    private var fpsWindowStartNanos = 0L

    // 缓存的 uniform 位置
    private var uSource = -1
    private var uTexMatrix = -1
    private var uLut = -1
    private var uLutEnabled = -1
    private var uLutSizeLoc = -1
    private var uLutStrideLoc = -1
    private var uLutDimLoc = -1
    private var uLutTilesLoc = -1
    private var uPeaking = -1
    private var uPeakingThreshold = -1
    private var uZebra = -1
    private var uZebraThreshold = -1
    private var uGrid = -1
    private var uSafeArea = -1
    private var uDesqueeze = -1
    private var uTexel = -1
    private var uVideoPixels = -1
    private var uVideoOrigin = -1
    private var uTestPattern = -1
    private var uQuarterTurns = -1
    private var uMirror = -1
    private var uFalseColor = -1
    private var uFalseColorOn = -1
    private var uFalseColorSource = -1
    private var aPosition = -1
    private var aTexCoord = -1

    // ---------------------------------------------------------------- lifecycle

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)

        // 低延迟模式：关闭垂直同步。默认（间隔 1）会等到下一个 vsync 才交换缓冲，
        // 在 60Hz 屏上最多多等 16.7ms；间隔 0 立即交换，代价是可能撕裂。
        applySwapInterval(force = true)

        // GL 上下文重建时所有 GL 资源失效，重置引用
        lutTextureId = 0
        uploadedLut = null
        falseColorTextureId = 0
        uploadedFalseColorScale = null
        histFbo = 0
        histTex = 0
        histPending = false

        val prog = GlProgram(Shaders.VERTEX, Shaders.FRAGMENT)
        program = prog
        cacheUniforms(prog)

        quadPositions = floatBuffer(
            floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f),
        )
        quadTexCoords = floatBuffer(
            floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f),
        )

        oesTextureId = createOesTexture()
        val st = SurfaceTexture(oesTextureId)
        st.setDefaultBufferSize(previewWidth, previewHeight)
        st.setOnFrameAvailableListener(this)
        surfaceTexture = st
        onSurfaceTextureReady(st)

        Matrix.setIdentityM(texMatrix, 0)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewportW = width.coerceAtLeast(1)
        viewportH = height.coerceAtLeast(1)
    }

    override fun onFrameAvailable(surfaceTexture: SurfaceTexture) {
        frameAvailable.set(true)
        requestRender()
    }

    override fun onDrawFrame(gl: GL10?) {
        applySwapInterval(force = false)
        val st = surfaceTexture ?: return
        if (frameAvailable.compareAndSet(true, false)) {
            st.updateTexImage()
        }
        st.getTransformMatrix(texMatrix)

        requestedPreviewSize?.let { (w, h) ->
            requestedPreviewSize = null
            if (w > 0 && h > 0) {
                previewWidth = w
                previewHeight = h
                st.setDefaultBufferSize(w, h)
            }
        }

        uploadLutIfNeeded()
        uploadFalseColorIfNeeded()

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        drawScene(viewportW, viewportH, overlays = true, testPattern = !hasRealSource())

        frameCounter++
        // 示波器分两帧：本帧只画到小 FBO，下一帧再读回。
        // 同一帧画完立刻 glReadPixels 会强制等 GPU 跑完整条流水线，导致掉帧。
        if (histPending) {
            readScopePixels()
        } else if (scopeProcessor.wanted && frameCounter % SCOPE_FRAME_INTERVAL == 0) {
            drawScopePass()
        }

        // 帧率统计（供 HUD 显示，帮助判断采集卡实际出帧能力）
        fpsFrameCount++
        val nowNanos = System.nanoTime()
        if (fpsWindowStartNanos == 0L) fpsWindowStartNanos = nowNanos
        if (fpsFrameCount >= 30) {
            val elapsed = nowNanos - fpsWindowStartNanos
            if (elapsed > 0L) {
                onFps(fpsFrameCount * 1_000_000_000f / elapsed)
            }
            fpsFrameCount = 0
            fpsWindowStartNanos = nowNanos
        }
    }

    /** 已应用的 swap interval，-1 表示尚未应用 */
    private var appliedSwapInterval = -1

    /** 按「低延迟模式」开关同步 EGL swap interval（0 = 不等 vsync） */
    private fun applySwapInterval(force: Boolean) {
        val want = if (settings.lowLatency) 0 else 1
        if (!force && want == appliedSwapInterval) return
        runCatching {
            val display = EGL14.eglGetCurrentDisplay()
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglSwapInterval(display, want)
                appliedSwapInterval = want
            }
        }
    }

    /** 采集卡是否已连接（由 Activity 维护） */
    @Volatile
    var sourceConnected: Boolean = false

    /** 预览旋转（90° 的倍数）：系统相机需要，UVC 恒为 0 */
    @Volatile
    var quarterTurns: Int = 0

    /** 是否左右镜像（系统相机需要，UVC 恒为 false） */
    @Volatile
    var mirror: Boolean = false

    /**
     * 变换矩阵里已经包含的旋转（系统相机 = 传感器方向）。只影响宽高比：
     * 画面经矩阵后已转过这么多个 90°，与 [quarterTurns] 合计为奇数时宽高互换。
     */
    @Volatile
    var contentQuarterTurns: Int = 0

    private fun hasRealSource(): Boolean = sourceConnected

    /** 画面在屏幕上的矩形 [x, y, w, h]（GL 坐标，原点在左下），用于把触摸点换算成画面坐标 */
    @Volatile
    var displayRect: IntArray = intArrayOf(0, 0, 1, 1)
        private set

    // ---------------------------------------------------------------- drawing

    /**
     * @param overlays 是否叠加伪色/斑马/峰值/网格（示波器统计时关闭）
     * @param fill 铺满目标、不做 letterbox（示波器统计时避免黑边污染数据）
     * @param lut 是否允许套 LUT（示波器可选测 LUT 前的原始信号）
     */
    private fun drawScene(
        targetW: Int,
        targetH: Int,
        overlays: Boolean,
        testPattern: Boolean,
        fill: Boolean = false,
        lut: Boolean = true,
    ) {
        val prog = program ?: return
        val vp = if (fill) intArrayOf(0, 0, targetW, targetH) else computeViewport(targetW, targetH)
        if (overlays) displayRect = vp
        GLES20.glViewport(vp[0], vp[1], vp[2], vp[3])

        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        prog.use()

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glUniform1i(uSource, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, if (lutTextureId != 0) lutTextureId else 0)
        GLES20.glUniform1i(uLut, 1)

        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, falseColorTextureId)
        GLES20.glUniform1i(uFalseColor, 2)
        val falseColorOn = overlays && settings.falseColor && falseColorTextureId != 0
        GLES20.glUniform1f(uFalseColorOn, if (falseColorOn) 1f else 0f)
        GLES20.glUniform1f(
            uFalseColorSource,
            if (settings.falseColorScale == FalseColor.Scale.SLOG3_STOPS) 1f else 0f,
        )

        GLES20.glUniform1f(
            uLutEnabled,
            if (lut && settings.lutEnabled && lutTextureId != 0) 1f else 0f,
        )
        GLES20.glUniform1f(uLutSizeLoc, uLutSize)
        GLES20.glUniform1f(uLutStrideLoc, uLutStride)
        GLES20.glUniform1f(uLutDimLoc, uLutDim)
        GLES20.glUniform1f(uLutTilesLoc, uLutTiles)

        GLES20.glUniform1f(uPeaking, if (overlays && settings.peaking) 1f else 0f)
        GLES20.glUniform1f(uPeakingThreshold, settings.peakingThreshold)
        GLES20.glUniform1f(uZebra, if (overlays && settings.zebra) 1f else 0f)
        GLES20.glUniform1f(uZebraThreshold, settings.zebraThreshold)
        GLES20.glUniform1f(uGrid, if (overlays && settings.grid) 1f else 0f)
        GLES20.glUniform1f(uSafeArea, if (overlays && settings.safeArea) 1f else 0f)
        GLES20.glUniform1f(uDesqueeze, settings.desqueeze.coerceAtLeast(1.0f))
        GLES20.glUniform2f(uTexel, 1f / previewWidth, 1f / previewHeight)
        // 网格用屏幕像素坐标绘制，必须传入视口实际矩形（letterbox 时会偏移）
        GLES20.glUniform2f(uVideoPixels, vp[2].toFloat(), vp[3].toFloat())
        GLES20.glUniform2f(uVideoOrigin, vp[0].toFloat(), vp[1].toFloat())
        GLES20.glUniform1f(uTestPattern, if (testPattern) 1f else 0f)
        GLES20.glUniform1f(uQuarterTurns, quarterTurns.toFloat())
        GLES20.glUniform1f(uMirror, if (mirror) 1f else 0f)

        val pos = quadPositions ?: return
        val tex = quadTexCoords ?: return

        GLES20.glEnableVertexAttribArray(aPosition)
        GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, 0, pos)
        GLES20.glEnableVertexAttribArray(aTexCoord)
        GLES20.glVertexAttribPointer(aTexCoord, 2, GLES20.GL_FLOAT, false, 0, tex)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(aPosition)
        GLES20.glDisableVertexAttribArray(aTexCoord)
    }

    /** 按视频宽高比做 letterbox，返回视口矩形 [x, y, w, h] */
    private fun computeViewport(targetW: Int, targetH: Int): IntArray {
        val videoAspect = if ((quarterTurns + contentQuarterTurns) % 2 == 1) {
            previewHeight.toFloat() / previewWidth.toFloat()
        } else {
            previewWidth.toFloat() / previewHeight.toFloat()
        }
        val viewAspect = targetW.toFloat() / targetH.toFloat()
        val vpW: Int
        val vpH: Int
        if (videoAspect > viewAspect) {
            vpW = targetW
            vpH = (targetW / videoAspect).toInt().coerceAtLeast(1)
        } else {
            vpH = targetH
            vpW = (targetH * videoAspect).toInt().coerceAtLeast(1)
        }
        return intArrayOf((targetW - vpW) / 2, (targetH - vpH) / 2, vpW, vpH)
    }

    // ---------------------------------------------------------------- scopes

    /** 上一帧已画好示波器 FBO、等待读回 */
    private var histPending = false

    private fun drawScopePass() {
        ensureHistTarget()
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, histFbo)
        drawScene(
            histW,
            histH,
            overlays = false,
            testPattern = !hasRealSource(),
            fill = true,
            lut = !settings.scopesPreLut,
        )
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        histPending = true
        // RENDERMODE_WHEN_DIRTY：确保下一帧会来，把结果读回
        requestRender()
    }

    private fun readScopePixels() {
        histPending = false
        if (histFbo == 0) return
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, histFbo)
        histPixels.rewind()
        GLES20.glReadPixels(
            0, 0, histW, histH,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, histPixels,
        )
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

        scopeProcessor.offer(histPixels, histW, histH)
    }

    private fun ensureHistTarget() {
        // 上传/建纹理固定用一个着色器不采样的单元，避免把 2D 纹理绑到 OES 所在的单元 0
        // 或伪色单元 2 上（部分 GPU 驱动下同单元混绑会采样出错）
        GLES20.glActiveTexture(UPLOAD_TEXTURE_UNIT)
        if (histFbo != 0 && histTex != 0) return
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        histTex = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, histTex)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, histW, histH, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null,
        )
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val fboIds = IntArray(1)
        GLES20.glGenFramebuffers(1, fboIds, 0)
        histFbo = fboIds[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, histFbo)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, histTex, 0,
        )
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    // ---------------------------------------------------------------- false color

    private fun uploadFalseColorIfNeeded() {
        // 上传/建纹理固定用一个着色器不采样的单元，避免把 2D 纹理绑到 OES 所在的单元 0
        // 或伪色单元 2 上（部分 GPU 驱动下同单元混绑会采样出错）
        GLES20.glActiveTexture(UPLOAD_TEXTURE_UNIT)
        val scale = settings.falseColorScale
        if (scale == uploadedFalseColorScale && falseColorTextureId != 0) return
        if (falseColorTextureId == 0) falseColorTextureId = create2dTexture()
        val table = FalseColor.buildTable(scale)
        val pixels = ByteBuffer.allocateDirect(table.size)
            .order(ByteOrder.nativeOrder())
            .apply {
                put(table)
                position(0)
            }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, falseColorTextureId)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA,
            FalseColor.TABLE_SIZE, 1, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE,
            pixels,
        )
        // 色带边界要硬切，用最近邻
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
        uploadedFalseColorScale = scale
    }

    // ---------------------------------------------------------------- LUT

    private fun uploadLutIfNeeded() {
        // 上传/建纹理固定用一个着色器不采样的单元，避免把 2D 纹理绑到 OES 所在的单元 0
        // 或伪色单元 2 上（部分 GPU 驱动下同单元混绑会采样出错）
        GLES20.glActiveTexture(UPLOAD_TEXTURE_UNIT)
        val lut = lutProvider() ?: return
        if (lut === uploadedLut && lutTextureId != 0) return

        val atlas = lut.packAtlas()
        if (lutTextureId == 0) {
            lutTextureId = create2dTexture()
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTextureId)
        // glTexImage2D 要求 direct Buffer：堆上的 ByteArray/ByteBuffer.wrap 会抛
        // "Buffer is not direct"，必须拷进 allocateDirect 的缓冲区
        val pixels = ByteBuffer.allocateDirect(atlas.pixels.size)
            .order(ByteOrder.nativeOrder())
            .apply {
                put(atlas.pixels)
                position(0)
            }
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA,
            atlas.width, atlas.height, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE,
            pixels,
        )
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        uLutSize = atlas.lutSize.toFloat()
        uLutStride = (atlas.lutSize + 2).toFloat()
        uLutDim = atlas.width.toFloat()
        uLutTiles = atlas.tilesPerRow.toFloat()
        uploadedLut = lut
    }

    // ---------------------------------------------------------------- helpers

    private fun cacheUniforms(prog: GlProgram) {
        uSource = prog.uniform("uSource")
        uTexMatrix = prog.uniform("uTexMatrix")
        uLut = prog.uniform("uLut")
        uLutEnabled = prog.uniform("uLutEnabled")
        uLutSizeLoc = prog.uniform("uLutSize")
        uLutStrideLoc = prog.uniform("uLutStride")
        uLutDimLoc = prog.uniform("uLutDim")
        uLutTilesLoc = prog.uniform("uLutTiles")
        uPeaking = prog.uniform("uPeaking")
        uPeakingThreshold = prog.uniform("uPeakingThreshold")
        uZebra = prog.uniform("uZebra")
        uZebraThreshold = prog.uniform("uZebraThreshold")
        uGrid = prog.uniform("uGrid")
        uSafeArea = prog.uniform("uSafeArea")
        uDesqueeze = prog.uniform("uDesqueeze")
        uTexel = prog.uniform("uTexel")
        uVideoPixels = prog.uniform("uVideoPixels")
        uVideoOrigin = prog.uniform("uVideoOrigin")
        uTestPattern = prog.uniform("uTestPattern")
        uQuarterTurns = prog.uniform("uQuarterTurns")
        uMirror = prog.uniform("uMirror")
        uFalseColor = prog.uniform("uFalseColor")
        uFalseColorOn = prog.uniform("uFalseColorOn")
        uFalseColorSource = prog.uniform("uFalseColorSource")
        aPosition = prog.attrib("aPosition")
        aTexCoord = prog.attrib("aTexCoord")
    }

    private fun createOesTexture(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, ids[0])
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE,
        )
        return ids[0]
    }

    private fun create2dTexture(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return ids[0]
    }

    private fun floatBuffer(values: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(values.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(values)
                position(0)
            }

    companion object {
        /** 只用于上传/建纹理的纹理单元（着色器只采样 0/1/2） */
        private const val UPLOAD_TEXTURE_UNIT = GLES20.GL_TEXTURE3
        /** 示波器每隔几帧统计一次（30fps 时约 10 次/秒） */
        private const val SCOPE_FRAME_INTERVAL = 3
    }
}
