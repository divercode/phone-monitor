package com.phonemonitor.monitor.ptp

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.usb.UsbManager
import android.util.Log
import android.view.Surface
import com.phonemonitor.monitor.uvc.FrameSource

/**
 * 索尼相机 Type-C PTP 实时取景输入源（相机 USB 连接模式 = 电脑遥控 / PC Remote）。
 *
 * 工作线程循环：发现相机 → USB 授权 → OpenSession → SDIO 握手
 *   → GetObject(0xFFFFC002) 取实时取景 JPEG → 解码 → 画到渲染器的 SurfaceTexture。
 *
 * 画到 SurfaceTexture（而不是新开 GL 2D 纹理路径）的好处：渲染层完全不变，
 * LUT / 峰值 / 斑马 / 网格 / 直方图 / 帧率统计全部直接复用。
 *
 * 实时取景带相机当前 Picture Profile（含 S-Log3），分辨率/帧率由相机决定。
 * 断线、超时、相机未就绪都会自动重连；任何退出路径都会 CloseSession，避免相机卡死。
 */
class PtpFrameSource(context: Context) : FrameSource {

    private val appContext = context.applicationContext
    private val usbManager = appContext.getSystemService(Context.USB_SERVICE) as UsbManager

    @Volatile
    private var callback: FrameSource.Callback? = null

    @Volatile
    private var surfaceTexture: SurfaceTexture? = null

    @Volatile
    private var running = false
    private var worker: Thread? = null

    override fun start(callback: FrameSource.Callback) {
        this.callback = callback
        if (running) return
        running = true
        callback.onStatus(FrameSource.Status.WAITING, "等待索尼相机（USB 模式 = 电脑遥控）…")
        worker = Thread({ loop() }, "PtpFrameSource").apply { start() }
    }

    override fun attach(surfaceTexture: SurfaceTexture) {
        this.surfaceTexture = surfaceTexture
    }

    /** 不阻塞主线程：工作线程退出时自己 CloseSession；新会话会等旧会话释放 [SESSION_LOCK] */
    override fun stop() {
        running = false
        worker?.interrupt()
        worker = null
    }

    override fun release() {
        stop()
        callback = null
        surfaceTexture = null
    }

    // ---------------------------------------------------------------- worker

    private fun loop() {
        var permissionAsked = false
        while (running) {
            try {
                val device = SonyPtpSession.findSonyDevice(usbManager)
                if (device == null) {
                    status(FrameSource.Status.WAITING, "等待索尼相机（USB 模式 = 电脑遥控）…")
                    sleep(1000)
                    continue
                }
                if (!usbManager.hasPermission(device)) {
                    if (!permissionAsked) {
                        permissionAsked = true
                        status(FrameSource.Status.WAITING, "请在弹窗中允许访问相机 USB")
                        SonyPtpSession.requestPermission(appContext, usbManager, device)
                    } else {
                        status(FrameSource.Status.ERROR, "未获得 USB 权限（重插相机可再次请求）")
                        if (usbManager.deviceList.values.none { it.deviceName == device.deviceName }) {
                            permissionAsked = false
                        }
                    }
                    sleep(500)
                    continue
                }
                synchronized(SESSION_LOCK) {
                    if (running) runSession(device)
                }
                if (running) sleep(RECONNECT_DELAY_MS)
            } catch (_: InterruptedException) {
                break
            } catch (t: Throwable) {
                Log.e(TAG, "ptp loop", t)
                status(FrameSource.Status.ERROR, "PTP 错误：${t.message}")
                if (!sleepQuietly(RECONNECT_DELAY_MS)) break
            }
        }
        releaseSurface()
    }

    private fun runSession(device: android.hardware.usb.UsbDevice) {
        status(FrameSource.Status.WAITING, "正在连接索尼相机…")
        val session = SonyPtpSession.open(usbManager, device, ::log) ?: run {
            status(FrameSource.Status.ERROR, "无法打开相机 USB 接口（被占用？）")
            return
        }
        try {
            if (!session.openSession(::log)) {
                status(FrameSource.Status.ERROR, "相机拒绝 PTP 会话：确认 USB 模式 = 电脑遥控")
                return
            }
            session.getDeviceInfo(::log)
            if (!session.handshake(::log)) {
                status(FrameSource.Status.ERROR, "索尼握手失败：确认 USB 模式 = 电脑遥控")
                return
            }
            runCatching { session.liveViewStatus() }.onSuccess { resp ->
                log(
                    "LIVE_VIEW_STATUS(0xD221) 响应=0x${SonyPtpSession.hex(resp.code)} 数据=" +
                        (resp.data?.joinToString(" ") { "%02X".format(it) } ?: "无"),
                )
            }
            status(FrameSource.Status.WAITING, "已连接，等待实时取景…")
            streamFrames(session)
        } finally {
            session.close()
            log("会话已关闭")
        }
    }

    private fun streamFrames(session: SonyPtpSession) {
        var failures = 0
        var lastW = 0
        var lastH = 0
        var previous: Bitmap? = null
        val options = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        try {
            while (running) {
                val resp = session.getLiveViewObject()
                val data = resp.data
                val range = if (resp.code == SonyPtpSession.RESPONSE_OK && data != null) {
                    SonyLiveView.locateJpeg(data)
                } else {
                    null
                }
                val bitmap = if (data != null && range != null) {
                    BitmapFactory.decodeByteArray(data, range.offset, range.length, options)
                } else {
                    null
                }
                if (bitmap == null) {
                    failures++
                    if (failures == 1 || failures % 20 == 0) {
                        log(
                            "取景帧无效 响应=0x${SonyPtpSession.hex(resp.code)}" +
                                "（${SonyPtpSession.responseHint(resp.code)}）" +
                                " 数据 ${data?.size ?: 0} 字节",
                        )
                    }
                    if (failures >= MAX_CONSECUTIVE_FAILURES) {
                        status(FrameSource.Status.ERROR, "相机不出实时取景，正在重连…")
                        return
                    }
                    sleep(100)
                    continue
                }
                failures = 0

                if (bitmap.width != lastW || bitmap.height != lastH) {
                    lastW = bitmap.width
                    lastH = bitmap.height
                    surfaceTexture?.setDefaultBufferSize(lastW, lastH)
                    callback?.onPreviewSize(lastW, lastH)
                    status(FrameSource.Status.CONNECTED, "索尼 PTP 实时取景 ${lastW}x$lastH")
                }
                draw(bitmap)
                previous?.recycle()
                previous = bitmap
            }
        } finally {
            previous?.recycle()
        }
    }

    // ---------------------------------------------------------------- surface

    private var surface: Surface? = null
    private var surfaceOwner: SurfaceTexture? = null
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dst = Rect()

    /** 把一帧画到渲染器的 SurfaceTexture，触发 onFrameAvailable → GL 渲染 */
    private fun draw(bitmap: Bitmap) {
        val st = surfaceTexture ?: return
        if (st !== surfaceOwner) {
            // GL 上下文重建会换新的 SurfaceTexture，旧 Surface 作废
            releaseSurface()
            st.setDefaultBufferSize(bitmap.width, bitmap.height)
            surface = Surface(st)
            surfaceOwner = st
        }
        val s = surface ?: return
        if (!s.isValid) {
            releaseSurface()
            return
        }
        val canvas: Canvas = runCatching { s.lockHardwareCanvas() }
            .getOrElse { s.lockCanvas(null) }
        try {
            dst.set(0, 0, canvas.width, canvas.height)
            canvas.drawBitmap(bitmap, null, dst, paint)
        } finally {
            s.unlockCanvasAndPost(canvas)
        }
    }

    private fun releaseSurface() {
        runCatching { surface?.release() }
        surface = null
        surfaceOwner = null
    }

    // ---------------------------------------------------------------- helpers

    private var lastStatus: String? = null

    private fun status(status: FrameSource.Status, message: String) {
        if (!running) return
        val key = "$status|$message"
        if (key == lastStatus) return
        lastStatus = key
        callback?.onStatus(status, message)
    }

    private fun log(message: String) = Log.i(TAG, message)

    private fun sleep(ms: Long) = Thread.sleep(ms)

    private fun sleepQuietly(ms: Long): Boolean =
        try {
            Thread.sleep(ms)
            true
        } catch (_: InterruptedException) {
            false
        }

    companion object {
        private const val TAG = "PtpCameraSource"
        private const val RECONNECT_DELAY_MS = 1500L
        private const val MAX_CONSECUTIVE_FAILURES = 60

        /** 同一时刻只允许一个 PTP 会话（取流与诊断共用），保证旧会话 CloseSession 后再开新的 */
        val SESSION_LOCK = Any()
    }
}
