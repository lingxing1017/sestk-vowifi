package com.furwolf.openvowifi.sim

import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream

/**
 * 可选 Shizuku 辅助发现：免 Root、免电脑，通过本机 Shizuku（无线调试）读取系统
 * `TelephonyDebugService` 中已解析好的完整 16 字节 USIM / ISIM AID。
 */
object ShizukuAidDiscovery {

    const val REQUEST_CODE_PERMISSION = 4091
    private const val MAX_DUMP_BYTES = 4 * 1024 * 1024

    sealed class Status {
        data object NotRunning : Status()
        data object PermissionRequired : Status()
        data object Ready : Status()
        data class Error(val message: String) : Status()
    }

    sealed class QueryResult {
        data class Success(val slots: List<DiscoveredSlotAids>) : QueryResult()
        data class Failure(val message: String) : QueryResult()
    }

    fun checkStatus(): Status {
        return try {
            if (!Shizuku.pingBinder()) return Status.NotRunning
            if (Shizuku.isPreV11()) return Status.Error("Shizuku 版本过旧，请升级至 Shizuku v11+")
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                Status.PermissionRequired
            } else {
                Status.Ready
            }
        } catch (e: Throwable) {
            Status.Error("检测 Shizuku 状态异常：${e.javaClass.simpleName}")
        }
    }

    fun requestPermission() {
        Shizuku.requestPermission(REQUEST_CODE_PERMISSION)
    }

    fun querySlotAids(): QueryResult {
        val status = checkStatus()
        if (status !is Status.Ready) {
            val msg = when (status) {
                Status.NotRunning -> "Shizuku 服务未运行，请先在 Shizuku App 中启动无线调试服务"
                Status.PermissionRequired -> "尚未授予 Shizuku 权限，请授权后重试"
                is Status.Error -> status.message
                Status.Ready -> ""
            }
            return QueryResult.Failure(msg)
        }

        val binder = Shizuku.getBinder()
            ?: return QueryResult.Failure("无法获取 Shizuku Binder，请重新启动 Shizuku 服务")
        val service = IShizukuService.Stub.asInterface(binder)
            ?: return QueryResult.Failure("无法绑定 IShizukuService")

        val commands = listOf(
            arrayOf("dumpsys", "activity", "service", "TelephonyDebugService"),
            arrayOf("dumpsys", "phone")
        )
        var lastErr = ""
        for (cmd in commands) {
            try {
                val dump = runCommand(service, cmd)
                val parsed = TelephonyAidParser.parse(dump)
                if (parsed.isNotEmpty()) {
                    return QueryResult.Success(parsed)
                }
            } catch (e: Throwable) {
                lastErr = "${e.javaClass.simpleName}: ${e.message}"
            }
        }
        val suffix = if (lastErr.isNotBlank()) "（$lastErr）" else ""
        return QueryResult.Failure("未在系统电话服务中读到 USIM/ISIM AID，请确认 SIM 卡已就绪$suffix")
    }

    private fun runCommand(service: IShizukuService, cmd: Array<String>): String {
        val remote: IRemoteProcess = service.newProcess(cmd, null, null)
            ?: throw IllegalStateException("Shizuku newProcess 返回 null")
        try {
            val stdoutBytes = readBounded(remote.inputStream)
            runCatching { remote.errorStream?.close() }
            runCatching { remote.outputStream?.close() }
            runCatching { remote.waitFor() }
            return stdoutBytes.toString(Charsets.UTF_8)
        } finally {
            runCatching { remote.destroy() }
        }
    }

    private fun readBounded(pfd: ParcelFileDescriptor?): ByteArray {
        if (pfd == null) return ByteArray(0)
        val out = ByteArrayOutputStream()
        ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                val remaining = MAX_DUMP_BYTES - out.size()
                if (remaining > 0) {
                    out.write(buf, 0, minOf(n, remaining))
                }
            }
        }
        return out.toByteArray()
    }
}
