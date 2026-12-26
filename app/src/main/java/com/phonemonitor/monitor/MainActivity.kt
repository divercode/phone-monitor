package com.phonemonitor.monitor

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.TextUtils
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import com.phonemonitor.monitor.BuildConfig
import com.phonemonitor.monitor.camera.SystemCameraSource
import com.phonemonitor.monitor.gl.MonitorRenderer
import com.phonemonitor.monitor.lut.Lut3D
import com.phonemonitor.monitor.lut.LutStore
import com.phonemonitor.monitor.ptp.CameraCommand
import com.phonemonitor.monitor.ptp.CameraControl
import com.phonemonitor.monitor.ptp.CameraState
import com.phonemonitor.monitor.photo.PhotoImporter
import com.phonemonitor.monitor.ptp.PhotoListener
import com.phonemonitor.monitor.ptp.PtpFrameSource
import com.phonemonitor.monitor.ptp.PtpProbe
import com.phonemonitor.monitor.ptp.SonyProps
import com.phonemonitor.monitor.scope.FalseColor
import com.phonemonitor.monitor.scope.ScopeData
import com.phonemonitor.monitor.scope.ScopeOptions
import com.phonemonitor.monitor.scope.ScopeProcessor
import com.phonemonitor.monitor.settings.MonitorSettings
import com.phonemonitor.monitor.ui.FalseColorLegendView
import com.phonemonitor.monitor.ui.HistogramView
import com.phonemonitor.monitor.ui.VectorscopeView
import com.phonemonitor.monitor.ui.WaveformView
import com.phonemonitor.monitor.uvc.FrameSource
import com.phonemonitor.monitor.uvc.UvcCameraSource
import java.util.Locale
import java.io.File

/**
 * 主界面：全屏监看 + LUT + 峰值/斑马/网格/伪色 + 直方图/波形/矢量示波器。
 * UI 全部代码构建，采用「悬浮 HUD + 快捷开关条」布局。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var glView: GLSurfaceView
    private lateinit var renderer: MonitorRenderer
    private lateinit var lutStore: LutStore
    private lateinit var settings: MonitorSettings
    private lateinit var source: FrameSource
    private var latestSurfaceTexture: SurfaceTexture? = null
    private var resumed = false

    private lateinit var topPanel: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private var fpsText: TextView? = null
    private lateinit var histogramView: HistogramView
    private lateinit var waveformView: WaveformView
    private lateinit var vectorscopeView: VectorscopeView
    private lateinit var falseColorLegend: FalseColorLegendView
    private lateinit var scopeColumn: LinearLayout
    private lateinit var bottomScroll: HorizontalScrollView
    private lateinit var scopeProcessor: ScopeProcessor

    // 相机控制（索尼 PTP）
    private lateinit var cameraPanel: LinearLayout
    private lateinit var recButton: TextView
    private val propChips = mutableMapOf<Int, TextView>()
    private lateinit var focusMarker: View
    private var cameraState: CameraState = CameraState.DISCONNECTED

    private lateinit var peakPill: TextView
    private lateinit var zebraPill: TextView
    private lateinit var gridPill: TextView
    private lateinit var histPill: TextView
    private lateinit var latencyPill: TextView
    private lateinit var falseColorPill: TextView
    private lateinit var waveformPill: TextView
    private lateinit var vectorPill: TextView

    @Volatile
    private var currentLut: Lut3D? = null

    private var sourceStarted = false

    private lateinit var photoImporter: PhotoImporter
    private val photoListener = object : PhotoListener {
        override val photoImportEnabled: Boolean get() = settings.photoImport
        override val photoInbox: File get() = photoImporter.inbox

        override fun onPhotoReceived(file: File, name: String) =
            photoImporter.submit(file, name, photoLook())
    }

    @Volatile
    private var destroyed = false

    private val sourceCallback = object : FrameSource.Callback {
        override fun onStatus(status: FrameSource.Status, message: String) {
            runOnUiThread {
                if (destroyed) return@runOnUiThread
                renderer.sourceConnected = status == FrameSource.Status.CONNECTED
                statusText.text = message
                statusDot.backgroundTintList = ColorStateList.valueOf(
                    color(
                        when (status) {
                            FrameSource.Status.CONNECTED -> R.color.status_ok
                            FrameSource.Status.WAITING -> R.color.status_wait
                            FrameSource.Status.ERROR -> R.color.status_err
                        },
                    ),
                )
                if (status != FrameSource.Status.CONNECTED) {
                    fpsText?.text = "--"
                }
                glView.requestRender()
            }
        }

        override fun onPreviewSize(width: Int, height: Int) {
            runOnUiThread {
                if (destroyed) return@runOnUiThread
                renderer.requestedPreviewSize = width to height
                glView.requestRender()
            }
        }

        override fun onOrientation(quarterTurns: Int) {
            runOnUiThread {
                if (destroyed) return@runOnUiThread
                renderer.quarterTurns = quarterTurns
                glView.requestRender()
            }
        }

        override fun onContentRotation(quarterTurns: Int) {
            runOnUiThread {
                if (destroyed) return@runOnUiThread
                renderer.contentQuarterTurns = quarterTurns
                glView.requestRender()
            }
        }

        override fun onMirror(mirror: Boolean) {
            runOnUiThread {
                if (destroyed) return@runOnUiThread
                renderer.mirror = mirror
                glView.requestRender()
            }
        }
    }

    private val lutPicker =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri ?: return@registerForActivityResult
            importLut(uri)
        }

    /** 切换到系统相机前请求 CAMERA 权限 */
    private val cameraPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                settings.inputSource = MonitorSettings.SOURCE_SYSTEM_CAMERA
            } else {
                settings.inputSource = MonitorSettings.SOURCE_UVC
                toast("未授予相机权限，已切回 UVC 采集卡")
            }
            rebuildSource()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemUi()

        settings = MonitorSettings(this)
        // 插上电脑遥控模式的索尼相机拉起本 App 时，直接切到 PTP 输入
        if (isSonyPtpAttach(intent)) settings.inputSource = MonitorSettings.SOURCE_PTP
        lutStore = LutStore(this)
        currentLut = lutStore.selectedName?.let { lutStore.load(it) }

        photoImporter = PhotoImporter(this) { message ->
            runOnUiThread { if (!destroyed) toast(message) }
        }
        photoImporter.resumePending(photoLook())

        source = createSource()
        bindCameraControl()
        scopeProcessor = ScopeProcessor { data ->
            runOnUiThread { if (!destroyed) onScopeData(data) }
        }
        renderer = MonitorRenderer(
            settings = settings,
            lutProvider = { currentLut },
            scopeProcessor = scopeProcessor,
            onSurfaceTextureReady = { st ->
                latestSurfaceTexture = st
                source.attach(st)
            },
            onFps = { fps ->
                runOnUiThread {
                    if (!destroyed) updateFps(fps)
                }
            },
        )

        glView = GLSurfaceView(this).apply {
            setEGLContextClientVersion(2)
            setEGLConfigChooser(8, 8, 8, 8, 0, 0)
            preserveEGLContextOnPause = true
            setRenderer(renderer)
            renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        }
        val gestures = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    if (!touchFocus(e.x, e.y)) toggleHud()
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    toggleHud()
                    return true
                }
            },
        )
        glView.setOnTouchListener { view, event ->
            if (event.action == MotionEvent.ACTION_UP) view.performClick()
            gestures.onTouchEvent(event)
        }
        renderer.requestRender = { glView.requestRender() }

        setContentView(buildRoot())
        statusText.text = getString(R.string.status_waiting)
        refreshPills()
    }

    // ------------------------------------------------------------- lifecycle

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (isSonyPtpAttach(intent) && settings.inputSource != MonitorSettings.SOURCE_PTP) {
            settings.inputSource = MonitorSettings.SOURCE_PTP
            rebuildSource()
            toast("检测到索尼相机（电脑遥控模式），已切换到 Type-C PTP")
        }
    }

    /** USB 插入广播里的设备是不是电脑遥控(PTP)模式的索尼相机 */
    private fun isSonyPtpAttach(intent: Intent?): Boolean {
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return false
        val device: UsbDevice = (
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            }
            ) ?: return false
        if (device.vendorId != PtpFrameSource.SONY_VENDOR_ID) return false
        return (0 until device.interfaceCount).any { device.getInterface(it).interfaceClass == 6 }
    }

    override fun onResume() {
        super.onResume()
        destroyed = false
        resumed = true
        glView.onResume()
        if (!sourceStarted) {
            source.start(sourceCallback)
            sourceStarted = true
        }
    }

    override fun onPause() {
        resumed = false
        if (sourceStarted) {
            source.stop()
            sourceStarted = false
        }
        glView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        destroyed = true
        resumed = false
        (source as? CameraControl)?.cameraStateListener = null
        source.release()
        scopeProcessor.release()
        photoImporter.release()
        super.onDestroy()
    }

    // ------------------------------------------------------------- 输入源

    private fun createSource(): FrameSource =
        when (settings.inputSource) {
            MonitorSettings.SOURCE_PTP ->
                PtpFrameSource(applicationContext).also {
                    it.photoListener = photoListener
                    it.qualityMode = settings.liveViewQuality
                }
            MonitorSettings.SOURCE_SYSTEM_CAMERA ->
                SystemCameraSource(applicationContext, settings.cameraFullFrame)
            else -> UvcCameraSource(this)
        }

    /** 导入照片要套的 LUT：与监看画面一致；监看没开 LUT 或关了「另存」时为 null */
    private fun photoLook(): PhotoImporter.Look? {
        if (!settings.photoLut || !settings.lutEnabled) return null
        val lut = currentLut ?: return null
        return PhotoImporter.Look(lut, lutStore.selectedName ?: "LUT")
    }

    /** 切换输入源；系统相机先检查 CAMERA 权限 */
    private fun selectInputSource(choice: Int) {
        if (choice == MonitorSettings.SOURCE_SYSTEM_CAMERA &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            return
        }
        if (choice == settings.inputSource) return
        settings.inputSource = choice
        rebuildSource()
    }

    private fun showInputSourceDialog(onChanged: () -> Unit) {
        val labels = arrayOf(
            getString(R.string.source_uvc),
            getString(R.string.source_ptp),
            getString(R.string.source_system_camera),
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.btn_input_source)
            .setSingleChoiceItems(labels, settings.inputSource.coerceIn(0, 2)) { dialog, which ->
                dialog.dismiss()
                selectInputSource(which)
                onChanged()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun inputSourceLabel(): String = getString(
        when (settings.inputSource) {
            MonitorSettings.SOURCE_PTP -> R.string.source_ptp
            MonitorSettings.SOURCE_SYSTEM_CAMERA -> R.string.source_system_camera
            else -> R.string.source_uvc
        },
    )

    /** 输入源切换（UVC 采集卡 / 索尼 PTP / 系统相机）：停旧源、建新源、重新挂到同一个 SurfaceTexture */
    private fun rebuildSource() {
        if (sourceStarted) {
            runCatching { source.stop() }
            sourceStarted = false
        }
        runCatching { source.release() }
        renderer.quarterTurns = 0
        renderer.contentQuarterTurns = 0
        renderer.mirror = false
        source = createSource()
        bindCameraControl()
        latestSurfaceTexture?.let { source.attach(it) }
        if (resumed && !destroyed) {
            source.start(sourceCallback)
            sourceStarted = true
        }
        glView.requestRender()
    }

    // ------------------------------------------------------------- UI 构建

    private fun buildRoot(): FrameLayout {
        val root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        root.addView(glView, matchParent())

        // ---- 顶部 HUD：状态灯 + 状态文字 + 帧率 + 图标按钮
        topPanel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = drawable(R.drawable.bg_hud_panel)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        statusDot = View(this).apply {
            background = drawable(R.drawable.status_dot)
            backgroundTintList = ColorStateList.valueOf(color(R.color.status_wait))
        }
        topPanel.addView(statusDot, LinearLayout.LayoutParams(dp(9), dp(9)))

        statusText = TextView(this).apply {
            setTextColor(color(R.color.text_primary))
            textSize = 12f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        topPanel.addView(
            statusText,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(8) },
        )

        val fps = TextView(this).apply {
            text = "--"
            setTextColor(color(R.color.text_secondary))
            textSize = 11f
            background = drawable(R.drawable.bg_chip)
            setPadding(dp(8), dp(3), dp(8), dp(3))
        }
        fpsText = fps
        topPanel.addView(
            fps,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(8) },
        )

        topPanel.addView(
            iconButton(R.drawable.ic_lut, getString(R.string.btn_lut)) { showLutMenu() },
            wrapLp(marginStart = dp(8)),
        )
        topPanel.addView(
            iconButton(R.drawable.ic_settings, getString(R.string.btn_settings)) { showSettings() },
            wrapLp(marginStart = dp(6)),
        )
        topPanel.addView(
            iconButton(R.drawable.ic_visibility, getString(R.string.btn_hide)) { toggleHud() },
            wrapLp(marginStart = dp(6)),
        )

        root.addView(
            topPanel,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.TOP
                setMargins(dp(12), dp(12), dp(12), 0)
            },
        )

        // ---- 底部快捷开关条
        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = drawable(R.drawable.bg_hud_panel)
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        peakPill = togglePill(R.drawable.ic_peak, R.string.toggle_peak, settings.peaking) {
            settings.peaking = it
            glView.requestRender()
        }
        zebraPill = togglePill(R.drawable.ic_zebra, R.string.toggle_zebra, settings.zebra) {
            settings.zebra = it
            glView.requestRender()
        }
        gridPill = togglePill(R.drawable.ic_grid, R.string.toggle_grid, settings.grid) {
            settings.grid = it
            glView.requestRender()
        }
        histPill = togglePill(R.drawable.ic_histogram, R.string.toggle_hist, settings.histogram) {
            settings.histogram = it
            refreshScopeVisibility()
            glView.requestRender()
        }
        falseColorPill = togglePill(R.drawable.ic_false_color, R.string.toggle_false_color, settings.falseColor) {
            settings.falseColor = it
            refreshScopeVisibility()
            glView.requestRender()
        }
        waveformPill = togglePill(R.drawable.ic_waveform, R.string.toggle_waveform, settings.waveform) {
            settings.waveform = it
            refreshScopeVisibility()
            glView.requestRender()
        }
        vectorPill = togglePill(R.drawable.ic_vectorscope, R.string.toggle_vectorscope, settings.vectorscope) {
            settings.vectorscope = it
            refreshScopeVisibility()
            glView.requestRender()
        }
        latencyPill = togglePill(R.drawable.ic_bolt, R.string.toggle_low_latency, settings.lowLatency) {
            settings.lowLatency = it
            glView.requestRender()
        }

        // 开关多了以后窄屏放不下：外面包一层横向滚动
        bottomScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(bottomBar)
        }
        root.addView(
            bottomScroll,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                setMargins(dp(12), 0, dp(12), dp(16))
            },
        )

        // ---- 示波器列（右下角，自下而上：直方图 / 波形 / 矢量）
        scopeColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
        }
        vectorscopeView = VectorscopeView(this).apply {
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        scopeColumn.addView(
            vectorscopeView,
            LinearLayout.LayoutParams(dp(132), dp(132)).apply { bottomMargin = dp(8) },
        )
        waveformView = WaveformView(this).apply {
            background = drawable(R.drawable.bg_hud_panel)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            mode = settings.waveformMode
        }
        scopeColumn.addView(
            waveformView,
            LinearLayout.LayoutParams(dp(260), dp(130)).apply { bottomMargin = dp(8) },
        )
        histogramView = HistogramView(this).apply {
            background = drawable(R.drawable.bg_hud_panel)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            rgb = settings.histogramRgb
        }
        scopeColumn.addView(histogramView, LinearLayout.LayoutParams(dp(240), dp(110)))
        root.addView(
            scopeColumn,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.END
                setMargins(0, 0, dp(16), dp(96))
            },
        )
        // 屏幕尺寸变化（分屏/折叠屏/旋转）后重新判断竖排放不放得下
        root.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or_, ob ->
            if (r - l != or_ - ol || b - t != ob - ot) scopeColumn.post { arrangeScopes() }
        }

        // ---- 相机控制面板（左侧居中，仅索尼 PTP 连接后显示）
        cameraPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = drawable(R.drawable.bg_hud_panel)
            setPadding(dp(6), dp(8), dp(6), dp(8))
            visibility = View.GONE
        }
        recButton = TextView(this).apply {
            text = getString(R.string.cam_rec)
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = drawable(R.drawable.bg_rec)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setOnClickListener { sendCamera(CameraCommand.ToggleRecording) }
        }
        cameraPanel.addView(recButton, wrapLp().apply { bottomMargin = dp(6) })
        for ((code, label) in listOf(
            SonyProps.ISO to R.string.cam_iso,
            SonyProps.SHUTTER_SPEED to R.string.cam_shutter,
            SonyProps.F_NUMBER to R.string.cam_aperture,
            SonyProps.EXPOSURE_BIAS to R.string.cam_ev,
            SonyProps.WHITE_BALANCE to R.string.cam_wb,
            SonyProps.BATTERY_LEVEL to R.string.cam_battery,
        )) {
            val chip = TextView(this).apply {
                textSize = 11f
                gravity = Gravity.CENTER
                setTextColor(color(R.color.text_primary))
                background = drawable(R.drawable.bg_pill)
                setPadding(dp(8), dp(5), dp(8), dp(5))
                minWidth = dp(76)
                tag = getString(label)
                text = getString(label) + "\n--"
                if (code != SonyProps.BATTERY_LEVEL) {
                    setOnClickListener { showPropPicker(code, getString(label)) }
                }
            }
            propChips[code] = chip
            cameraPanel.addView(chip, wrapLp().apply { topMargin = dp(4) })
        }
        root.addView(
            cameraPanel,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                marginStart = dp(12)
            },
        )

        // ---- 触摸对焦提示框
        focusMarker = View(this).apply {
            background = drawable(R.drawable.bg_focus_marker)
            visibility = View.GONE
        }
        root.addView(focusMarker, FrameLayout.LayoutParams(dp(56), dp(56)))

        // ---- 伪色图例（左下角）
        falseColorLegend = FalseColorLegendView(this).apply {
            setPadding(dp(8), dp(6), dp(10), dp(6))
            scale = settings.falseColorScale
        }
        root.addView(
            falseColorLegend,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.START
                setMargins(dp(16), 0, 0, dp(96))
            },
        )

        return root
    }

    private fun matchParent() = FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT,
        FrameLayout.LayoutParams.MATCH_PARENT,
    )

    private fun wrapLp(marginStart: Int = 0, marginEnd: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            this.marginStart = marginStart
            this.marginEnd = marginEnd
        }

    private fun iconButton(iconRes: Int, desc: String, onClick: () -> Unit): ImageView =
        ImageView(this).apply {
            setImageResource(iconRes)
            contentDescription = desc
            setColorFilter(color(R.color.text_primary))
            background = drawable(R.drawable.bg_pill)
            setPadding(dp(9), dp(9), dp(9), dp(9))
            setOnClickListener { onClick() }
        }

    private fun pill(iconRes: Int, labelRes: Int): TextView = TextView(this).apply {
        setText(labelRes)
        textSize = 11f
        setTextColor(color(R.color.text_secondary))
        setCompoundDrawablesWithIntrinsicBounds(iconRes, 0, 0, 0)
        compoundDrawablePadding = dp(5)
        setCompoundDrawableTintList(ColorStateList.valueOf(color(R.color.text_secondary)))
        setPadding(dp(10), dp(6), dp(10), dp(6))
        background = drawable(R.drawable.bg_pill)
        gravity = Gravity.CENTER
    }

    private fun togglePill(
        iconRes: Int,
        labelRes: Int,
        initial: Boolean,
        onToggle: (Boolean) -> Unit,
    ): TextView {
        val view = pill(iconRes, labelRes)
        view.isSelected = initial
        applyPillStyle(view)
        view.setOnClickListener {
            val next = !view.isSelected
            view.isSelected = next
            applyPillStyle(view)
            onToggle(next)
        }
        bottomBar.addView(view, wrapLp(marginStart = dp(3), marginEnd = dp(3)))
        return view
    }

    private fun applyPillStyle(view: TextView) {
        val active = view.isSelected
        view.background = drawable(
            if (active) R.drawable.bg_pill_active else R.drawable.bg_pill,
        )
        val tint = color(if (active) R.color.accent else R.color.text_secondary)
        view.setTextColor(tint)
        view.setCompoundDrawableTintList(ColorStateList.valueOf(tint))
    }

    private fun refreshPills() {
        peakPill.isSelected = settings.peaking
        zebraPill.isSelected = settings.zebra
        gridPill.isSelected = settings.grid
        histPill.isSelected = settings.histogram
        latencyPill.isSelected = settings.lowLatency
        falseColorPill.isSelected = settings.falseColor
        waveformPill.isSelected = settings.waveform
        vectorPill.isSelected = settings.vectorscope
        listOf(peakPill, zebraPill, gridPill, histPill, latencyPill, falseColorPill, waveformPill, vectorPill)
            .forEach { applyPillStyle(it) }
        refreshScopeVisibility()
    }

    /**
     * 示波器与伪色图例的显隐；同时告诉后台统计线程需要算哪些数据
     * （全部关闭时渲染器不再读回像素，零开销）。
     */
    /**
     * 示波器默认在右下角竖排（矢量 / 波形 / 直方图）。横屏手机高度通常只有 ~360dp，
     * 三个都开时竖排会顶到顶栏、把直方图挤出屏幕，这时改成在底栏上方横排。
     */
    private fun arrangeScopes() {
        val root = scopeColumn.parent as? View ?: return
        if (root.height == 0) return
        val gap = dp(8)
        val all = listOf(vectorscopeView, waveformView, histogramView)
        val needed = all.filter { it.visibility == View.VISIBLE }
            .sumOf { (it.layoutParams as LinearLayout.LayoutParams).height + gap }
        val top = if (topPanel.visibility == View.VISIBLE) topPanel.bottom else 0
        val available = root.height - dp(96) - top - gap
        val horizontal = needed > available
        val orientation = if (horizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        if (scopeColumn.orientation == orientation) return
        scopeColumn.orientation = orientation
        scopeColumn.gravity = if (horizontal) Gravity.BOTTOM else Gravity.END
        for (v in all) {
            val lp = v.layoutParams as LinearLayout.LayoutParams
            val last = v === histogramView
            lp.bottomMargin = if (horizontal || last) 0 else gap
            lp.rightMargin = if (horizontal && !last) gap else 0
            v.layoutParams = lp
        }
    }

    private fun refreshScopeVisibility() {
        val hud = topPanel.visibility == View.VISIBLE
        histogramView.visibility = if (settings.histogram && hud) View.VISIBLE else View.GONE
        waveformView.visibility = if (settings.waveform && hud) View.VISIBLE else View.GONE
        vectorscopeView.visibility = if (settings.vectorscope && hud) View.VISIBLE else View.GONE
        falseColorLegend.visibility = if (settings.falseColor && hud) View.VISIBLE else View.GONE
        histogramView.rgb = settings.histogramRgb
        waveformView.mode = settings.waveformMode
        falseColorLegend.scale = settings.falseColorScale
        scopeColumn.post { arrangeScopes() }
        scopeProcessor.options = ScopeOptions(
            histogram = settings.histogram && hud,
            waveform = settings.waveform && hud,
            vectorscope = settings.vectorscope && hud,
        )
    }

    private fun onScopeData(data: ScopeData) {
        if (data.lumaHist != null && histogramView.visibility == View.VISIBLE) histogramView.setData(data)
        if (data.waveLuma != null && waveformView.visibility == View.VISIBLE) waveformView.setData(data)
        if (data.vector != null && vectorscopeView.visibility == View.VISIBLE) vectorscopeView.setData(data)
    }

    private fun toggleHud() {
        val show = topPanel.visibility == View.GONE
        topPanel.visibility = if (show) View.VISIBLE else View.GONE
        bottomScroll.visibility = if (show) View.VISIBLE else View.GONE
        refreshScopeVisibility()
        refreshCameraPanel()
    }

    // ------------------------------------------------------------- 相机控制（索尼 PTP）

    /** 输入源支持相机控制时挂上状态回调；切换输入源时先清空面板 */
    private fun bindCameraControl() {
        onCameraState(CameraState.DISCONNECTED)
        (source as? CameraControl)?.cameraStateListener = { state ->
            runOnUiThread { if (!destroyed) onCameraState(state) }
        }
    }

    private fun sendCamera(command: CameraCommand) {
        val control = source as? CameraControl
        if (control == null || !cameraState.connected) {
            toast(getString(R.string.cam_not_connected))
            return
        }
        control.send(command)
    }

    private fun onCameraState(state: CameraState) {
        cameraState = state
        if (!::cameraPanel.isInitialized) return
        recButton.isSelected = state.recording
        recButton.text = getString(if (state.recording) R.string.cam_recording else R.string.cam_rec)
        recButton.background = drawable(if (state.recording) R.drawable.bg_rec_active else R.drawable.bg_rec)
        for ((code, chip) in propChips) {
            val prop = state.props[code]
            chip.text = "${chip.tag}\n${state.text(code)}"
            chip.alpha = if (prop == null || prop.writable || code == SonyProps.BATTERY_LEVEL) 1f else 0.5f
        }
        refreshCameraPanel()
    }

    private fun refreshCameraPanel() {
        if (!::cameraPanel.isInitialized) return
        val show = cameraState.connected && topPanel.visibility == View.VISIBLE
        cameraPanel.visibility = if (show) View.VISIBLE else View.GONE
    }

    /** 属性选择框：列出相机给的可选值；底部 −/＋ 一档 */
    private fun showPropPicker(code: Int, title: String) {
        val prop = cameraState.props[code]
        if (prop == null) {
            toast(getString(R.string.cam_prop_unavailable))
            return
        }
        if (!prop.writable) toast(getString(R.string.cam_prop_readonly))
        val values = prop.values
        val labels = values.map { SonyProps.format(code, it) }.toTypedArray()
        val checked = prop.current?.let { values.indexOf(it) } ?: -1
        val builder = AlertDialog.Builder(this)
            .setTitle(title + "：" + cameraState.text(code))
            .setNeutralButton(R.string.cam_step_down) { _, _ -> sendCamera(CameraCommand.Step(code, -1)) }
            .setPositiveButton(R.string.cam_step_up) { _, _ -> sendCamera(CameraCommand.Step(code, 1)) }
            .setNegativeButton("取消", null)
        if (labels.isNotEmpty()) {
            builder.setSingleChoiceItems(labels, checked) { dialog, which ->
                dialog.dismiss()
                sendCamera(CameraCommand.SetValue(code, values[which]))
            }
        } else {
            builder.setMessage(R.string.cam_no_value_list)
        }
        builder.show()
    }

    /**
     * 单击画面：索尼 PTP 已连接且开启了触摸对焦时，把触点换算到画面坐标发给相机。
     * 返回 false 表示没有处理（调用方改为切换 HUD）。
     */
    private fun touchFocus(x: Float, y: Float): Boolean {
        if (!settings.touchFocus || !cameraState.connected || source !is CameraControl) return false
        val rect = renderer.displayRect // GL 坐标，原点在左下
        val left = rect[0].toFloat()
        val top = (glView.height - rect[1] - rect[3]).toFloat()
        var u = (x - left) / rect[2]
        val v = (y - top) / rect[3]
        if (u !in 0f..1f || v !in 0f..1f) return false
        // 变形宽银幕拉伸：屏幕上的点换回相机画面坐标（与着色器的采样变换一致）
        val d = settings.desqueeze.coerceAtLeast(1f)
        if (d > 1.001f) u = 0.5f + (u - 0.5f) / d
        sendCamera(CameraCommand.TouchFocus(u, v))
        showFocusMarker(x, y)
        return true
    }

    private fun showFocusMarker(x: Float, y: Float) {
        focusMarker.animate().cancel()
        focusMarker.translationX = x - focusMarker.layoutParams.width / 2f
        focusMarker.translationY = y - focusMarker.layoutParams.height / 2f
        focusMarker.alpha = 1f
        focusMarker.scaleX = 1.3f
        focusMarker.scaleY = 1.3f
        focusMarker.visibility = View.VISIBLE
        focusMarker.animate().scaleX(1f).scaleY(1f).setDuration(150).withEndAction {
            focusMarker.animate().alpha(0f).setStartDelay(700).setDuration(300).withEndAction {
                focusMarker.visibility = View.GONE
            }
        }
    }

    private fun updateFps(fps: Float) {
        fpsText?.text = String.format(Locale.US, "%.0f fps", fps)
    }

    // ------------------------------------------------------------- LUT

    private fun showLutMenu() {
        val entries = lutStore.list()
        if (entries.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("还没有 LUT")
                .setMessage(
                    "默认不内置第三方版权 LUT。\n\n" +
                        "• 从索尼官网下载官方 .cube 后，用「导入」使用（可删除）\n" +
                        "• 若想把官方 LUT 作为「内置、不可删除」，把文件放进\n" +
                        "  app/src/main/assets/luts/ 后重新构建",
                )
                .setPositiveButton("打开索尼官网") { _, _ -> openSonyLutPage() }
                .setNeutralButton("导入 .cube") { _, _ ->
                    lutPicker.launch(arrayOf("*/*"))
                }
                .setNegativeButton("取消", null)
                .show()
            return
        }

        val items = mutableListOf("从索尼官网获取 LUT…", "不使用 LUT")
        items.addAll(
            entries.map {
                if (it.builtIn) "${lutStore.displayName(it.name)}（内置）" else it.name
            },
        )
        val selected = lutStore.selectedName
        val checked = if (settings.lutEnabled && selected != null) {
            entries.indexOfFirst { it.name == selected }.let { if (it >= 0) it + 2 else 1 }
        } else {
            1
        }

        AlertDialog.Builder(this)
            .setTitle("选择 LUT（内置不可删除）")
            .setSingleChoiceItems(items.toTypedArray(), checked) { dialog, which ->
                when {
                    which == 0 -> openSonyLutPage()
                    which == 1 -> {
                        settings.lutEnabled = false
                        currentLut = null
                    }
                    else -> {
                        val entry = entries[which - 2]
                        val lut = lutStore.load(entry.name)
                        if (lut != null) {
                            lutStore.selectedName = entry.name
                            currentLut = lut
                            settings.lutEnabled = true
                            val shown = lutStore.displayName(entry.name)
                            toast("已套用：$shown${if (entry.builtIn) "（内置）" else ""}")
                        } else {
                            toast("LUT 解析失败")
                        }
                    }
                }
                glView.requestRender()
                dialog.dismiss()
            }
            .setNeutralButton("删除…") { _, _ -> showDeleteLutDialog() }
            .setNegativeButton("导入新文件") { _, _ ->
                lutPicker.launch(arrayOf("*/*"))
            }
            .setPositiveButton("关闭", null)
            .show()
    }

    /** 打开索尼官方 LUT 页面（由用户自行下载，本项目不打包索尼版权文件） */
    private fun openSonyLutPage() {
        val url = "https://www.sony.co.uk/alphauniverse/lut-gallery"
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure {
            toast("没有可用浏览器，请手动访问 $url")
        }
    }

    /** 只允许删除用户导入的 LUT；内置 LUT 不出现在删除列表里 */
    private fun showDeleteLutDialog() {
        val userLuts = lutStore.list().filter { !it.builtIn }
        if (userLuts.isEmpty()) {
            toast("没有可删除的自导入 LUT（内置 LUT 不可删除）")
            return
        }
        val names = userLuts.map { it.name }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("删除自导入的 LUT")
            .setItems(names) { _, which ->
                val name = names[which]
                AlertDialog.Builder(this)
                    .setTitle("删除 $name ？")
                    .setMessage("删除后不可恢复。内置 LUT 不允许删除。")
                    .setPositiveButton("删除") { _, _ ->
                        val ok = lutStore.deleteUserLut(name)
                        if (ok) {
                            if (lutStore.selectedName == name) {
                                lutStore.selectedName = null
                                currentLut = null
                                settings.lutEnabled = false
                            }
                            glView.requestRender()
                            toast("已删除：$name")
                            showLutMenu()
                        } else {
                            toast("删除失败（内置 LUT 不可删除）")
                        }
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun importLut(uri: Uri) {
        Thread {
            try {
                val name = lutStore.import(uri, queryDisplayName(uri))
                val lut = lutStore.load(name)
                runOnUiThread {
                    if (destroyed) return@runOnUiThread
                    if (lut == null) {
                        toast("解析失败：不是有效的 .cube 文件")
                        return@runOnUiThread
                    }
                    lutStore.selectedName = name
                    currentLut = lut
                    settings.lutEnabled = true
                    glView.requestRender()
                    toast("已导入并套用：$name")
                    showLutMenu()
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    if (!destroyed) toast("导入失败：${t.message}")
                }
            }
        }.start()
    }

    private fun queryDisplayName(uri: Uri): String {
        contentResolver
            .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        cursor.getString(idx)?.let { return it }
                    }
                }
            }
        return uri.lastPathSegment ?: "lut.cube"
    }

    // ------------------------------------------------------------- 设置面板

    private fun showSettings() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), dp(8))
        }

        container.addView(sectionTitle(R.string.section_tools))

        addSwitch(container, R.string.switch_peak, settings.peaking) {
            settings.peaking = it
            refreshPills()
            glView.requestRender()
        }
        addSwitch(container, R.string.switch_zebra, settings.zebra) {
            settings.zebra = it
            refreshPills()
            glView.requestRender()
        }
        addSwitch(container, R.string.switch_grid, settings.grid) {
            settings.grid = it
            refreshPills()
            glView.requestRender()
        }
        addSwitch(container, R.string.switch_safe_area, settings.safeArea) {
            settings.safeArea = it
            glView.requestRender()
        }
        addSwitch(container, R.string.switch_histogram, settings.histogram) {
            settings.histogram = it
            refreshPills()
            glView.requestRender()
        }
        addSwitch(container, R.string.switch_low_latency, settings.lowLatency) {
            settings.lowLatency = it
            refreshPills()
            glView.requestRender()
        }

        container.addView(sectionTitle(R.string.section_exposure))
        addSwitch(container, R.string.switch_false_color, settings.falseColor) {
            settings.falseColor = it
            refreshPills()
            glView.requestRender()
        }
        val scaleLabels = arrayOf(
            getString(R.string.false_color_scale_ire),
            getString(R.string.false_color_scale_slog3),
        )
        addChoiceRow(container, R.string.choice_false_color_scale, scaleLabels, settings.falseColorScale.ordinal) {
            settings.falseColorScale = FalseColor.Scale.values()[it]
            refreshScopeVisibility()
            glView.requestRender()
        }
        addSwitch(container, R.string.switch_waveform, settings.waveform) {
            settings.waveform = it
            refreshPills()
            glView.requestRender()
        }
        val waveLabels = arrayOf(
            getString(R.string.waveform_mode_luma),
            getString(R.string.waveform_mode_parade),
            getString(R.string.waveform_mode_overlay),
        )
        addChoiceRow(container, R.string.choice_waveform_mode, waveLabels, settings.waveformMode) {
            settings.waveformMode = it
            refreshScopeVisibility()
        }
        addSwitch(container, R.string.switch_vectorscope, settings.vectorscope) {
            settings.vectorscope = it
            refreshPills()
            glView.requestRender()
        }
        addSwitch(container, R.string.switch_histogram_rgb, settings.histogramRgb) {
            settings.histogramRgb = it
            refreshScopeVisibility()
        }
        addSwitch(container, R.string.switch_scopes_pre_lut, settings.scopesPreLut) {
            settings.scopesPreLut = it
            glView.requestRender()
        }

        container.addView(sectionTitle(R.string.section_source))
        lateinit var sourceRow: TextView
        sourceRow = addActionRow(container, R.string.btn_input_source) {
            showInputSourceDialog {
                sourceRow.text = getString(R.string.btn_input_source) + "：" + inputSourceLabel()
            }
        }
        sourceRow.text = getString(R.string.btn_input_source) + "：" + inputSourceLabel()

        addSwitch(container, R.string.switch_camera_full_frame, settings.cameraFullFrame) {
            settings.cameraFullFrame = it
            if (settings.inputSource == MonitorSettings.SOURCE_SYSTEM_CAMERA) rebuildSource()
        }

        // Type-C PTP 协议诊断（相机 USB 模式 = 电脑遥控/PC Remote）
        container.addView(sectionTitle(R.string.section_ptp))
        addSwitch(container, R.string.switch_touch_focus, settings.touchFocus) {
            settings.touchFocus = it
        }
        val qualityLabels = arrayOf(
            getString(R.string.quality_auto),
            getString(R.string.quality_high),
            getString(R.string.quality_standard),
        )
        addChoiceRow(container, R.string.choice_live_view_quality, qualityLabels, settings.liveViewQuality) {
            settings.liveViewQuality = it
            (source as? PtpFrameSource)?.qualityMode = it
        }
        addSwitch(container, R.string.switch_photo_import, settings.photoImport) {
            settings.photoImport = it
        }
        addSwitch(container, R.string.switch_photo_lut, settings.photoLut) {
            settings.photoLut = it
        }
        addActionRow(container, R.string.btn_ptp_probe) { runPtpProbe() }

        container.addView(sectionTitle(R.string.section_params))

        addSlider(
            container,
            R.string.slider_peak_threshold,
            100,
            (settings.peakingThreshold * 100).toInt(),
            { "$it" },
        ) {
            settings.peakingThreshold = it / 100f
            glView.requestRender()
        }

        addSlider(
            container,
            R.string.slider_zebra_threshold,
            100,
            (settings.zebraThreshold * 100).toInt(),
            { "$it%" },
        ) {
            settings.zebraThreshold = it.coerceIn(50, 100) / 100f
            glView.requestRender()
        }

        val desqueezeOptions = floatArrayOf(1.0f, 1.33f, 2.0f)
        val desqueezeLabels = arrayOf("×1.0", "×1.33", "×2.0")
        val currentIdx = desqueezeOptions.indexOfFirst { it == settings.desqueeze }
            .takeIf { it >= 0 } ?: 0
        addSlider(
            container,
            R.string.slider_desqueeze,
            2,
            currentIdx,
            { desqueezeLabels[it.coerceIn(0, 2)] },
        ) {
            settings.desqueeze = desqueezeOptions[it.coerceIn(0, 2)]
            glView.requestRender()
        }

        // 版本号（发版规则要求每次更新递增，见 docs/RELEASING.md）
        container.addView(
            TextView(this).apply {
                text = "版本 v${BuildConfig.VERSION_NAME}（build ${BuildConfig.VERSION_CODE}）"
                setTextColor(color(R.color.text_secondary))
                textSize = 12f
                setPadding(0, dp(20), 0, 0)
            },
        )

        val scroll = ScrollView(this).apply { addView(container) }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.settings_title)
            .setView(scroll)
            .setPositiveButton(R.string.settings_done, null)
            .create()
        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawable(drawable(R.drawable.bg_hud_panel))
        }
        dialog.show()
    }

    private fun sectionTitle(res: Int): TextView = TextView(this).apply {
        setText(res)
        setTextColor(color(R.color.accent))
        textSize = 12f
        setPadding(0, dp(14), 0, dp(4))
    }

    private fun addSwitch(
        parent: LinearLayout,
        labelRes: Int,
        initial: Boolean,
        onChange: (Boolean) -> Unit,
    ) {        val switch = SwitchCompat(this).apply {
            setText(labelRes)
            setTextColor(color(R.color.text_primary))
            textSize = 14f
            isChecked = initial
            thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(color(R.color.accent), 0xFF8A8A8A.toInt()),
            )
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(0x66FF5252, 0x33FFFFFF),
            )
            setOnCheckedChangeListener { _, checked -> onChange(checked) }
        }
        parent.addView(
            switch,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6); bottomMargin = dp(6) },
        )
    }

    private fun addSlider(
        parent: LinearLayout,
        labelRes: Int,
        max: Int,
        initial: Int,
        format: (Int) -> String,
        onChange: (Int) -> Unit,
    ) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val label = TextView(this).apply {
            setText(labelRes)
            textSize = 13f
            setTextColor(color(R.color.text_secondary))
        }
        val value = TextView(this).apply {
            text = format(initial.coerceIn(0, max))
            textSize = 13f
            setTextColor(color(R.color.text_primary))
        }
        row.addView(label, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(value)
        parent.addView(
            row,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) },
        )

        val seek = SeekBar(this).apply {
            this.max = max
            progress = initial.coerceIn(0, max)
            progressTintList = ColorStateList.valueOf(color(R.color.accent))
            thumbTintList = ColorStateList.valueOf(color(R.color.accent))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, p: Int, fromUser: Boolean) {
                    value.text = format(p)
                    if (fromUser) onChange(p)
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit

                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }
        parent.addView(seek)
    }

    /** 一行「标签：当前值」，点开单选对话框 */
    private fun addChoiceRow(
        parent: LinearLayout,
        labelRes: Int,
        labels: Array<String>,
        initial: Int,
        onChange: (Int) -> Unit,
    ) {
        var current = initial.coerceIn(0, labels.size - 1)
        lateinit var row: TextView
        row = addActionRow(parent, labelRes) {
            AlertDialog.Builder(this)
                .setTitle(labelRes)
                .setSingleChoiceItems(labels, current) { dialog, which ->
                    dialog.dismiss()
                    current = which
                    row.text = getString(labelRes) + "：" + labels[which]
                    onChange(which)
                }
                .setNegativeButton("取消", null)
                .show()
        }
        row.text = getString(labelRes) + "：" + labels[current]
    }

    private fun addActionRow(
        parent: LinearLayout,
        labelRes: Int,
        onClick: () -> Unit,
    ): TextView {
        val row = TextView(this).apply {
            setText(labelRes)
            textSize = 14f
            setTextColor(color(R.color.accent))
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = drawable(R.drawable.bg_pill)
            setOnClickListener { onClick() }
        }
        parent.addView(
            row,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) },
        )
        return row
    }

    // ------------------------------------------------------------- PTP 诊断

    private fun runPtpProbe() {
        val progress = AlertDialog.Builder(this)
            .setTitle(R.string.btn_ptp_probe)
            .setMessage(
                "正在与相机通讯…\n\n" +
                    "前提：相机 USB 连接模式=电脑遥控(PC Remote)、\n" +
                    "关闭 Creators'/Imaging Edge、相机开机亮屏、\n" +
                    "使用数据线；弹出 USB 权限时请允许。",
            )
            .setCancelable(false)
            .create()
        progress.show()
        // 诊断与实时取景不能同时占用相机：先停取流，诊断结束后恢复
        val pausedPtp = settings.inputSource == MonitorSettings.SOURCE_PTP && sourceStarted
        if (pausedPtp) {
            source.stop()
            sourceStarted = false
        }
        Thread {
            val result = runCatching { PtpProbe.run(applicationContext) }
                .getOrElse { e -> PtpProbe.Result(listOf("异常：${e.message}"), false) }
            runOnUiThread {
                if (destroyed) return@runOnUiThread
                progress.dismiss()
                if (pausedPtp && resumed && !sourceStarted) {
                    source.start(sourceCallback)
                    sourceStarted = true
                }
                showProbeResult(result)
            }
        }.start()
    }

    private fun showProbeResult(result: PtpProbe.Result) {
        val text = result.lines.joinToString("\n")
        AlertDialog.Builder(this)
            .setTitle(if (result.ok) "PTP 诊断：协议可用" else "PTP 诊断：未通过")
            .setMessage(text)
            .setPositiveButton("复制日志") { _, _ ->
                val manager = getSystemService(ClipboardManager::class.java)
                manager?.setPrimaryClip(ClipData.newPlainText("PTP 诊断", text))
                toast("日志已复制")
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    // ------------------------------------------------------------- 杂项

    private fun hideSystemUi() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            )
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun color(res: Int): Int = ContextCompat.getColor(this, res)

    private fun drawable(res: Int) = ContextCompat.getDrawable(this, res)

    private fun toast(message: String) =
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
}
