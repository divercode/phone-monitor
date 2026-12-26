package com.phonemonitor.monitor.ptp

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.phonemonitor.monitor.uvc.FrameSource
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 索尼相机 Type-C PTP 实时取景输入源（相机 USB 连接模式 = 电脑遥控 / PC Remote）。
 *
 * 两条线程流水线：
 *   取帧线程：发现相机 → USB 授权 → OpenSession → SDIO 握手 → 循环 GetObject(0xFFFFC002)
 *   解码线程：JPEG 解码（复用 Bitmap）→ 画到渲染器的 SurfaceTexture
 * USB 传下一帧的同时解码上一帧；解码跟不上时丢旧帧，保证显示的总是最新画面（低延迟优先）。
 *
 * 画到 SurfaceTexture（而不是新开 GL 2D 纹理路径）的好处：渲染层完全不变，
 * LUT / 峰值 / 斑马 / 网格 / 直方图 / 帧率统计全部直接复用。
 *
 * 断线、超时、相机未就绪都会自动重连；任何退出路径都会 CloseSession，避免相机卡死；
 * 传输中途出错后下一次连接先复位 USB 管道。
 *
 * 相机控制（[CameraControl]）：命令排队，由取帧线程在两帧之间执行（同一条 USB 管道
 * 不能并发事务）；每 [PROPS_REFRESH_MS] 读一次全部属性，推给界面显示 ISO/快门/光圈等。
 */
class PtpFrameSource(context: Context) : FrameSource, CameraControl {

    private val appContext = context.applicationContext
    private val usbManager = appContext.getSystemService(Context.USB_SERVICE) as UsbManager

    @Volatile
    private var callback: FrameSource.Callback? = null

    @Volatile
    private var surfaceTexture: SurfaceTexture? = null

    /**
     * 每次 start/stop 都换一代；工作线程只在自己那一代有效时继续。
     * 这样 stop 后马上 start（例如诊断结束恢复取流）时，旧线程不会"复活"和新线程抢相机。
     */
    private val generation = AtomicInteger()
    private var worker: Thread? = null

    private val commands = LinkedBlockingQueue<CameraCommand>()

    @Volatile
    override var cameraStateListener: ((CameraState) -> Unit)? = null

    /** 取景画质：[LiveViewQuality.AUTO] / HIGH_QUALITY / STANDARD，改动随时生效 */
    @Volatile
    var qualityMode: Int = LiveViewQuality.AUTO

    /** 拍照自动导入；null = 不导入 */
    @Volatile
    var photoListener: PhotoListener? = null

    override fun send(command: CameraCommand) {
        // 积压太多说明相机没响应，丢掉旧的，只保留最近的操作
        while (commands.size >= MAX_PENDING_COMMANDS) commands.poll()
        commands.offer(command)
    }

    private fun publish(gen: Int, state: CameraState) {
        if (alive(gen)) cameraStateListener?.invoke(state)
    }

    override fun start(callback: FrameSource.Callback) {
        this.callback = callback
        if (worker != null) return
        val gen = generation.incrementAndGet()
        callback.onStatus(FrameSource.Status.WAITING, "等待索尼相机（USB 模式 = 电脑遥控）…")
        worker = Thread({ loop(gen) }, "PtpFrameSource").apply { start() }
    }

    override fun attach(surfaceTexture: SurfaceTexture) {
        this.surfaceTexture = surfaceTexture
    }

    /**
     * 不阻塞主线程、也不 interrupt（避免打断进行中的 USB 事务导致管道错位）：
     * 旧线程在当前帧结束后发现代数变了就自行 CloseSession 退出；
     * 新会话会等旧会话释放 [SESSION_LOCK]。
     */
    override fun stop() {
        generation.incrementAndGet()
        worker = null
    }

    override fun release() {
        stop()
        callback = null
        surfaceTexture = null
    }

    private fun alive(gen: Int) = generation.get() == gen

    // ---------------------------------------------------------------- 取帧线程

    private fun loop(gen: Int) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
        var permissionAsked = false
        var needReset = false
        while (alive(gen)) {
            try {
                val device = SonyPtpSession.findSonyDevice(usbManager)
                if (device == null) {
                    // 拔掉后重新插上要能再次弹权限框
                    permissionAsked = false
                    status(gen, FrameSource.Status.WAITING, "等待索尼相机（USB 模式 = 电脑遥控）…")
                    pause(gen, 1000)
                    continue
                }
                if (!usbManager.hasPermission(device)) {
                    if (!permissionAsked) {
                        permissionAsked = true
                        status(gen, FrameSource.Status.WAITING, "请在弹窗中允许访问相机 USB")
                        SonyPtpSession.requestPermission(appContext, usbManager, device)
                    } else {
                        status(gen, FrameSource.Status.ERROR, "未获得 USB 权限（拔插相机可再次请求）")
                    }
                    pause(gen, 500)
                    continue
                }
                synchronized(SESSION_LOCK) {
                    if (alive(gen)) {
                        val reset = needReset
                        needReset = false
                        needReset = !runSession(gen, device, reset)
                    }
                }
                pause(gen, RECONNECT_DELAY_MS)
            } catch (t: Throwable) {
                Log.e(TAG, "ptp loop", t)
                needReset = true
                status(gen, FrameSource.Status.ERROR, "PTP 错误：${t.message}，正在重连…")
                pause(gen, RECONNECT_DELAY_MS)
            }
        }
        Log.i(TAG, "worker gen=$gen exit")
    }

    /** 返回 true = 正常结束；false = 传输中途出错（下次连接需要复位 USB 管道） */
    private fun runSession(gen: Int, device: UsbDevice, reset: Boolean): Boolean {
        status(gen, FrameSource.Status.WAITING, "正在连接索尼相机…")
        val session = SonyPtpSession.open(usbManager, device, ::log, reset) ?: run {
            status(gen, FrameSource.Status.ERROR, "无法打开相机 USB 接口（被占用？）")
            return true
        }
        try {
            if (!session.openSession(::log)) {
                status(gen, FrameSource.Status.ERROR, "相机拒绝 PTP 会话：确认 USB 模式 = 电脑遥控")
                return true
            }
            session.getDeviceInfo(::log)
            if (!session.handshake(::log)) {
                status(gen, FrameSource.Status.ERROR, "索尼握手失败：确认 USB 模式 = 电脑遥控")
                return true
            }
            session.startEventPump(::log)
            commands.clear() // 上一次连接时排队、没来得及执行的命令作废
            val controller = SonyCameraController(session, ::log)
            // 传输异常不能吞掉：端点 STALL 后这个会话已经不可用，要抛出去复位重连
            if (controller.refresh()) {
                log("读到 ${controller.props.size} 个相机属性")
                publish(gen, controller.state)
            } else {
                log("读取相机属性失败（不影响取景，控制功能不可用）")
            }
            status(gen, FrameSource.Status.WAITING, "已连接，等待实时取景…")
            streamFrames(gen, session, controller)
            return true
        } catch (t: Throwable) {
            Log.e(TAG, "session failed", t)
            status(gen, FrameSource.Status.ERROR, "相机连接中断：${t.message}，正在重连…")
            return false
        } finally {
            session.close()
            log("会话已关闭")
            publish(gen, CameraState.DISCONNECTED)
        }
    }

    private class Frame(val buffer: ByteArray, val offset: Int, val length: Int)

    private fun streamFrames(gen: Int, session: SonyPtpSession, controller: SonyCameraController) {
        // 3 块轮转缓冲：1 块在 USB 收、1 块排队、1 块在解码
        val free = LinkedBlockingQueue<ByteArray>()
        repeat(BUFFER_COUNT) { free.add(ByteArray(INITIAL_BUFFER_BYTES)) }
        val ready = ArrayBlockingQueue<Frame>(1)
        val stopDecoder = AtomicBoolean(false)
        val stats = Stats()
        val decoder = Thread(
            { decodeLoop(gen, free, ready, stopDecoder, stats) },
            "PtpDecoder",
        ).apply { start() }

        var failures = 0
        var failingSince = 0L
        var lastRefresh = SystemClock.elapsedRealtime()
        val photos = PhotoReceiver(session, controller, ::log)
        val quality = LiveViewQuality(session, controller, ::log)
        logProps(controller, SonyProps.LIVE_VIEW_QUALITY, SonyProps.STILL_DESTINATION, SonyProps.OBJECT_IN_MEMORY)
        try {
            while (alive(gen)) {
                val photosBefore = photos.receivedCount
                lastRefresh = serviceControls(gen, controller, photos, lastRefresh)
                // 刚拍完相机会停几秒取景（存卡 / 自动检视），不算断流，重新计时
                if (photos.receivedCount != photosBefore) failures = 0
                quality.update(qualityMode, stats.overloadedSeconds.get())
                stats.quality = controller.props[SonyProps.LIVE_VIEW_QUALITY]?.current
                var taken: ByteArray? = null
                val t0 = SystemClock.elapsedRealtimeNanos()
                val resp = session.getLiveViewObject { size ->
                    var b = free.poll(FREE_WAIT_MS, TimeUnit.MILLISECONDS)
                    if (b == null || b.size < size) {
                        // 解码卡住或帧变大：换一块更大的（多留余量，避免反复扩容）
                        b = ByteArray(size + size / 4 + 4096)
                    }
                    taken = b
                    b
                }
                val data = resp.data
                val range = if (resp.code == SonyPtpSession.RESPONSE_OK && data != null) {
                    SonyLiveView.locateJpeg(data, resp.dataLength)
                } else {
                    null
                }
                if (data == null || range == null) {
                    taken?.let { free.offer(it) }
                    failures++
                    if (failures == 1) failingSince = SystemClock.elapsedRealtime()
                    if (failures == 1 || failures % 20 == 0) {
                        log(
                            "取景帧无效 响应=0x${SonyPtpSession.hex(resp.code)}" +
                                "（${SonyPtpSession.responseHint(resp.code)}）" +
                                " 数据 ${resp.dataLength} 字节",
                        )
                    }
                    // 连续失败的判定按时间算：0x200F 只等 20ms，按次数会过早判定为断流
                    if (failures >= MAX_CONSECUTIVE_FAILURES &&
                        SystemClock.elapsedRealtime() - failingSince >= MAX_FAILING_MS
                    ) {
                        status(gen, FrameSource.Status.ERROR, "相机不出实时取景，正在重连…")
                        return
                    }
                    pause(gen, retryDelayMs(resp.code))
                    continue
                }
                failures = 0
                stats.fetchNanos.addAndGet(SystemClock.elapsedRealtimeNanos() - t0)
                stats.fetchCount.incrementAndGet()
                stats.bytes.addAndGet(range.length.toLong())

                // 只保留最新一帧：解码没跟上就丢掉排队的旧帧
                ready.poll()?.let {
                    free.offer(it.buffer)
                    stats.dropped.incrementAndGet()
                }
                ready.offer(Frame(data, range.offset, range.length))
            }
        } finally {
            stopDecoder.set(true)
            decoder.join(2000)
        }
    }

    /**
     * 两帧之间执行排队的控制命令，并定时刷新相机属性。返回新的「上次刷新时间」。
     * USB 传输异常照常抛出（会话重连）；属性解析失败只影响显示。
     */
    private fun serviceControls(
        gen: Int,
        controller: SonyCameraController,
        photos: PhotoReceiver,
        lastRefresh: Long,
    ): Long {
        var executed = false
        while (alive(gen)) {
            val command = commands.poll() ?: break
            controller.execute(command)
            executed = true
        }
        val now = SystemClock.elapsedRealtime()
        if (!executed && now - lastRefresh < PROPS_REFRESH_MS) return lastRefresh
        if (!executed) controller.refresh() // execute 里已经刷新过
        publish(gen, controller.state)
        photoListener?.let { listener -> photos.poll(listener) { alive(gen) } }
        return now
    }

    // ---------------------------------------------------------------- 解码线程

    private class Stats {
        val fetchNanos = AtomicLong()
        val fetchCount = AtomicInteger()
        val bytes = AtomicLong()
        val dropped = AtomicInteger()
        val overloadedSeconds = AtomicInteger()

        @Volatile
        var quality: Long? = null
    }

    private fun decodeLoop(
        gen: Int,
        free: LinkedBlockingQueue<ByteArray>,
        ready: ArrayBlockingQueue<Frame>,
        stop: AtomicBoolean,
        stats: Stats,
    ) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
        // 两个 Bitmap 乒乓复用：画 A 的同时下一帧解码进 B，避免每帧分配 ~3MB 引发 GC 卡顿
        val bitmaps = arrayOfNulls<Bitmap>(2)
        var index = 0
        var lastW = 0
        var lastH = 0
        var decodeNanos = 0L
        var decoded = 0
        var windowStart = SystemClock.elapsedRealtime()
        try {
            while (!stop.get() && alive(gen)) {
                val frame = ready.poll(200, TimeUnit.MILLISECONDS) ?: continue
                val t0 = SystemClock.elapsedRealtimeNanos()
                val bitmap = try {
                    decode(frame, bitmaps[index])
                } finally {
                    free.offer(frame.buffer)
                }
                if (bitmap == null) continue
                if (bitmaps[index] !== bitmap) {
                    bitmaps[index]?.recycle()
                    bitmaps[index] = bitmap
                }
                index = index xor 1

                if (bitmap.width != lastW || bitmap.height != lastH) {
                    lastW = bitmap.width
                    lastH = bitmap.height
                    surfaceTexture?.setDefaultBufferSize(lastW, lastH)
                    callback?.onPreviewSize(lastW, lastH)
                    status(gen, FrameSource.Status.CONNECTED, "索尼 PTP 实时取景 ${lastW}x$lastH")
                }
                draw(bitmap)
                decodeNanos += SystemClock.elapsedRealtimeNanos() - t0
                decoded++

                // 每秒把 USB/解码耗时写进状态栏，真机排查延迟时一眼看出瓶颈
                val now = SystemClock.elapsedRealtime()
                if (now - windowStart >= 1000 && decoded > 0) {
                    val fetches = stats.fetchCount.getAndSet(0)
                    val fetchMs = if (fetches > 0) stats.fetchNanos.getAndSet(0) / 1e6 / fetches else 0.0
                    val kb = if (fetches > 0) stats.bytes.getAndSet(0) / 1024.0 / fetches else 0.0
                    val dropped = stats.dropped.getAndSet(0)
                    val decodeMs = decodeNanos / 1e6 / decoded
                    if (maxOf(fetchMs, decodeMs) > LiveViewQuality.FRAME_BUDGET_MS) {
                        stats.overloadedSeconds.incrementAndGet()
                    } else {
                        stats.overloadedSeconds.set(0)
                    }
                    status(
                        gen,
                        FrameSource.Status.CONNECTED,
                        String.format(
                            Locale.US,
                            "索尼 PTP %dx%d%s · USB %.0fms · 解码 %.0fms · %.0fKB%s",
                            lastW, lastH, LiveViewQuality.label(stats.quality), fetchMs, decodeMs, kb,
                            if (dropped > 0) " · 丢$dropped" else "",
                        ),
                    )
                    decodeNanos = 0
                    decoded = 0
                    windowStart = now
                }
            }
        } catch (_: InterruptedException) {
            // 退出
        } catch (t: Throwable) {
            Log.e(TAG, "decoder", t)
        } finally {
            releaseSurface()
            bitmaps.forEach { it?.recycle() }
        }
    }

    /** 尽量解码进 [reuse]（inBitmap）；尺寸不合适或失败时退回新分配 */
    private fun decode(frame: Frame, reuse: Bitmap?): Bitmap? {
        val options = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = true
            inBitmap = reuse?.takeIf { !it.isRecycled }
        }
        val first = try {
            BitmapFactory.decodeByteArray(frame.buffer, frame.offset, frame.length, options)
        } catch (_: IllegalArgumentException) {
            null
        }
        if (first != null || options.inBitmap == null) return first
        options.inBitmap = null
        return BitmapFactory.decodeByteArray(frame.buffer, frame.offset, frame.length, options)
    }

    // ---------------------------------------------------------------- surface（仅解码线程访问）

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

    @Synchronized
    private fun status(gen: Int, status: FrameSource.Status, message: String) {
        if (!alive(gen)) return
        val key = "$status|$message"
        if (key == lastStatus) return
        lastStatus = key
        callback?.onStatus(status, message)
    }

    private fun log(message: String) = Log.i(TAG, message)

    /** 连接时记下几个关键属性的当前值和可选值，方便对照不同机身 */
    private fun logProps(controller: SonyCameraController, vararg codes: Int) {
        for (code in codes) {
            val p = controller.props[code]
            log(
                "属性 0x${SonyPtpSession.hex(code)}：" +
                    if (p == null) "无" else "当前 ${p.current}，可选 ${p.values.joinToString()}，可写 ${p.writable}",
            )
        }
    }

    /** 分段睡眠，stop 后最多 100ms 就能退出 */
    private fun pause(gen: Int, ms: Long) {
        var left = ms
        while (left > 0 && alive(gen)) {
            val step = minOf(left, 100L)
            SystemClock.sleep(step)
            left -= step
        }
    }

    companion object {
        private const val TAG = "PtpCameraSource"
        private const val RECONNECT_DELAY_MS = 1500L
        private const val MAX_CONSECUTIVE_FAILURES = 60
        /** 拍照后相机可能 6 秒以上不出取景（真机实测），太短会误判断流；真断线会直接抛异常，不靠它 */
        private const val MAX_FAILING_MS = 12_000L

        /**
         * 取帧失败后的等待（与 libgphoto2 一致）：0x2009 对象句柄无效 = 这一帧还没生成，等 50ms；
         * 0x200F 拒绝访问 = 取得太快，等 20ms；其他错误等 100ms。
         */
        internal fun retryDelayMs(code: Int): Long = when (code) {
            0x2009 -> 50L
            0x200F -> 20L
            else -> 100L
        }
        private const val BUFFER_COUNT = 3
        private const val INITIAL_BUFFER_BYTES = 512 * 1024
        private const val FREE_WAIT_MS = 300L
        private const val PROPS_REFRESH_MS = 500L
        private const val MAX_PENDING_COMMANDS = 8

        const val SONY_VENDOR_ID = SonyPtpSession.SONY_VENDOR_ID

        /** 同一时刻只允许一个 PTP 会话（取流与诊断共用），保证旧会话 CloseSession 后再开新的 */
        val SESSION_LOCK = Any()
    }
}
