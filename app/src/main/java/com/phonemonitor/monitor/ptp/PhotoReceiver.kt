package com.phonemonitor.monitor.ptp

import java.io.File

/** 拍照自动导入：由界面层实现，[PtpFrameSource] 的取帧线程回调 */
interface PhotoListener {
    /** 是否开启自动导入（每次轮询都会读，开关随时生效） */
    val photoImportEnabled: Boolean

    /** 接收中的文件放在这里 */
    val photoInbox: File

    /** 一张照片已完整收到；[file] 在 [photoInbox] 里，[name] 是相机里的文件名 */
    fun onPhotoReceived(file: File, name: String)
}

/** GetObjectInfo 里用得到的几项 */
class CapturedInfo(val format: Int, val size: Long, val fileName: String)

/**
 * 接收相机刚拍的照片（与 libgphoto2 一致）：0xD215 > 0x8000 表示相机内存里有照片，
 * 固定句柄 0xFFFFC001，先 GetObjectInfo 再 GetObject，取走后计数减一。
 *
 * **0xD215 没有就绪时不能去读 0xFFFFC001**，部分机身会直接卡死。
 * 照片边收边写文件（ARW 可达 70MB，不能整个放进内存）。
 */
class PhotoReceiver(
    private val session: SonyPtpSession,
    private val controller: SonyCameraController,
    private val log: (String) -> Unit,
) {
    private var destinationTried = false

    /** 本次连接已收到的张数 */
    var receivedCount = 0
        private set

    /** 收走相机里排队的全部照片；[keepGoing] 返回 false 时在两张之间停下 */
    fun poll(listener: PhotoListener, keepGoing: () -> Boolean = { true }) {
        if (!listener.photoImportEnabled) return
        ensureDestination()
        while (keepGoing() && pending()) {
            if (!receiveOne(listener)) return // 还没准备好，下次轮询再试
            controller.refresh()
        }
    }

    private fun pending(): Boolean =
        (controller.props[SonyProps.OBJECT_IN_MEMORY]?.current ?: 0L) > OBJECT_READY

    /**
     * 照片保存位置改成「电脑 + 相机」：只存相机时照片不会传过来；
     * 只存电脑时存储卡里没有备份。每次连接只尝试一次。
     */
    private fun ensureDestination() {
        if (destinationTried) return
        val prop = controller.props[SonyProps.STILL_DESTINATION] ?: return
        destinationTried = true
        if (prop.current == SonyProps.DESTINATION_BOTH) return
        val resp = session.setPropValue(SonyProps.STILL_DESTINATION, SonyProps.DESTINATION_BOTH, prop.dataType)
        log("照片保存位置 ${prop.current} → 电脑+相机：响应 0x${SonyPtpSession.hex(resp)}")
        controller.refresh()
    }

    private fun receiveOne(listener: PhotoListener): Boolean {
        val info = session.capturedInfo() ?: return false
        val name = safeName(info.fileName, info.format)
        val inbox = listener.photoInbox.apply { mkdirs() }
        val part = File(inbox, "$name$PART_SUFFIX")
        val started = System.nanoTime()
        var written = 0L
        var ok = false
        try {
            part.outputStream().buffered(256 * 1024).use { out ->
                val resp = session.downloadCaptured { buf, off, len ->
                    out.write(buf, off, len)
                    written += len
                }
                ok = resp.code == SonyPtpSession.RESPONSE_OK && written > 0
                if (!ok) log("取照片失败：响应 0x${SonyPtpSession.hex(resp.code)}，$written 字节")
            }
            if (!ok) return false
            val target = File(inbox, "${System.currentTimeMillis()}_$name")
            check(part.renameTo(target)) { "无法保存照片 $name" }
            log("收到照片 $name：$written 字节，${(System.nanoTime() - started) / 1_000_000}ms")
            receivedCount++
            listener.onPhotoReceived(target, name)
            return true
        } finally {
            part.delete() // 成功时已改名，这里只清理半截文件
        }
    }

    companion object {
        const val PART_SUFFIX = ".part"
        private const val OBJECT_READY = 0x8000L
        private const val FORMAT_JPEG = 0x3801

        /** 相机给的文件名只保留安全字符；没有名字时按格式起一个 */
        fun safeName(raw: String, format: Int): String {
            val clean = raw.replace(Regex("[^A-Za-z0-9._-]"), "_").trimStart('.', '_')
            if (clean.length > 4 && clean.contains('.')) return clean
            return if (format == FORMAT_JPEG) "photo.JPG" else "photo.ARW"
        }
    }
}
