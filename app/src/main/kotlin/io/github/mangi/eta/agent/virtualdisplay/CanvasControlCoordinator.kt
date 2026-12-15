package io.github.mangi.eta.agent.virtualdisplay

import android.app.ActivityOptions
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject

/**
 * 外部调用入口的调度中枢（多会话）。
 *
 * 设计约束（与内部 GUI 工具、定时任务、[VirtualDisplayController] 完全解耦）：
 * - 每块画布由 [CanvasSessionHost] 独立承载，一个会话一块 display、一个 `app_process`；
 * - 不传 `session` 时用 `default`，行为与 v2 完全一致；
 * - 会话级冲突（同一会话被别的应用占用）回 `FAILED` + `BUSY`，换包必须显式 `CANVAS_REPLACE`；
 * - 结果写状态文件（先写 `.tmp` 再 rename），`sessions` 与顶层 `default` 镜像在同一次写入里更新；
 * - 每次广播入口先写 `last_seen_*` 心跳，再写业务状态；
 * - 不做周期轮询：每次广播入口做一次状态对账。
 */
internal object CanvasControlCoordinator {

    const val ACTION_LAUNCH = "io.github.mangi.eta.action.CANVAS_LAUNCH"
    const val ACTION_RELEASE = "io.github.mangi.eta.action.CANVAS_RELEASE"
    const val ACTION_STATUS = "io.github.mangi.eta.action.CANVAS_STATUS"
    const val ACTION_REPLACE = "io.github.mangi.eta.action.CANVAS_REPLACE"
    const val ACTION_LIST = "io.github.mangi.eta.action.CANVAS_LIST"
    const val ACTION_RELEASE_ALL = "io.github.mangi.eta.action.CANVAS_RELEASE_ALL"

    const val EXTRA_PACKAGE = "package"
    const val EXTRA_ACTIVITY = "activity"
    const val EXTRA_REQUEST_ID = "request_id"
    const val EXTRA_SESSION = "session"

    const val ACTION_NAME_LAUNCH = "CANVAS_LAUNCH"
    const val ACTION_NAME_RELEASE = "CANVAS_RELEASE"
    const val ACTION_NAME_STATUS = "CANVAS_STATUS"
    const val ACTION_NAME_REPLACE = "CANVAS_REPLACE"
    const val ACTION_NAME_LIST = "CANVAS_LIST"
    const val ACTION_NAME_RELEASE_ALL = "CANVAS_RELEASE_ALL"

    const val STATE_IDLE = "IDLE"
    const val STATE_CREATING = "CREATING"
    const val STATE_READY = "READY"
    const val STATE_FAILED = "FAILED"
    const val STATE_BUSY = "BUSY"
    const val STATE_RELEASING = "RELEASING"

    const val WARNING_DISPLAY_DOZING = "DISPLAY_DOZING"
    const val WARNING_DISPLAY_OFF = "DISPLAY_OFF"
    const val WARNING_TOKEN_UNAVAILABLE = "DISPLAY_TOKEN_UNAVAILABLE"
    const val WARNING_APP_NOT_RUNNING = "APP_NOT_RUNNING"
    const val WARNING_DISPLAY_GONE = "DISPLAY_GONE"

    const val DEFAULT_SESSION = "default"
    const val SCHEMA_VERSION = 3

    private const val STATE_FILE_NAME = "canvas_state.json"
    private const val OVERALL_TIMEOUT_MS = 25_000L
    private const val FORCE_STOP_TIMEOUT_MS = 5_000L

    /** 刚写完 READY 的宽限期内不做过期对账，避免启动瞬间的进程状态抖动误杀画布。 */
    private const val APP_ALIVE_GRACE_MS = 3_000L

    /** FAILED 结果至少保留这么久，避免调用方还没读到就被对账覆盖。 */
    private const val FAILED_GRACE_MS = 5_000L

    private val SESSION_PATTERN = Regex("^[a-z0-9_-]{1,16}$")

    private val stateLock = Any()

    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "eta-canvas-control").apply { isDaemon = true }
    }

    /** 仅用于单次请求的兜底超时，不做周期轮询。 */
    private val watchdog = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "eta-canvas-control-watchdog").apply { isDaemon = true }
    }

    /**
     * 正在执行的会话 → 本次请求的令牌；存在即表示该会话忙。
     *
     * 用令牌而不是 request_id：调用方可以不传 request_id，两个请求会撞成同一个值；
     * 令牌还用来判断「超时后仍在跑的旧 worker」是否还能写状态。
     */
    private val inFlight = ConcurrentHashMap<String, String>()

    private val requestTokens = AtomicLong()

    private fun nextRequestToken(): String = "canvas-req-${requestTokens.incrementAndGet()}"

    /** 本次请求是否仍然持有会话的执行权（没超时、没被 release-all 作废）。 */
    private fun isActive(session: String, token: String): Boolean = inFlight[session] == token

    @Volatile
    private var appContext: Context? = null

    fun stateFilePath(context: Context): String =
        stateFile(context.applicationContext)?.absolutePath.orEmpty()

    fun isEnabled(context: Context): Boolean {
        Prefs.initLocal(context)
        return Prefs.isEnabled(Prefs.Keys.AGENT_VIRTUAL_DISPLAY_ENABLED) &&
            Prefs.isEnabled(Prefs.Keys.CANVAS_CONTROL_ENABLED)
    }

    /** 接收器入口心跳：权限已由系统校验通过，这里只记录「收到了哪个请求」。 */
    fun markSeen(context: Context, actionName: String, requestId: String?) {
        attach(context)
        synchronized(stateLock) {
            val file = readFile(context)
            writeFile(
                context,
                file.copy(
                    lastSeenRequestId = requestId.normalized(),
                    lastSeenAction = actionName,
                    lastSeenAt = System.currentTimeMillis(),
                    updatedAt = System.currentTimeMillis(),
                ),
            )
        }
    }

    fun launch(context: Context, session: String?, packageName: String?, activity: String?, requestId: String?) =
        submitLaunch(context, session, packageName, activity, requestId, allowReplace = false)

    fun replace(context: Context, session: String?, packageName: String?, activity: String?, requestId: String?) =
        submitLaunch(context, session, packageName, activity, requestId, allowReplace = true)

    fun release(context: Context, session: String?, requestId: String?) {
        attach(context)
        val name = session.normalized() ?: DEFAULT_SESSION
        val request = requestId.normalized()
        if (!isSessionValid(name)) {
            publish(name, CanvasControlState(state = STATE_FAILED, session = name, errorCode = "SESSION_INVALID", errorMessage = "会话名需匹配 $SESSION_PATTERN"))
            return
        }
        // 清理路径不看开关：开关关掉后仍要能把已经存在的画布收掉。
        val hosted = CanvasSessionHost.find(name)
        val recorded = readFile(context).sessions[name]
        if (hosted == null && recorded == null) {
            publish(name, CanvasControlState(state = STATE_FAILED, session = name, requestId = request, errorCode = "SESSION_NOT_FOUND", errorMessage = "会话 $name 不存在"))
            return
        }
        val token = nextRequestToken()
        if (inFlight.putIfAbsent(name, token) != null) {
            publish(name, CanvasControlState(state = STATE_BUSY, session = name, requestId = request, errorCode = "BUSY", errorMessage = "会话 $name 有请求正在执行"))
            return
        }
        val startedAt = System.currentTimeMillis()
        val generation = nextGeneration(context, name)
        val target = hosted?.packageName?.normalized() ?: recorded?.packageName?.normalized()
        publish(name, CanvasControlState(state = STATE_RELEASING, session = name, generation = generation, requestId = request, packageName = target, displayId = hosted?.displayId, elapsedMs = 0L))
        val guard = scheduleTimeout(name, token, request)
        worker.execute {
            try {
                if (target != null) forceStop(context, target)
                CanvasSessionHost.close(name)
                publishIfActive(
                    name,
                    token,
                    CanvasControlState(
                        state = STATE_IDLE,
                        session = name,
                        generation = generation,
                        requestId = request,
                        elapsedMs = System.currentTimeMillis() - startedAt,
                    ),
                )
            } catch (throwable: Throwable) {
                AndroidAgentLogger.warn("Canvas session release failed: type=${throwable.safeLogType()}")
                publishIfActive(
                    name,
                    token,
                    CanvasControlState(
                        state = STATE_IDLE,
                        session = name,
                        generation = generation,
                        requestId = request,
                        elapsedMs = System.currentTimeMillis() - startedAt,
                        warning = "RELEASE_FAILED",
                    ),
                )
            } finally {
                guard.cancel(false)
                inFlight.remove(name, token)
            }
        }
    }

    fun releaseAll(context: Context, requestId: String?) {
        attach(context)
        val request = requestId.normalized()
        // 与单会话 RELEASE 对齐：先记下画布上的应用，关屏后再停进程，避免残留后台进程。
        val targets = (CanvasSessionHost.snapshot().mapNotNull { it.packageName.normalized() } +
            readFile(context).sessions.values.mapNotNull { it.packageName.normalized() }).distinct()
        // 作废所有在途请求：它们的终态写入会被令牌校验挡掉，自己建的画布也会自行回收。
        inFlight.clear()
        CanvasSessionHost.closeAll()
        if (RootAccess.isGranted) targets.forEach { forceStop(context, it) }
        synchronized(stateLock) {
            val file = readFile(context)
            writeFile(
                context,
                file.copy(
                    sessions = emptyMap(),
                    lastSeenRequestId = request ?: file.lastSeenRequestId,
                    updatedAt = System.currentTimeMillis(),
                ),
            )
        }
        AndroidAgentLogger.info("Canvas sessions released all: stopped=${targets.size}")
    }

    /** 状态刷新：对账全部（或指定）会话，不触发建屏/启动。 */
    fun status(context: Context, session: String?) {
        attach(context)
        CanvasSessionHost.pruneDead(context)
        val file = readFile(context)
        val targets = session.normalized()?.let { listOf(it) }
            ?: (file.sessions.keys + CanvasSessionHost.names()).distinct()
        // 一次广播只写一次状态文件：对账 N 个会话原来是 N 次全量读改写。
        val updates = LinkedHashMap<String, CanvasControlState>()
        targets.forEach { name ->
            reconcileSession(context, name, file.sessions[name])?.let { updates[name] = it }
        }
        publishAll(updates)
    }

    /** 只读对账：返回需要落盘的新状态，不需要变化时返回 null。 */
    private fun reconcileSession(context: Context, session: String, current: CanvasControlState?): CanvasControlState? {
        val hosted = CanvasSessionHost.find(session)
        if (hosted == null) {
            return when (current?.state) {
                STATE_READY, STATE_CREATING, STATE_RELEASING, STATE_BUSY ->
                    CanvasControlState(
                        state = STATE_IDLE,
                        session = session,
                        generation = current?.generation ?: 0,
                        requestId = current?.requestId,
                        warning = WARNING_DISPLAY_GONE,
                    )
                else -> null
            }
        }
        if (inFlight.containsKey(session)) return null
        if (current?.state == STATE_FAILED && System.currentTimeMillis() - current.updatedAt < FAILED_GRACE_MS) return null
        val target = hosted.packageName.normalized() ?: current?.packageName
        val graceOver = current == null || System.currentTimeMillis() - current.updatedAt > APP_ALIVE_GRACE_MS
        val alive = if (target != null && graceOver) CanvasDisplayProbe.isAppAlive(context, target) else null
        if (alive == false) {
            CanvasSessionHost.close(session)
            return CanvasControlState(
                state = STATE_IDLE,
                session = session,
                generation = current?.generation ?: 0,
                requestId = current?.requestId,
                warning = WARNING_APP_NOT_RUNNING,
            )
        }
        val displayState = CanvasDisplayProbe.displayState(context, hosted.displayId)
        val token = current?.displayToken ?: CanvasDisplayProbe.displayTokenForName(context, hosted.displayName)
        return CanvasControlState(
            state = STATE_READY,
            session = session,
            generation = current?.generation ?: 0,
            requestId = current?.requestId,
            packageName = target,
            displayId = hosted.displayId,
            displayToken = token,
            displayState = displayState,
            appAlive = alive ?: current?.appAlive ?: true,
            warning = warningFor(displayState, token),
            elapsedMs = current?.elapsedMs,
            updatedAt = System.currentTimeMillis(),
        )
    }

    private fun submitLaunch(
        context: Context,
        sessionName: String?,
        packageName: String?,
        activity: String?,
        requestId: String?,
        allowReplace: Boolean,
    ) {
        attach(context)
        val session = sessionName.normalized() ?: DEFAULT_SESSION
        val request = requestId.normalized()
        val target = packageName.normalized()
        if (!isSessionValid(session)) {
            publish(session, CanvasControlState(state = STATE_FAILED, session = session, requestId = request, errorCode = "SESSION_INVALID", errorMessage = "会话名需匹配 $SESSION_PATTERN"))
            return
        }
        if (!isEnabled(context)) {
            publish(session, CanvasControlState(state = STATE_FAILED, session = session, requestId = request, packageName = target, errorCode = "NOT_SUPPORTED", errorMessage = "虚拟屏或外部调用入口开关未开启"))
            return
        }
        if (target == null) {
            publish(session, CanvasControlState(state = STATE_FAILED, session = session, requestId = request, errorCode = "PACKAGE_NOT_FOUND", errorMessage = "缺少 package 参数"))
            return
        }
        val occupant = CanvasSessionHost.find(session)?.packageName?.normalized()
        if (!allowReplace && occupant != null && occupant != target) {
            publish(
                session,
                CanvasControlState(
                    state = STATE_FAILED,
                    session = session,
                    requestId = request,
                    packageName = target,
                    displayId = CanvasSessionHost.find(session)?.displayId,
                    errorCode = "BUSY",
                    errorMessage = "会话 $session 已被 $occupant 占用；切换应用请调用 CANVAS_REPLACE",
                ),
            )
            return
        }
        val creating = CanvasSessionHost.find(session) == null
        if (creating && CanvasSessionHost.count() >= CanvasSessionHost.MAX_SESSIONS) {
            publish(session, CanvasControlState(state = STATE_FAILED, session = session, requestId = request, packageName = target, errorCode = "SESSION_LIMIT", errorMessage = "会话数已达上限 ${CanvasSessionHost.MAX_SESSIONS}，请先释放不用的会话"))
            return
        }
        val requestToken = nextRequestToken()
        if (inFlight.putIfAbsent(session, requestToken) != null) {
            publish(session, CanvasControlState(state = STATE_BUSY, session = session, requestId = request, packageName = target, errorCode = "BUSY", errorMessage = "会话 $session 有请求正在执行"))
            return
        }
        val startedAt = System.currentTimeMillis()
        val generation = nextGeneration(context, session)
        publish(
            session,
            CanvasControlState(
                state = STATE_CREATING,
                session = session,
                generation = generation,
                requestId = request,
                packageName = target,
                elapsedMs = 0L,
            ),
        )
        val guard = scheduleTimeout(session, requestToken, request)
        worker.execute {
            try {
                runLaunch(context, session, target, activity.normalized(), request, startedAt, generation, allowReplace, requestToken)
            } catch (throwable: Throwable) {
                AndroidAgentLogger.warn("Canvas session launch failed: type=${throwable.safeLogType()}")
                fail(session, requestToken, request, target, generation, "APP_LAUNCH_FAILED", "画布启动异常：${throwable.safeLogType()}")
            } finally {
                guard.cancel(false)
                inFlight.remove(session, requestToken)
            }
        }
    }

    private fun runLaunch(
        context: Context,
        session: String,
        packageName: String,
        activity: String?,
        requestId: String?,
        startedAt: Long,
        generation: Int,
        allowReplace: Boolean,
        requestToken: String,
    ) {
        val packageManager = context.packageManager
        val applicationInfo = runCatching { packageManager.getApplicationInfo(packageName, 0) }.getOrNull()
        if (applicationInfo == null) {
            fail(session, requestToken, requestId, packageName, generation, "PACKAGE_NOT_FOUND", "包名不存在或未安装：$packageName")
            return
        }
        val appName = runCatching { packageManager.getApplicationLabel(applicationInfo).toString() }
            .getOrNull()
            ?.trim()
            .orEmpty()
            .ifBlank { packageName }

        val existing = CanvasSessionHost.find(session)
        if (existing != null && existing.packageName == packageName && existing.isAlive &&
            CanvasDisplayProbe.isAppAlive(context, packageName) != false
        ) {
            // 幂等：同一应用已在该会话的画布上且进程还活着，直接回 READY。
            ready(context, session, requestToken, requestId, packageName, existing.displayId, startedAt, generation)
            return
        }
        if (!ensureRoot(context)) {
            fail(session, requestToken, requestId, packageName, generation, "ROOT_UNAVAILABLE", "创建画布所需的 Root 通道不可用")
            return
        }
        if (!isActive(session, requestToken)) return
        val hosted = existing ?: CanvasSessionHost.create(context, session, packageName, appName)
        if (hosted == null) {
            fail(session, requestToken, requestId, packageName, generation, "DISPLAY_CREATE_FAILED", "虚拟屏创建失败")
            return
        }
        if (!isActive(session, requestToken)) {
            // 已经超时或被作废：只回收自己刚建的画布，绝不覆盖后来请求的状态。
            if (existing == null) closeIfOwned(session, hosted)
            return
        }
        publish(
            session,
            CanvasControlState(
                state = STATE_CREATING,
                session = session,
                generation = generation,
                requestId = requestId,
                packageName = packageName,
                displayId = hosted.displayId,
                elapsedMs = System.currentTimeMillis() - startedAt,
            ),
        )
        val launchIntent = resolveLaunchIntent(packageManager, packageName, activity)
        if (launchIntent == null) {
            closeIfOwned(session, hosted)
            fail(session, requestToken, requestId, packageName, generation, "APP_LAUNCH_FAILED", "应用没有可启动的入口：$packageName")
            return
        }
        val previous = existing?.packageName?.normalized()
        if (allowReplace && previous != null && previous != packageName && isActive(session, requestToken)) {
            // 显式换包：清掉上一块画布上的应用，避免两个前台任务叠在一起。
            forceStop(context, previous)
        }
        if (!isActive(session, requestToken)) {
            if (existing == null) closeIfOwned(session, hosted)
            return
        }
        if (!launchOnDisplay(context, hosted.displayId, launchIntent)) {
            closeIfOwned(session, hosted)
            fail(session, requestToken, requestId, packageName, generation, "APP_LAUNCH_FAILED", "应用未能启动到虚拟屏：$packageName")
            return
        }
        hosted.packageName = packageName
        hosted.appName = appName
        ready(context, session, requestToken, requestId, packageName, hosted.displayId, startedAt, generation)
        AndroidAgentLogger.info("Canvas session ready: session=$session displayId=${hosted.displayId} package=$packageName")
    }

    /** 只关掉「当前仍注册在会话上」的那块画布，避免超时的旧 worker 误杀新请求建的画布。 */
    private fun closeIfOwned(session: String, hosted: HostedCanvasSession) {
        if (CanvasSessionHost.find(session) === hosted) CanvasSessionHost.close(session)
    }

    private fun ready(
        context: Context,
        session: String,
        requestToken: String,
        requestId: String?,
        packageName: String,
        displayId: Int,
        startedAt: Long,
        generation: Int,
    ) {
        if (!isActive(session, requestToken)) return
        val displayName = CanvasSessionHost.displayNameFor(session)
        val token = CanvasDisplayProbe.displayTokenForName(context, displayName)
        val displayState = CanvasDisplayProbe.displayState(context, displayId)
        publish(
            session,
            CanvasControlState(
                state = STATE_READY,
                session = session,
                generation = generation,
                requestId = requestId,
                packageName = packageName,
                displayId = displayId,
                displayToken = token,
                displayState = displayState,
                appAlive = true,
                warning = warningFor(displayState, token),
                elapsedMs = System.currentTimeMillis() - startedAt,
            ),
        )
    }

    private fun warningFor(displayState: String?, token: String?): String? = when {
        displayState == "DOZE" -> WARNING_DISPLAY_DOZING
        displayState == "OFF" -> WARNING_DISPLAY_OFF
        token == null -> WARNING_TOKEN_UNAVAILABLE
        else -> null
    }

    private fun launchOnDisplay(context: Context, displayId: Int, launchIntent: Intent): Boolean {
        if (RootAccess.isGranted) {
            val userId = DeviceToolContract.appUserId(context)
            val component = launchIntent.component?.flattenToShortString()
            if (!component.isNullOrBlank()) {
                val executor = BoundedRootCommandExecutor(AndroidAgentLogger, rootAvailable = { RootAccess.isGranted })
                val ok = try {
                    executor.execute(
                        "am start --user $userId --display $displayId -n ${DeviceToolContract.quote(component)}",
                        timeoutMillis = 6_000L,
                    ).exitCode == 0
                } finally {
                    executor.close()
                }
                if (ok) return true
            }
        }
        return runCatching {
            val intent = Intent(launchIntent).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            }
            val options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId)
            context.startActivity(intent, options.toBundle())
            true
        }.getOrDefault(false)
    }

    private fun nextGeneration(context: Context, session: String): Int {
        val previous = readFile(context).sessions[session]?.generation ?: 0
        return if (previous < Int.MAX_VALUE) previous + 1 else previous
    }

    private fun scheduleTimeout(session: String, requestToken: String, requestId: String?): ScheduledFuture<*> =
        watchdog.schedule({
            val hosted = CanvasSessionHost.find(session)
            // 条件移除即「本次超时抢到了收尾权」；旧 worker 之后的写入会被令牌校验挡掉。
            if (inFlight.remove(session, requestToken)) {
                AndroidAgentLogger.warn("Canvas session timeout: session=$session request=$requestId")
                if (hosted != null) closeIfOwned(session, hosted)
                publish(
                    session,
                    CanvasControlState(
                        state = STATE_FAILED,
                        session = session,
                        requestId = requestId,
                        errorCode = "TIMEOUT",
                        errorMessage = "画布操作超过 ${OVERALL_TIMEOUT_MS / 1000} 秒未完成",
                    ),
                )
            }
        }, OVERALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)

    private fun fail(
        session: String,
        requestToken: String,
        requestId: String?,
        packageName: String,
        generation: Int,
        code: String,
        message: String,
    ) {
        if (!isActive(session, requestToken)) return
        publish(
            session,
            CanvasControlState(
                state = STATE_FAILED,
                session = session,
                generation = generation,
                requestId = requestId,
                packageName = packageName,
                errorCode = code,
                errorMessage = message,
            ),
        )
        AndroidAgentLogger.warn("Canvas session failed: session=$session code=$code package=$packageName")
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

    private fun attach(context: Context) {
        if (appContext == null) appContext = context.applicationContext
    }

    internal fun isSessionValid(session: String): Boolean = SESSION_PATTERN.matches(session)

    /** 单会话写入：与 `sessions` 顶层镜像在同一次原子写入里完成。 */
    private fun publish(session: String, snapshot: CanvasControlState) {
        publishAll(mapOf(session to snapshot))
    }

    /** 只有本次请求仍持有会话执行权时才写入（超时/被作废的旧 worker 不得覆盖新状态）。 */
    private fun publishIfActive(session: String, requestToken: String, snapshot: CanvasControlState) {
        if (!isActive(session, requestToken)) return
        publish(session, snapshot)
    }

    /** 批量写入：一次读改写落盘多个会话（STATUS / LIST 对账用）。 */
    private fun publishAll(snapshots: Map<String, CanvasControlState>) {
        if (snapshots.isEmpty()) return
        val context = appContext ?: return
        synchronized(stateLock) {
            val file = readFile(context)
            val sessions = LinkedHashMap(file.sessions)
            snapshots.forEach { (session, snapshot) ->
                sessions[session] = snapshot.copy(session = session, updatedAt = snapshot.updatedAt)
            }
            writeFile(context, file.copy(sessions = sessions, updatedAt = System.currentTimeMillis()))
        }
    }

    private fun stateFile(context: Context): File? {
        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        return File(dir, STATE_FILE_NAME)
    }

    private fun readFile(context: Context): CanvasControlFile = runCatching {
        val file = stateFile(context)
        if (file == null || !file.isFile) return CanvasControlFile()
        CanvasControlFile.fromJson(JSONObject(file.readText()))
    }.getOrDefault(CanvasControlFile())

    /** 先写 `.tmp` 再 rename，避免调用方读到半截 JSON。 */
    private fun writeFile(context: Context, model: CanvasControlFile) {
        val file = stateFile(context) ?: return
        runCatching {
            file.parentFile?.mkdirs()
            // 每次落盘顺手裁掉陈旧条目：会话名是调用方自由命名的，不裁剪会无限堆积。
            val payload = model.pruned(CanvasSessionHost.names().toSet(), System.currentTimeMillis()).toJson().toString()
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

/** 单个会话对外的状态契约；字段名与文档保持一致，只增不改。 */
internal data class CanvasControlState(
    val state: String,
    val session: String? = null,
    val generation: Int = 0,
    val requestId: String? = null,
    val packageName: String? = null,
    val displayId: Int? = null,
    val displayToken: String? = null,
    val displayState: String? = null,
    val appAlive: Boolean? = null,
    val warning: String? = null,
    val elapsedMs: Long? = null,
    val updatedAt: Long = System.currentTimeMillis(),
    val errorCode: String? = null,
    val errorMessage: String? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("state", state)
        .put("session", session ?: JSONObject.NULL)
        .put("generation", generation)
        .put("request_id", requestId ?: JSONObject.NULL)
        .put("package", packageName ?: JSONObject.NULL)
        .put("display_id", displayId ?: JSONObject.NULL)
        .put("display_token", displayToken ?: JSONObject.NULL)
        .put("display_state", displayState ?: JSONObject.NULL)
        .put("app_alive", appAlive ?: JSONObject.NULL)
        .put("warning", warning ?: JSONObject.NULL)
        .put("elapsed_ms", elapsedMs ?: JSONObject.NULL)
        .put("updated_at", updatedAt)
        .put("error_code", errorCode ?: JSONObject.NULL)
        .put("error_message", errorMessage ?: JSONObject.NULL)

    companion object {
        fun fromJson(json: JSONObject): CanvasControlState = CanvasControlState(
            state = json.optString("state").trim().ifBlank { CanvasControlCoordinator.STATE_IDLE },
            session = json.opt("session") as? String,
            generation = json.optInt("generation", 0),
            requestId = json.opt("request_id") as? String,
            packageName = json.opt("package") as? String,
            displayId = json.opt("display_id") as? Int,
            displayToken = json.opt("display_token") as? String,
            displayState = json.opt("display_state") as? String,
            appAlive = json.opt("app_alive") as? Boolean,
            warning = json.opt("warning") as? String,
            elapsedMs = (json.opt("elapsed_ms") as? Number)?.toLong(),
            updatedAt = json.optLong("updated_at", 0L),
            errorCode = json.opt("error_code") as? String,
            errorMessage = json.opt("error_message") as? String,
        )
    }
}

/**
 * 状态文件模型（schema v3）：`sessions` 是事实源，顶层字段是 `default` 会话的镜像，
 * 保证不传 session 的老调用方零改动可读。
 */
internal data class CanvasControlFile(
    val schemaVersion: Int = CanvasControlCoordinator.SCHEMA_VERSION,
    val lastSeenRequestId: String? = null,
    val lastSeenAction: String? = null,
    val lastSeenAt: Long? = null,
    val updatedAt: Long = 0L,
    val sessions: Map<String, CanvasControlState> = emptyMap(),
) {
    fun toJson(): JSONObject {
        val root = JSONObject()
            .put("schema_version", schemaVersion)
            .put("count", sessions.size)
        val map = JSONObject()
        sessions.forEach { (name, state) -> map.put(name, state.toJson()) }
        root.put("sessions", map)
        val mirror = (sessions[CanvasControlCoordinator.DEFAULT_SESSION]
            ?: CanvasControlState(state = CanvasControlCoordinator.STATE_IDLE)).toJson()
        mirror.remove("session")
        mirror.keys().forEach { key -> root.put(key, mirror.opt(key)) }
        root.put("last_seen_request_id", lastSeenRequestId ?: JSONObject.NULL)
        root.put("last_seen_action", lastSeenAction ?: JSONObject.NULL)
        root.put("last_seen_at", lastSeenAt ?: JSONObject.NULL)
        root.put("updated_at", updatedAt)
        return root
    }

    /**
     * 裁掉陈旧会话条目，避免状态文件无限膨胀（每次落盘都要整份读改写）。
     *
     * 只丢「没有画布托管 + 处于 IDLE/FAILED + 超过 [STALE_SESSION_MS] 没动过」的条目，
     * 仍被托管的会话与近期活跃的会话一律保留；另外用 [MAX_RETAINED_SESSIONS] 兜一个硬上限。
     */
    fun pruned(activeSessions: Set<String>, now: Long): CanvasControlFile {
        if (sessions.isEmpty()) return this
        val kept = LinkedHashMap<String, CanvasControlState>()
        sessions.forEach { (name, state) ->
            val droppable = name !in activeSessions &&
                (state.state == CanvasControlCoordinator.STATE_IDLE ||
                    state.state == CanvasControlCoordinator.STATE_FAILED) &&
                now - state.updatedAt > STALE_SESSION_MS
            if (!droppable) kept[name] = state
        }
        val overflow = kept.size - MAX_RETAINED_SESSIONS
        if (overflow > 0) {
            kept.entries
                .filter { it.key !in activeSessions }
                .sortedBy { it.value.updatedAt }
                .take(overflow)
                .forEach { kept.remove(it.key) }
        }
        return if (kept.size == sessions.size) this else copy(sessions = kept)
    }

    companion object {
        /** 非托管 IDLE/FAILED 条目保留时长：7 天。 */
        const val STALE_SESSION_MS = 7L * 24 * 60 * 60 * 1000

        /** 状态文件里最多保留的会话条目数（仍被托管的会话不受此限）。 */
        const val MAX_RETAINED_SESSIONS = 24

        fun fromJson(json: JSONObject): CanvasControlFile {
            val version = json.optInt("schema_version", 2)
            val sessionsJson = json.optJSONObject("sessions")
            val sessions: Map<String, CanvasControlState> =
                if (version >= CanvasControlCoordinator.SCHEMA_VERSION && sessionsJson != null) {
                    val parsed = LinkedHashMap<String, CanvasControlState>()
                    sessionsJson.keys().forEach { name ->
                        sessionsJson.optJSONObject(name)?.let { parsed[name] = CanvasControlState.fromJson(it) }
                    }
                    parsed
                } else {
                    // v1/v2：整个文件就是一个 default 会话。
                    mapOf(CanvasControlCoordinator.DEFAULT_SESSION to CanvasControlState.fromJson(json))
                }
            return CanvasControlFile(
                schemaVersion = CanvasControlCoordinator.SCHEMA_VERSION,
                lastSeenRequestId = json.opt("last_seen_request_id") as? String,
                lastSeenAction = json.opt("last_seen_action") as? String,
                lastSeenAt = (json.opt("last_seen_at") as? Number)?.toLong(),
                updatedAt = json.optLong("updated_at", 0L),
                sessions = sessions,
            )
        }
    }
}
