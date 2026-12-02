package io.github.mangi.eta.agent.virtualdisplay

import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.view.WindowManager
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType

/**
 * 外部调用入口专用的多会话画布宿主。
 *
 * 与 [VirtualDisplayController]（Agent 自己用的单例画布，带胶囊预览与主屏移交）完全独立：
 * 这里只做「建一块看不见的屏 + 把应用放上去 + 用完回收」，不参与任何 UI。
 * 复用同一套 root 建屏链路（[RootVirtualDisplayBridge] → `VirtualDisplayCommandMain`），
 * 每块画布一个独立 `app_process`，一个会话崩溃不影响其他会话。
 */
internal object CanvasSessionHost {

    /** 会话数上限：每块屏都要 SurfaceFlinger 合成，3 块是本机实测可接受的上限。 */
    const val MAX_SESSIONS = 3

    private val lock = Any()
    private val sessions = linkedMapOf<String, HostedCanvasSession>()

    fun displayNameFor(session: String): String = "${CanvasRoutingPolicy.VIRTUAL_DISPLAY_NAME}[$session]"

    fun find(session: String): HostedCanvasSession? = synchronized(lock) { sessions[session] }

    fun names(): List<String> = synchronized(lock) { sessions.keys.toList() }

    fun snapshot(): List<HostedCanvasSession> = synchronized(lock) { sessions.values.toList() }

    fun count(): Int = synchronized(lock) { sessions.size }

    /** 建一块新画布；失败返回 null（调用方转成 DISPLAY_CREATE_FAILED）。 */
    fun create(
        context: Context,
        session: String,
        packageName: String,
        appName: String,
    ): HostedCanvasSession? {
        val appContext = context.applicationContext
        val manager = appContext.getSystemService(DisplayManager::class.java) ?: return null
        val (width, height, densityDpi) = resolveMetrics(appContext)
        val displayName = displayNameFor(session)
        val frameThread = HandlerThread("eta-canvas-$session")
        var reader: ImageReader? = null
        var bridge: RootVirtualDisplayBridge? = null
        var listener: DisplayManager.DisplayListener? = null
        var accepted = false
        try {
            frameThread.start()
            val frames = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            reader = frames
            // 只为驱动合成，不保留任何帧：取到即关闭，避免缓冲队列占满把应用渲染卡住。
            frames.setOnImageAvailableListener(
                { source -> runCatching { source.acquireLatestImage()?.close() } },
                Handler(frameThread.looper),
            )
            val created = RootVirtualDisplayBridge.create(
                appContext,
                frames.surface,
                width,
                height,
                densityDpi,
                { RootAccess.isGranted },
                displayName = displayName,
            ) { process -> onBridgeDisconnected(session, process) } ?: return null
            bridge = created
            if (!isDisplayUsable(manager, created.displayId)) {
                AndroidAgentLogger.warn("Canvas session display rejected: session=$session id=${created.displayId}")
                return null
            }
            val displayListener = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) = Unit
                override fun onDisplayChanged(displayId: Int) = Unit
                override fun onDisplayRemoved(displayId: Int) {
                    if (displayId == created.displayId) close(session)
                }
            }
            listener = displayListener
            manager.registerDisplayListener(displayListener, Handler(frameThread.looper))
            val hosted = HostedCanvasSession(
                name = session,
                displayName = displayName,
                displayId = created.displayId,
                width = width,
                height = height,
                reader = frames,
                frameThread = frameThread,
                bridge = created,
                manager = manager,
                listener = displayListener,
            )
            hosted.packageName = packageName
            hosted.appName = appName
            synchronized(lock) {
                sessions.remove(session)?.close()
                sessions[session] = hosted
            }
            accepted = true
            AndroidAgentLogger.info("Canvas session ready: session=$session displayId=${created.displayId}")
            return hosted
        } catch (exception: Exception) {
            AndroidAgentLogger.warn("Canvas session create failed: type=${exception.safeLogType()}")
            return null
        } finally {
            if (!accepted) {
                runCatching { listener?.let { manager.unregisterDisplayListener(it) } }
                runCatching { reader?.setOnImageAvailableListener(null, null) }
                runCatching { reader?.close() }
                runCatching { frameThread.quitSafely() }
                runCatching { bridge?.close() }
            }
        }
    }

    fun close(session: String): Boolean {
        val hosted = synchronized(lock) { sessions.remove(session) } ?: return false
        hosted.close()
        return true
    }

    fun closeAll(): Int {
        val all = synchronized(lock) {
            val copy = sessions.values.toList()
            sessions.clear()
            copy
        }
        all.forEach { runCatching { it.close() } }
        return all.size
    }

    /** 按会话核对画布是否还活着；不可用的会话就地回收。 */
    fun pruneDead(context: Context): List<String> {
        val manager = context.getSystemService(DisplayManager::class.java) ?: return emptyList()
        val removed = mutableListOf<String>()
        snapshot().forEach { hosted ->
            val alive = hosted.isAlive && isDisplayUsable(manager, hosted.displayId)
            if (!alive && close(hosted.name)) removed += hosted.name
        }
        return removed
    }

    private fun onBridgeDisconnected(session: String, process: Process) {
        val hosted = synchronized(lock) {
            val current = sessions[session] ?: return
            if (current.bridgeProcess !== process) return
            sessions.remove(session)
            current
        }
        runCatching { hosted.close() }
        AndroidAgentLogger.warn("Canvas session bridge exited: session=$session")
    }

    private fun isDisplayUsable(manager: DisplayManager, displayId: Int): Boolean = runCatching {
        val display = manager.getDisplay(displayId) ?: return@runCatching false
        display.isValid && CanvasRoutingPolicy.hasRequiredDisplayFlags(display.flags)
    }.getOrDefault(false)

    private fun resolveMetrics(context: Context): Triple<Int, Int, Int> {
        val dm = context.resources.displayMetrics
        var width = dm.widthPixels.coerceAtLeast(720)
        var height = dm.heightPixels.coerceAtLeast(1280)
        val density = dm.densityDpi.coerceIn(160, 640)
        runCatching {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            val point = android.graphics.Point()
            @Suppress("DEPRECATION")
            wm?.defaultDisplay?.getRealSize(point)
            if (point.x > 0 && point.y > 0) {
                width = point.x
                height = point.y
            }
        }
        return Triple(width, height, density)
    }
}

/** 一块外部会话画布。生命周期只由 [CanvasSessionHost] 管理。 */
internal class HostedCanvasSession(
    val name: String,
    val displayName: String,
    val displayId: Int,
    val width: Int,
    val height: Int,
    private val reader: ImageReader,
    private val frameThread: HandlerThread,
    private val bridge: RootVirtualDisplayBridge,
    private val manager: DisplayManager,
    private val listener: DisplayManager.DisplayListener,
) {
    @Volatile
    var packageName: String = ""

    @Volatile
    var appName: String = ""

    @Volatile
    var closed: Boolean = false
        private set

    val bridgeProcess: Process get() = bridge.process

    val isAlive: Boolean get() = !closed && bridge.isAlive

    fun close() {
        if (closed) return
        closed = true
        runCatching { manager.unregisterDisplayListener(listener) }
        runCatching { reader.setOnImageAvailableListener(null, null) }
        runCatching { reader.close() }
        runCatching { frameThread.quitSafely() }
        runCatching { bridge.close() }
    }
}
