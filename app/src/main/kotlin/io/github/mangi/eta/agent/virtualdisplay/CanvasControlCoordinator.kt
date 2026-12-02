package io.github.mangi.eta.agent.virtualdisplay

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.DeviceToolContract
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

/**
 * 外部调用入口的调度中枢：广播只做参数解析与入队，耗时工作全部在后台线程完成。
 *
 * 设计约束（与内部 GUI 工具、定时任务完全解耦）：
 * - 只调用 [VirtualDisplayController] 既有链路，不复制建屏逻辑；
 * - 单会话串行化，冲突立即回 BUSY，不排队；
 * - 结果写状态文件（先写 `.tmp` 再 rename），调用方轮询该文件；
 * - 不做周期轮询：每次广播入口做一次状态对账，进程重启或异常中断后的残留状态在下次交互时回到 IDLE。
 */
internal object CanvasControlCoordinator {

    const val ACTION_LAUNCH = "io.github.mangi.eta.action.CANVAS_LAUNCH"
    const val ACTION_RELEASE = "io.github.mangi.eta.action.CANVAS_RELEASE"
    const val ACTION_STATUS = "io.github.mangi.eta.action.CANVAS_STATUS"

    const val EXTRA_PACKAGE = "package"
    const val EXTRA_ACTIVITY = "activity"
    const val EXTRA_REQUEST_ID = "request_id"

    const val STATE_IDLE = "IDLE"
    const val STATE_CREATING = "CREATING"
    const val STATE_READY = "READY"
    const val STATE_FAILED = "FAILED"
    const val STATE_BUSY = "BUSY"
    const val STATE_RELEASING = "RELEASING"

    private const val STATE_FILE_NAME = "canvas_state.json"
    private const val OVERALL_TIMEOUT_MS = 25_000L
    private const val FORCE_STOP_TIMEOUT_MS = 5_000L

    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "eta-canvas-control").apply { isDaemon = true }
    }

    /** 仅用于单次请求的兜底超时，不做周期轮询。 */
    private val watchdog = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "eta-canvas-control-watchdog").apply { isDaemon = true }
    }

    private val busy = AtomicBoolean(false)

    @Volatile
    private var activePackageName: String? = null

    @Volatile
    private var timedOutRequestId: String? = null

    fun stateFilePath(context: Context): String =
        stateFile(context.applicationContext)?.absolutePath.orEmpty()

    fun isEnabled(context: Context): Boolean {
        Prefs.initLocal(context)
        return Prefs.isEnabled(Prefs.Keys.AGENT_VIRTUAL_DISPLAY_ENABLED) &&
            Prefs.isEnabled(Prefs.Keys.CANVAS_CONTROL_ENABLED)
    }

    /** 拉起：确保画布存在并在其上启动应用。立即返回，结果写入状态文件。 */
    fun launch(context: Context, packageName: String?, activity: String?, requestId: String?) {
        val appContext = context.applicationContext
        val request = requestId.normalized()
        val target = packageName.normalized()
        if (!isEnabled(appContext)) {
            publish(
                appContext,
                CanvasControlState(
                    state = STATE_FAILED,
                    requestId = request,
                    packageName = target,
                    errorCode = "NOT_SUPPORTED",
                    errorMessage = "虚拟屏或外部调用入口开关未开启",
                ),
            )
            return
        }
        if (target == null) {
            publish(
                appContext,
                CanvasControlState(
                    state = STATE_FAILED,
                    requestId = request,
                    errorCode = "PACKAGE_NOT_FOUND",
                    errorMessage = "缺少 package 参数",
                ),
            )
            return
        }
        if (!busy.compareAndSet(false, true)) {
            publish(
                appContext,
                CanvasControlState(
                    state = STATE_BUSY,
                    requestId = request,
                    packageName = target,
                    errorCode = "BUSY",
                    errorMessage = "已有画布会话在进行",
                ),
            )
            return
        }
        activePackageName = target
        timedOutRequestId = null
        publish(
            appContext,
            CanvasControlState(state = STATE_CREATING, requestId = request, packageName = target),
        )
        val guard = scheduleTimeout(appContext, request)
        worker.execute {
            try {
                runLaunch(appContext, target, activity.normalized(), request)
            } catch (throwable: Throwable) {
                AndroidAgentLogger.warn("Canvas control launch failed: type=${throwable.safeLogType()}")
                fail(appContext, request, target, "APP_LAUNCH_FAILED", "画布启动异常：${throwable.safeLogType()}")
            } finally {
                guard.cancel(false)
                busy.set(false)
                activePackageName = null
            }
        }
    }

    /** 释放：停应用、销毁画布、回到 IDLE。 */
    fun release(context: Context, requestId: String?) {
        val appContext = context.applicationContext
        val request = requestId.normalized()
        if (!isEnabled(appContext)) {
            publish(
                appContext,
                CanvasControlState(
                    state = STATE_FAILED,
                    requestId = request,
                    errorCode = "NOT_SUPPORTED",
                    errorMessage = "虚拟屏或外部调用入口开关未开启",
                ),
            )
            return
        }
        if (!busy.compareAndSet(false, true)) {
            publish(
                appContext,
                CanvasControlState(
                    state = STATE_BUSY,
                    requestId = request,
                    errorCode = "BUSY",
                    errorMessage = "已有画布会话在进行",
                ),
            )
            return
        }
        val snapshot = VirtualDisplayController.snapshots.value
        val target = snapshot.packageName.normalized() ?: activePackageName
        publish(
            appContext,
            CanvasControlState(state = STATE_RELEASING, requestId = request, packageName = target),
        )
        val guard = scheduleTimeout(appContext, request)
        worker.execute {
            try {
                if (target != null) forceStop(appContext, target)
                VirtualDisplayController.release(appContext) { RootAccess.isGranted }
                publish(
                    appContext,
                    CanvasControlState(state = STATE_IDLE, requestId = request, packageName = target),
                )
            } catch (throwable: Throwable) {
                AndroidAgentLogger.warn("Canvas control release failed: type=${throwable.safeLogType()}")
                publish(
                    appContext,
                    CanvasControlState(
                        state = STATE_IDLE,
                        requestId = request,
                        packageName = target,
                        errorCode = "TIMEOUT",
                        errorMessage = "释放过程异常：${throwable.safeLogType()}",
                    ),
                )
            } finally {
                guard.cancel(false)
                busy.set(false)
                activePackageName = null
            }
        }
    }

    /** 状态刷新：只做一次对账，不触发任何建屏/启动动作。 */
    fun status(context: Context) {
        reconcile(context.applicationContext)
    }

    private fun runLaunch(context: Context, packageName: String, activity: String?, requestId: String?) {
        val packageManager = context.packageManager
        val applicationInfo = runCatching { packageManager.getApplicationInfo(packageName, 0) }.getOrNull()
        if (applicationInfo == null) {
            fail(context, requestId, packageName, "PACKAGE_NOT_FOUND", "包名不存在或未安装：$packageName")
            return
        }
        val appName = runCatching { packageManager.getApplicationLabel(applicationInfo).toString() }
            .getOrNull()
            ?.trim()
            .orEmpty()
            .ifBlank { packageName }

        val current = VirtualDisplayController.snapshots.value
        if (current.active && current.packageName == packageName &&
            CanvasRoutingPolicy.isVirtualDisplay(current.displayId)
        ) {
            // 幂等：同一应用已在画布上，直接回 READY，不重建画布。
            publish(
                context,
                CanvasControlState(
                    state = STATE_READY,
                    requestId = requestId,
                    packageName = packageName,
                    displayId = current.displayId,
                ),
            )
            return
        }

        if (!ensureRoot(context)) {
            fail(context, requestId, packageName, "ROOT_UNAVAILABLE", "创建画布所需的 Root 通道不可用")
            return
        }
        val displayId = VirtualDisplayController.ensureVirtualDisplay(context) { RootAccess.isGranted }
        if (displayId == null) {
            fail(context, requestId, packageName, "DISPLAY_CREATE_FAILED", "虚拟屏创建失败")
            return
        }
        val launchIntent = resolveLaunchIntent(packageManager, packageName, activity)
        if (launchIntent == null) {
            VirtualDisplayController.release(context) { RootAccess.isGranted }
            fail(context, requestId, packageName, "APP_LAUNCH_FAILED", "应用没有可启动的入口：$packageName")
            return
        }
        val launchedDisplayId = VirtualDisplayController.launchAppOnVirtualDisplay(
            context = context,
            packageName = packageName,
            appName = appName,
            launchIntent = launchIntent,
            rootAvailable = { RootAccess.isGranted },
        )
        if (launchedDisplayId == null) {
            VirtualDisplayController.release(context) { RootAccess.isGranted }
            fail(context, requestId, packageName, "APP_LAUNCH_FAILED", "应用未能启动到虚拟屏：$packageName")
            return
        }
        if (timedOutRequestId != null && timedOutRequestId == requestId) {
            // 兜底超时已对外宣布失败，这里不再覆盖成 READY。
            return
        }
        publish(
            context,
            CanvasControlState(
                state = STATE_READY,
                requestId = requestId,
                packageName = packageName,
                displayId = launchedDisplayId,
            ),
        )
        AndroidAgentLogger.info("Canvas control ready: displayId=$launchedDisplayId package=$packageName")
    }

    private fun reconcile(context: Context) {
        val snapshot = VirtualDisplayController.snapshots.value
        val displayAlive = snapshot.active && CanvasRoutingPolicy.isVirtualDisplay(snapshot.displayId)
        val current = read(context)
        if (current == null) {
            if (displayAlive) {
                publish(
                    context,
                    CanvasControlState(
                        state = STATE_READY,
                        packageName = snapshot.packageName.normalized(),
                        displayId = snapshot.displayId,
                    ),
                )
            } else {
                publish(context, CanvasControlState(state = STATE_IDLE))
            }
            return
        }
        when (current.state) {
            STATE_READY -> {
                val matches = displayAlive && (current.displayId == null || current.displayId == snapshot.displayId)
                if (matches) {
                    publish(
                        context,
                        current.copy(
                            packageName = snapshot.packageName.normalized() ?: current.packageName,
                            displayId = snapshot.displayId,
                            updatedAt = System.currentTimeMillis(),
                        ),
                    )
                } else {
                    // 看门狗：状态声称 READY 但画布已不存在 → 强制回到 IDLE。
                    publish(context, CanvasControlState(state = STATE_IDLE, requestId = current.requestId))
                }
            }
            STATE_CREATING, STATE_RELEASING, STATE_BUSY -> {
                // 进程被回收或异常中断后遗留的中间态：没有在途任务就回到 IDLE。
                if (busy.get()) {
                    publish(context, current.copy(updatedAt = System.currentTimeMillis()))
                } else {
                    publish(context, CanvasControlState(state = STATE_IDLE, requestId = current.requestId))
                }
            }
            else -> publish(context, current.copy(updatedAt = System.currentTimeMillis()))
        }
    }

    private fun scheduleTimeout(context: Context, requestId: String?): ScheduledFuture<*> =
        watchdog.schedule({
            if (busy.get()) {
                timedOutRequestId = requestId
                AndroidAgentLogger.warn("Canvas control timeout: request=$requestId")
                VirtualDisplayController.release(context) { RootAccess.isGranted }
                publish(
                    context,
                    CanvasControlState(
                        state = STATE_FAILED,
                        requestId = requestId,
                        packageName = activePackageName,
                        errorCode = "TIMEOUT",
                        errorMessage = "画布操作超过 ${OVERALL_TIMEOUT_MS / 1000} 秒未完成",
                    ),
                )
                busy.set(false)
            }
        }, OVERALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)

    private fun fail(
        context: Context,
        requestId: String?,
        packageName: String,
        code: String,
        message: String,
    ) {
        publish(
            context,
            CanvasControlState(
                state = STATE_FAILED,
                requestId = requestId,
                packageName = packageName,
                errorCode = code,
                errorMessage = message,
            ),
        )
        AndroidAgentLogger.warn("Canvas control failed: code=$code package=$packageName")
    }

    private fun ensureRoot(context: Context): Boolean {
        if (RootAccess.isGranted) return true
        RootAccess.awaitOrRetryIfPreviouslyGranted(context, maxWaitMs = 3_000L)
        return RootAccess.isGranted
    }

    private fun resolveLaunchIntent(
        packageManager: PackageManager,
        packageName: String,
        activity: String?,
    ): Intent? {
        val target = activity?.trim()?.takeIf { it.isNotBlank() }
        if (target != null) {
            val flattened = when {
                target.contains("/") -> target
                target.startsWith(".") -> "$packageName$target"
                else -> "$packageName.$target"
            }
            val component = ComponentName.unflattenFromString(flattened)
            if (component != null && runCatching { packageManager.getActivityInfo(component, 0) }.isSuccess) {
                return Intent(Intent.ACTION_MAIN)
                    .setComponent(component)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            }
        }
        return packageManager.getLaunchIntentForPackage(packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        }
    }

    private fun forceStop(context: Context, packageName: String) {
        if (!RootAccess.isGranted) return
        val userId = DeviceToolContract.appUserId(context)
        val executor = BoundedRootCommandExecutor(AndroidAgentLogger, rootAvailable = { RootAccess.isGranted })
        try {
            executor.execute(
                "am force-stop --user $userId ${DeviceToolContract.quote(packageName)}",
                timeoutMillis = FORCE_STOP_TIMEOUT_MS,
            )
        } finally {
            executor.close()
        }
    }

    private fun publish(context: Context, snapshot: CanvasControlState) {
        writeState(context, snapshot)
    }

    private fun stateFile(context: Context): File? {
        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        return File(dir, STATE_FILE_NAME)
    }

    private fun read(context: Context): CanvasControlState? = runCatching {
        val file = stateFile(context)
        if (file == null || !file.isFile) return null
        CanvasControlState.fromJson(JSONObject(file.readText()))
    }.getOrNull()

    /** 先写 `.tmp` 再 rename，避免调用方读到半截 JSON。 */
    private fun writeState(context: Context, snapshot: CanvasControlState) {
        val file = stateFile(context) ?: return
        runCatching {
            file.parentFile?.mkdirs()
            val payload = snapshot.toJson().toString()
            val tmp = File(file.parentFile, "$STATE_FILE_NAME.tmp")
            tmp.writeText(payload)
            if (!tmp.renameTo(file)) {
                file.delete()
                if (!tmp.renameTo(file)) {
                    file.writeText(payload)
                    tmp.delete()
                }
            }
        }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("canvas_control_state_write") {
                "Canvas control state write failed: type=${throwable.safeLogType()}"
            }
        }
    }

    private fun String?.normalized(): String? = this?.trim()?.takeIf { it.isNotBlank() }
}

/** 外部调用入口对外的状态契约；字段名与文档保持一致。 */
internal data class CanvasControlState(
    val state: String,
    val requestId: String? = null,
    val packageName: String? = null,
    val displayId: Int? = null,
    val updatedAt: Long = System.currentTimeMillis(),
    val errorCode: String? = null,
    val errorMessage: String? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("state", state)
        .put("request_id", requestId ?: JSONObject.NULL)
        .put("package", packageName ?: JSONObject.NULL)
        .put("display_id", displayId ?: JSONObject.NULL)
        .put("updated_at", updatedAt)
        .put("error_code", errorCode ?: JSONObject.NULL)
        .put("error_message", errorMessage ?: JSONObject.NULL)

    companion object {
        fun fromJson(json: JSONObject): CanvasControlState = CanvasControlState(
            state = json.optString("state").trim().ifBlank { CanvasControlCoordinator.STATE_IDLE },
            requestId = json.opt("request_id") as? String,
            packageName = json.opt("package") as? String,
            displayId = json.opt("display_id") as? Int,
            updatedAt = json.optLong("updated_at", 0L),
            errorCode = json.opt("error_code") as? String,
            errorMessage = json.opt("error_message") as? String,
        )
    }
}
