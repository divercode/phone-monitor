package com.phonemonitor.monitor.photo

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.phonemonitor.monitor.lut.Lut3D
import com.phonemonitor.monitor.ptp.PhotoReceiver
import java.io.File
import java.io.OutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 把收到的照片存进相册「PhoneMonitor」：原文件一份；要求套 LUT 时再另存一份 JPEG。
 *
 * 单线程排队处理（3300 万像素解码后约 132MB，不能同时处理多张）。
 * 原文件存好之前不删收件箱里的文件，中途被杀掉的话下次启动由 [resumePending] 继续。
 */
class PhotoImporter(
    context: Context,
    /** 结果提示（后台线程回调） */
    private val onMessage: (String) -> Unit,
) {
    class Look(val lut: Lut3D, val name: String)

    private val appContext = context.applicationContext
    val inbox: File = File(appContext.filesDir, "photo_inbox")
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "PhotoImporter").apply { priority = Thread.NORM_PRIORITY - 1 }
    }

    /** [look] 为 null 时只存原文件 */
    fun submit(file: File, name: String, look: Look?) {
        runCatching { executor.execute { process(file, name, look) } }
            .onFailure { Log.w(TAG, "已退出，$name 下次启动继续") }
    }

    /** 处理上次没来得及存进相册的照片 */
    fun resumePending(look: Look?) {
        val files = inbox.listFiles() ?: return
        for (f in files.sortedBy { it.name }) {
            if (f.name.endsWith(PhotoReceiver.PART_SUFFIX) || f.name.endsWith(GRADED_SUFFIX)) {
                f.delete()
            } else {
                submit(f, f.name.substringAfter('_'), look)
            }
        }
    }

    /** 已排队的照片会处理完，不再接收新的 */
    fun release() = executor.shutdown()

    private fun process(file: File, name: String, look: Look?) {
        try {
            save(name, mimeOf(name)) { out -> file.inputStream().use { it.copyTo(out) } }
        } catch (t: Throwable) {
            Log.e(TAG, "保存 $name 失败", t)
            onMessage("照片 $name 存入相册失败：${t.message}（下次启动会重试）")
            return
        }
        val message = when {
            look == null -> "已导入 $name"
            !canGrade(name) -> "已导入 $name（RAW 只保存原文件，不套 LUT）"
            else -> try {
                saveGraded(file, name, look)
                "已导入 $name，并另存套 LUT 版本"
            } catch (t: Throwable) { // 含 OutOfMemoryError：原文件已经存好，不影响后面的照片
                Log.e(TAG, "$name 套 LUT 失败", t)
                "已导入 $name，但套 LUT 失败：${t.message}"
            }
        }
        file.delete()
        Log.i(TAG, message)
        onMessage(message)
    }

    private fun saveGraded(file: File, name: String, look: Look) {
        val started = System.nanoTime()
        val options = BitmapFactory.Options().apply {
            inMutable = true
            inPreferredConfig = Bitmap.Config.ARGB_8888
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
            }
        }
        val bitmap = BitmapFactory.decodeFile(file.path, options) ?: error("这台手机不能解码该格式")
        val encoded = File(inbox, "${file.name}$GRADED_SUFFIX")
        try {
            grade(bitmap, LutApplier(look.lut))
            val done = encoded.outputStream().buffered().use {
                bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it)
            }
            check(done) { "JPEG 编码失败" }
            val exif = file.inputStream().use { JpegExif.read(it) }
            exif?.let { JpegExif.dropThumbnail(it) }
            save("${name.substringBeforeLast('.')}_${look.name}.jpg", "image/jpeg") { out ->
                encoded.inputStream().buffered().use { JpegExif.copyWithExif(it, exif, out) }
            }
            Log.i(TAG, "$name ${bitmap.width}x${bitmap.height} 套 LUT 用时 ${(System.nanoTime() - started) / 1_000_000}ms")
        } finally {
            bitmap.recycle()
            encoded.delete()
        }
    }

    /** 按行分块，多线程套 LUT（各线程处理互不重叠的行） */
    private fun grade(bitmap: Bitmap, applier: LutApplier) {
        val w = bitmap.width
        val h = bitmap.height
        val workers = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
        var failure: Throwable? = null
        val threads = (0 until workers).map { n ->
            Thread {
                try {
                    val row = IntArray(w * ROWS)
                    var y = h * n / workers
                    val end = h * (n + 1) / workers
                    while (y < end) {
                        val rows = minOf(ROWS, end - y)
                        bitmap.getPixels(row, 0, w, 0, y, w, rows)
                        applier.apply(row, w * rows)
                        bitmap.setPixels(row, 0, w, 0, y, w, rows)
                        y += rows
                    }
                } catch (t: Throwable) {
                    failure = t
                }
            }.apply { start() }
        }
        threads.forEach { it.join() }
        failure?.let { throw it }
    }

    /** Android 10+ 存进公共相册；更早的系统没有申请存储权限，存到应用自己的图片目录 */
    private fun save(name: String, mime: String, write: (OutputStream) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val dir = checkNotNull(appContext.getExternalFilesDir(Environment.DIRECTORY_PICTURES)) { "存储不可用" }
            var target = File(dir, name)
            var n = 1
            while (target.exists()) {
                target = File(dir, "${name.substringBeforeLast('.')}_${n++}.${name.substringAfterLast('.')}")
            }
            target.outputStream().use(write)
            return
        }
        val resolver = appContext.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/$ALBUM")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = checkNotNull(
            resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values),
        ) { "相册不接受该文件" }
        try {
            checkNotNull(resolver.openOutputStream(uri)) { "无法写入相册" }.use(write)
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
    }

    private fun mimeOf(name: String): String = when (name.substringAfterLast('.').lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "hif", "heif", "heic" -> "image/heif"
        else -> "image/x-sony-arw"
    }

    private fun canGrade(name: String): Boolean = mimeOf(name) != "image/x-sony-arw"

    companion object {
        private const val TAG = "PhotoImporter"
        private const val ALBUM = "PhoneMonitor"
        private const val JPEG_QUALITY = 95
        private const val ROWS = 64
        private const val GRADED_SUFFIX = ".graded"
    }
}
