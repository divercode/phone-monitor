package com.phonemonitor.monitor.ptp

import android.content.Context
import android.graphics.BitmapFactory
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.util.Log

/**
 * Type-C PTP（相机 PC Remote 模式）协议诊断。
 *
 * 与取流共用 [SonyPtpSession]，逐步记录响应码与 USB 拓扑：
 *   发现设备/拓扑 → 申请 USB 权限 → claim 接口 → OpenSession → GetDeviceInfo
 *   → SDIO 握手 → 读 0xD221 → 试取一帧实时取景（0xFFFFC002）→ CloseSession
 */
object PtpProbe {

    private const val TAG = "PtpProbe"

    data class Result(val lines: List<String>, val ok: Boolean)

    fun run(context: Context): Result {
        val lines = mutableListOf<String>()
        fun log(msg: String) {
            Log.i(TAG, msg)
            lines += msg
        }

        log("== 相机端配置前提 ==")
        log("1) MENU → 设置 → USB → USB 连接模式 = 电脑遥控(PC Remote)")
        log("2) 关闭 Creators' App / Imaging Edge / 其他可能占用相机的软件")
        log("3) 使用支持数据传输的 USB-C 线；保持相机开机、屏幕亮着")
        log("")

        val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        val device = SonyPtpSession.findSonyDevice(manager)
        if (device == null) {
            log("未找到索尼 USB 设备（vendor 0x054C）")
            log("→ 检查线材（很多线只能充电）、相机 USB 模式、OTG/供电")
            return Result(lines, false)
        }
        log(
            "发现设备: ${device.deviceName} vid=0x${SonyPtpSession.hex(device.vendorId)} " +
                "pid=0x${SonyPtpSession.hex(device.productId)}",
        )
        logUsbTopology(device, ::log)

        if (!manager.hasPermission(device)) {
            log("请求 USB 权限…（请在系统弹窗中选择允许）")
            SonyPtpSession.requestPermission(context, manager, device)
            var waited = 0
            while (!manager.hasPermission(device) && waited < 15000) {
                Thread.sleep(200)
                waited += 200
            }
            if (!manager.hasPermission(device)) {
                log("USB 权限被拒绝或超时")
                return Result(lines, false)
            }
        }
        log("USB 权限 OK")

        // 与实时取景互斥：若取流线程占着会话，等它关闭
        synchronized(PtpFrameSource.SESSION_LOCK) {
            val session = SonyPtpSession.open(manager, device, ::log)
                ?: return Result(lines, false)
            try {
                log("OpenSession…")
                if (!session.openSession(::log)) {
                    log("→ 相机没有进入 PTP 会话。常见原因：不在 PC Remote 模式、被 Sony 软件占用、")
                    log("  上一次会话异常未关闭（给相机断电重启/重插 USB 后再试）")
                    return Result(lines, false)
                }
                session.getDeviceInfo(::log)

                log("索尼 SDIO 握手…")
                if (!session.handshake(::log)) return Result(lines, false)

                val prop = session.liveViewStatus()
                log(
                    "GetDevicePropValue(0xD221 LIVE_VIEW_STATUS) 响应=0x${SonyPtpSession.hex(prop.code)}" +
                        "（${SonyPtpSession.responseHint(prop.code)}）" +
                        " 数据=${prop.data?.joinToString(" ") { "%02X".format(it) } ?: "无"}",
                )

                session.startEventPump(::log)
                log("试取实时取景帧（GetObject 0xFFFFC002）…")
                var frameOk = false
                for (attempt in 1..10) {
                    val resp = session.getLiveViewObject()
                    val data = resp.data
                    val range = data?.let { SonyLiveView.locateJpeg(it) }
                    if (resp.code == SonyPtpSession.RESPONSE_OK && data != null && range != null) {
                        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(data, range.offset, range.length, opts)
                        log(
                            "取景帧 OK：对象 ${data.size} 字节，JPEG 偏移 ${range.offset} " +
                                "大小 ${range.length}，画面 ${opts.outWidth}x${opts.outHeight}",
                        )
                        frameOk = opts.outWidth > 0
                        break
                    }
                    log(
                        "第 $attempt 次：响应=0x${SonyPtpSession.hex(resp.code)}" +
                            "（${SonyPtpSession.responseHint(resp.code)}）数据 ${data?.size ?: 0} 字节",
                    )
                    Thread.sleep(300)
                }

                log("事件端点：已收到 ${session.eventCount} 个事件")
                log("")
                if (frameOk) {
                    log("诊断通过：可以在「输入源」里选择「索尼 Type-C PTP」看实时画面")
                } else {
                    log("握手成功但没有取到实时取景：确认相机处于拍摄界面（非回放/菜单）后重试")
                }
                return Result(lines, frameOk)
            } catch (t: Throwable) {
                Log.e(TAG, "probe failed", t)
                log("异常：${t.javaClass.simpleName}: ${t.message}")
                return Result(lines, false)
            } finally {
                // 关键清理：会话不关闭相机会卡住直到断电/重插
                session.close()
            }
        }
    }

    private fun logUsbTopology(device: UsbDevice, log: (String) -> Unit) {
        log("USB 拓扑：接口数=${device.interfaceCount}")
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            log(
                "  接口#$i class=${intf.interfaceClass} sub=${intf.interfaceSubclass} " +
                    "proto=${intf.interfaceProtocol} endpoints=${intf.endpointCount}",
            )
            for (e in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(e)
                log(
                    "    ep addr=0x${SonyPtpSession.hex(ep.address)} type=${ep.type} " +
                        "dir=${ep.direction} maxPacket=${ep.maxPacketSize}",
                )
            }
        }
    }
}
