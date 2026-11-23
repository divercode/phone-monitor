package com.phonemonitor.monitor.ptp

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Log
import java.util.Locale

/**
 * Type-C PTP（相机 PC Remote 模式）协议诊断。
 *
 * 按 ISO 15740 + 索尼 SDIO 扩展走一遍最小握手，把每一步的响应码和 USB 拓扑记下来：
 *   发现设备/拓扑 → 申请 USB 权限 → claim 接口 → OpenSession → GetDeviceInfo
 *   → SDIO_CONNECT phase 1/2/3 → SDIO_GET_EXT_DEVICE_INFO → 读 0xD221 → CloseSession
 *
 * 实时取景（GET_OBJECT 0xFFFFC002）是后续 M4.2 的工作。
 */
object PtpProbe {

    private const val TAG = "PtpProbe"
    private const val SONY_VENDOR_ID = 0x054C

    private const val RESPONSE_OK = 0x2001
    private const val RESPONSE_DEVICE_BUSY = 0x2019

    private const val OP_GET_DEVICE_INFO = 0x1001
    private const val OP_OPEN_SESSION = 0x1002
    private const val OP_CLOSE_SESSION = 0x1003
    private const val OP_GET_DEVICE_PROP_VALUE = 0x1015

    private const val SDIO_CONNECT = 0x9201
    private const val SDIO_GET_EXT_DEVICE_INFO = 0x9202
    private const val PROP_LIVE_VIEW_STATUS = 0xD221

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
        val device = manager.deviceList.values.firstOrNull { it.vendorId == SONY_VENDOR_ID }
        if (device == null) {
            log("未找到索尼 USB 设备（vendor 0x054C）")
            log("→ 检查线材（很多线只能充电）、相机 USB 模式、OTG/供电")
            return Result(lines, false)
        }
        log("发现设备: ${device.deviceName} vid=0x${hex(device.vendorId)} pid=0x${hex(device.productId)}")
        logUsbTopology(device, ::log)

        if (!manager.hasPermission(device)) {
            log("请求 USB 权限…（请在系统弹窗中选择允许）")
            requestPermission(context, manager, device)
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

        val connection = manager.openDevice(device)
            ?: return Result(lines.apply { log("openDevice 失败（设备可能被其他程序占用）") }, false)

        var transport: PtpTransport? = null
        var sessionOpened = false
        try {
            val resolved = findInterface(device)
                ?: return Result(lines.apply { log("没有找到可用的 bulk 接口") }, false)
            val (intf, inEp, outEp) = resolved
            log(
                "使用接口 #${intf.id} class=${intf.interfaceClass} " +
                    "subclass=${intf.interfaceSubclass} protocol=${intf.interfaceProtocol}",
            )
            if (!connection.claimInterface(intf, true)) {
                log("claimInterface 失败（相机可能被其他 App 占用，或 USB 需要重插）")
                return Result(lines, false)
            }

            val t = PtpTransport(connection, inEp, outEp)
            transport = t

            log("OpenSession…")
            var open = t.transaction(OP_OPEN_SESSION, intArrayOf(1))
            log("OpenSession 响应=0x${hex(open.code)}（${responseHint(open.code)}）")
            if (open.code == RESPONSE_DEVICE_BUSY) {
                log("设备忙，500ms 后重试一次…")
                Thread.sleep(500)
                open = t.transaction(OP_OPEN_SESSION, intArrayOf(1))
                log("OpenSession 重试响应=0x${hex(open.code)}（${responseHint(open.code)}）")
            }
            if (open.code != RESPONSE_OK) {
                log("→ 相机没有进入 PTP 会话。常见原因：不在 PC Remote 模式、被 Sony 软件占用、")
                log("  上一次会话异常未关闭（给相机断电重启/重插 USB 后再试）")
                return Result(lines, false)
            }
            sessionOpened = true

            log("GetDeviceInfo…")
            val info = t.transaction(OP_GET_DEVICE_INFO, expectData = true)
            log(
                "GetDeviceInfo 响应=0x${hex(info.code)}（${responseHint(info.code)}），" +
                    "数据 ${info.data?.size ?: 0} 字节",
            )

            log("索尼 SDIO 握手…")
            for (phase in 1..3) {
                val resp = t.transaction(SDIO_CONNECT, intArrayOf(phase, 0, 0))
                log(
                    "SDIO_CONNECT phase$phase 响应=0x${hex(resp.code)}" +
                        "（${responseHint(resp.code)}）",
                )
                if (resp.code != RESPONSE_OK) {
                    log("→ SDIO_CONNECT 在 phase$phase 失败：可能是固件协议版本差异或参数不对")
                    return Result(lines, false)
                }
            }

            for (version in intArrayOf(0x012C, 0x00C8)) {
                val resp = t.transaction(
                    SDIO_GET_EXT_DEVICE_INFO,
                    intArrayOf(version, 1),
                    expectData = true,
                )
                log(
                    "SDIO_GET_EXT_DEVICE_INFO(ver=0x${hex(version)}) " +
                        "响应=0x${hex(resp.code)}（${responseHint(resp.code)}）" +
                        " 数据 ${resp.data?.size ?: 0} 字节",
                )
                if (resp.code == RESPONSE_OK) break
            }

            val prop = t.transaction(
                OP_GET_DEVICE_PROP_VALUE,
                intArrayOf(PROP_LIVE_VIEW_STATUS),
                expectData = true,
            )
            log(
                "GetDevicePropValue(0xD221 LIVE_VIEW_STATUS) 响应=0x${hex(prop.code)}" +
                    "（${responseHint(prop.code)}）" +
                    " 数据=${prop.data?.joinToString(" ") { "%02X".format(it) } ?: "无"}",
            )

            log("")
            log("诊断通过：PTP 会话 + 索尼 SDIO 扩展可用，可以做实时取景（M4.2）")
            return Result(lines, true)
        } catch (t: Throwable) {
            Log.e(TAG, "probe failed", t)
            log("异常：${t.javaClass.simpleName}: ${t.message}")
            return Result(lines, false)
        } finally {
            // 关键清理：会话已建立就必须 CloseSession，否则相机会卡住直到断电/重插
            if (sessionOpened) {
                runCatching { transport?.transaction(OP_CLOSE_SESSION) }
            }
            runCatching { connection.close() }
        }
    }

    // ---------------------------------------------------------------- usb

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
                    "    ep addr=0x${hex(ep.address)} type=${ep.type} dir=${ep.direction} " +
                        "maxPacket=${ep.maxPacketSize}",
                )
            }
        }
    }

    private fun findInterface(device: UsbDevice): Triple<UsbInterface, UsbEndpoint, UsbEndpoint>? {
        val interfaces = (0 until device.interfaceCount).map { device.getInterface(it) }
        fun endpoints(intf: UsbInterface): Pair<UsbEndpoint, UsbEndpoint>? {
            var inEp: UsbEndpoint? = null
            var outEp: UsbEndpoint? = null
            for (i in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(i)
                if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                if (ep.direction == UsbConstants.USB_DIR_IN) inEp = ep else outEp = ep
            }
            return if (inEp != null && outEp != null) inEp to outEp else null
        }

        val candidates = interfaces.mapNotNull { intf ->
            endpoints(intf)?.let { Triple(intf, it.first, it.second) }
        }
        // 优先 PTP 标准接口类 6（Still Image），其次任意带 bulk 收发的接口
        return candidates.firstOrNull { it.first.interfaceClass == 6 }
            ?: candidates.firstOrNull()
    }

    private fun requestPermission(context: Context, manager: UsbManager, device: UsbDevice) {
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            flags = flags or PendingIntent.FLAG_MUTABLE
        }
        val pending = PendingIntent.getBroadcast(context, 0, intent, flags)
        manager.requestPermission(device, pending)
    }

    private fun responseHint(code: Int): String = when (code) {
        0x2001 -> "成功"
        0x2002 -> "通用错误"
        0x2003 -> "会话未打开"
        0x2004 -> "事务 ID 非法"
        0x2005 -> "操作不支持"
        0x2006 -> "参数不支持"
        0x2019 -> "设备忙"
        0xA002 -> "会话已打开"
        else -> "未知响应"
    }

    private fun hex(value: Int): String =
        String.format(Locale.US, "%04X", value and 0xFFFF)

    private const val ACTION_USB_PERMISSION = "com.phonemonitor.USB_PERMISSION"
}
