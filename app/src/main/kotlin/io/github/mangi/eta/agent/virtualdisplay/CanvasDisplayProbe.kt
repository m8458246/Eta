package io.github.mangi.eta.agent.virtualdisplay

import android.app.ActivityManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.DeviceToolContract
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.core.AndroidAgentLogger
import java.math.BigInteger

/**
 * 外部画布入口的可观测性探针：SurfaceFlinger token、显示状态、目标应用存活。
 *
 * 全部为只读探测，失败一律返回 null，由调用方按「未知」处理，绝不因为探测失败去销毁画布。
 */
internal object CanvasDisplayProbe {

    private const val TOKEN_TIMEOUT_MS = 3_000L
    private const val PIDOF_TIMEOUT_MS = 2_000L

    /** `dumpsys SurfaceFlinger --display-id` 里的 token：19~20 位十进制，或 0x 十六进制。 */
    private val TOKEN_PATTERN = Regex("""\b(\d{15,20}|0[xX][0-9a-fA-F]{12,16})\b""")

    private val PHYSICAL_LINE = Regex("""\(HWC display""", RegexOption.IGNORE_CASE)

    /**
     * 从 `dumpsys SurfaceFlinger --display-id` 输出中取出虚拟画布的 token。
     *
     * 优先级：命中画布名 → 唯一的非物理候选行。多义时返回 null，避免给错 token。
     */
    fun parseDisplayToken(dump: String, displayName: String = CanvasRoutingPolicy.VIRTUAL_DISPLAY_NAME): String? {
        val candidates = dump.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { line ->
                val match = TOKEN_PATTERN.find(line) ?: return@mapNotNull null
                TokenCandidate(
                    token = normalizeToken(match.value),
                    line = line,
                    physical = PHYSICAL_LINE.containsMatchIn(line),
                )
            }
            .toList()
        if (candidates.isEmpty()) return null
        val virtualLines = candidates.filterNot { it.physical }
        virtualLines.firstOrNull { it.line.contains(displayName, ignoreCase = true) }?.let { return it.token }
        // 没有名称命中时只接受唯一候选；多个虚拟屏无法区分，宁可返回 null 也不给错 token。
        return virtualLines.map { it.token }.distinct().singleOrNull()
    }

    /** 十六进制 token 统一转成十进制字符串，调用方按字符串保存不会丢精度。 */
    private fun normalizeToken(raw: String): String =
        if (raw.startsWith("0x") || raw.startsWith("0X")) {
            BigInteger(raw.substring(2), 16).toString()
        } else {
            raw
        }

    /** 按画布名取 token：多会话时每块屏有唯一名字（`EtaAgentVirtualDisplay[<session>]`）。 */
    fun displayTokenForName(context: Context, displayName: String): String? {
        val dump = surfaceFlingerDisplayDump(context) ?: return null
        return parseDisplayToken(dump, displayName)
    }

    private fun surfaceFlingerDisplayDump(context: Context): String? {
        if (!RootAccess.isGranted) return null
        val executor = BoundedRootCommandExecutor(AndroidAgentLogger, rootAvailable = { RootAccess.isGranted })
        val result = try {
            executor.execute("dumpsys SurfaceFlinger --display-id", timeoutMillis = TOKEN_TIMEOUT_MS)
        } finally {
            executor.close()
        }
        return result.stdout.takeIf { result.ok }
    }

    /** `ON` / `DOZE` / `OFF` / `UNKNOWN`；虚拟屏跟随主屏电源状态。 */
    fun displayState(context: Context, displayId: Int): String {
        val manager = context.getSystemService(DisplayManager::class.java) ?: return "UNKNOWN"
        val display = runCatching { manager.getDisplay(displayId) }.getOrNull()
            ?: runCatching { manager.getDisplay(Display.DEFAULT_DISPLAY) }.getOrNull()
            ?: return "UNKNOWN"
        return when (display.state) {
            Display.STATE_ON -> "ON"
            Display.STATE_DOZE, Display.STATE_DOZE_SUSPEND -> "DOZE"
            Display.STATE_OFF -> "OFF"
            else -> "UNKNOWN"
        }
    }

    /**
     * 目标应用是否还有进程。
     *
     * 返回 null 表示无法判定（无 root 且系统接口受限），调用方不得据此销毁画布。
     */
    fun isAppAlive(context: Context, packageName: String): Boolean? {
        if (packageName.isBlank()) return null
        if (RootAccess.isGranted) {
            val executor = BoundedRootCommandExecutor(AndroidAgentLogger, rootAvailable = { RootAccess.isGranted })
            val result = try {
                executor.execute("pidof ${DeviceToolContract.quote(packageName)}", timeoutMillis = PIDOF_TIMEOUT_MS)
            } finally {
                executor.close()
            }
            if (result.errorCode.isBlank() && !result.timedOut) {
                return result.stdout.trim().isNotEmpty()
            }
        }
        return runCatching {
            val manager = context.getSystemService(ActivityManager::class.java) ?: return null
            manager.runningAppProcesses?.any { process ->
                process.processName == packageName || process.processName.startsWith("$packageName:")
            } ?: false
        }.getOrNull()
    }

    private data class TokenCandidate(
        val token: String,
        val line: String,
        val physical: Boolean,
    )
}
