package io.github.mangi.eta.agent.virtualdisplay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.mangi.eta.core.AndroidAgentLogger

/**
 * 外部调用入口：只接受显式广播（`-n io.github.mangi.eta/.agent.virtualdisplay.CanvasControlReceiver`），
 * 由签名级权限 `io.github.mangi.eta.permission.CONTROL_CANVAS` 保护，普通三方应用无法送达。
 *
 * [onReceive] 先写 `last_seen_*` 心跳（调用方据此判断是否送达），再做参数解析与入队；
 * 耗时工作全部交给 [CanvasControlCoordinator] 的后台线程，调用方通过状态文件轮询结果。
 */
internal class CanvasControlReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val appContext = context.applicationContext
        val requestId = intent.getStringExtra(CanvasControlCoordinator.EXTRA_REQUEST_ID)
        val session = intent.getStringExtra(CanvasControlCoordinator.EXTRA_SESSION)
        val actionName = when (action) {
            CanvasControlCoordinator.ACTION_LAUNCH -> CanvasControlCoordinator.ACTION_NAME_LAUNCH
            CanvasControlCoordinator.ACTION_REPLACE -> CanvasControlCoordinator.ACTION_NAME_REPLACE
            CanvasControlCoordinator.ACTION_RELEASE -> CanvasControlCoordinator.ACTION_NAME_RELEASE
            CanvasControlCoordinator.ACTION_STATUS -> CanvasControlCoordinator.ACTION_NAME_STATUS
            CanvasControlCoordinator.ACTION_LIST -> CanvasControlCoordinator.ACTION_NAME_LIST
            CanvasControlCoordinator.ACTION_RELEASE_ALL -> CanvasControlCoordinator.ACTION_NAME_RELEASE_ALL
            else -> null
        }
        if (actionName == null) {
            AndroidAgentLogger.debug { "Canvas control ignored action=$action" }
            return
        }
        CanvasControlCoordinator.markSeen(appContext, actionName, requestId)
        when (action) {
            CanvasControlCoordinator.ACTION_LAUNCH -> CanvasControlCoordinator.launch(
                context = appContext,
                session = session,
                packageName = intent.getStringExtra(CanvasControlCoordinator.EXTRA_PACKAGE),
                activity = intent.getStringExtra(CanvasControlCoordinator.EXTRA_ACTIVITY),
                requestId = requestId,
            )
            CanvasControlCoordinator.ACTION_REPLACE -> CanvasControlCoordinator.replace(
                context = appContext,
                session = session,
                packageName = intent.getStringExtra(CanvasControlCoordinator.EXTRA_PACKAGE),
                activity = intent.getStringExtra(CanvasControlCoordinator.EXTRA_ACTIVITY),
                requestId = requestId,
            )
            CanvasControlCoordinator.ACTION_RELEASE -> CanvasControlCoordinator.release(appContext, session, requestId)
            CanvasControlCoordinator.ACTION_RELEASE_ALL -> CanvasControlCoordinator.releaseAll(appContext, requestId)
            CanvasControlCoordinator.ACTION_STATUS -> CanvasControlCoordinator.status(appContext, session)
            CanvasControlCoordinator.ACTION_LIST -> CanvasControlCoordinator.status(appContext, null)
            else -> Unit
        }
    }
}
