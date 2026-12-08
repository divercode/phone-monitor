package com.phonemonitor.monitor.scope

import java.nio.ByteBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 把渲染线程读回的像素交给后台线程统计，避免在 GL 线程里做 CPU 计算拖慢出帧。
 * 上一帧还没算完时直接丢弃新帧（示波器刷新率不需要跟画面一致）。
 */
class ScopeProcessor(private val onResult: (ScopeData) -> Unit) {

    @Volatile
    var options: ScopeOptions = ScopeOptions()

    private val busy = AtomicBoolean(false)
    private var buffer = ByteArray(0)
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ScopeAnalyzer").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    /** 当前是否有任何示波器需要数据 */
    val wanted: Boolean
        get() = options.let { it.histogram || it.waveform || it.vectorscope }

    /** 渲染线程调用：拷贝像素后立即返回；后台忙时丢弃本帧 */
    fun offer(pixels: ByteBuffer, width: Int, height: Int) {
        val opts = options
        if (!(opts.histogram || opts.waveform || opts.vectorscope)) return
        if (!busy.compareAndSet(false, true)) return
        val size = width * height * 4
        if (buffer.size != size) buffer = ByteArray(size)
        pixels.rewind()
        pixels.get(buffer, 0, size)
        val data = buffer
        try {
            executor.execute {
                try {
                    onResult(ScopeAnalyzer.analyze(data, width, height, opts))
                } finally {
                    busy.set(false)
                }
            }
        } catch (_: Exception) {
            busy.set(false) // 已 release
        }
    }

    fun release() {
        executor.shutdownNow()
    }
}
