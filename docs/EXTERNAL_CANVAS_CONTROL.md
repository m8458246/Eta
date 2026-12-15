# 外部调用入口（多会话虚拟画布）

> 适用版本：Eta Fork `v4.0.6`（`versionCode 2026120205`）及以上；状态文件 schema v3。
> 目标：让 root shell / 脚本（Auto.js、侧键命令）把应用拉到后台虚拟画布上，最多 3 块并存，全程不动用户主屏。

## 1. 组件

| 组件 | 值 |
| --- | --- |
| 接收器 | `io.github.mangi.eta/.agent.virtualdisplay.CanvasControlReceiver` |
| 权限 | `io.github.mangi.eta.permission.CONTROL_CANVAS`（`protectionLevel="signature"`） |
| 状态文件 | `/sdcard/Android/data/io.github.mangi.eta/files/canvas_state.json` |
| 开关 | 设置 → 工具 → `后台虚拟屏执行` + `外部画布调用入口`（默认关闭） |
| 会话数上限 | 3（`CanvasSessionHost.MAX_SESSIONS`） |

`exported="true"` + 签名级权限：只有同签名应用与 root（uid 0）能送达。必须用显式 intent（`-n ...`）。

外部会话与 Agent 自己的单例画布（`VirtualDisplayController`，带胶囊预览/主屏移交）**完全独立**：
外部会话不出现在任何 UI 上，也不会抢占 Agent 的画布。

## 2. Action 与参数

所有 action 都支持可选 `session`：`^[a-z0-9_-]{1,16}$`，默认 `default`，非法回 `SESSION_INVALID`。

| Action | extras | 语义 |
| --- | --- | --- |
| `CANVAS_LAUNCH` | `session`、`package`（必填）、`activity`、`request_id` | 确保该会话画布存在并在其上启动应用；该会话已被别的应用占用 → `FAILED` + `BUSY` |
| `CANVAS_REPLACE` | 同上 | 在该会话内显式换包（force-stop 上一个应用，复用同一块 display） |
| `CANVAS_RELEASE` | `session`、`request_id` | 停应用、销毁该会话画布、状态回 `IDLE`（清理路径不看开关，开关关掉也能收尾） |
| `CANVAS_RELEASE_ALL` | `request_id` | 释放全部会话（停掉画布上的应用进程）并清空状态条目，同时作废在途请求 |
| `CANVAS_STATUS` | `session`（可选） | 对账：不带 session 核对全部；带 session 只核对该会话 |
| `CANVAS_LIST` | 无 | 等同不带 session 的 `STATUS`：刷新并列出全部会话 |

## 3. 状态契约（schema v3）

```json
{
  "schema_version": 3,
  "count": 2,
  "sessions": {
    "default": { "state": "READY", "session": "default", "generation": 3,
                 "request_id": "punch-0800", "package": "com.alibaba.android.rimet",
                 "display_id": 7, "display_token": "1152921504...", "display_state": "ON",
                 "app_alive": true, "warning": null, "elapsed_ms": 1842,
                 "updated_at": 1764661234567, "error_code": null, "error_message": null },
    "wx": { "state": "READY", "session": "wx", "...": "同上" }
  },
  "state": "READY", "session": null, "generation": 3, "package": "com.alibaba.android.rimet",
  "display_id": 7, "display_token": "1152...", "display_state": "ON", "app_alive": true,
  "warning": null, "elapsed_ms": 1842, "updated_at": 1764661234567,
  "error_code": null, "error_message": null,
  "last_seen_request_id": "punch-0800", "last_seen_action": "CANVAS_LAUNCH",
  "last_seen_at": 1764661234567
}
```

- `sessions` 是事实源；**顶层字段是 `default` 会话的镜像**，不传 session 的老调用方零改动可读。
- `count` = `sessions` 条目数（含 `IDLE` / `FAILED` 条目）。
- 落盘时会裁掉陈旧条目：非托管、处于 `IDLE` / `FAILED` 且 7 天未更新；条目总数上限 24（仍被托管的会话不受限）。
- `display_token` 是**字符串**（19~20 位），直接给 `screencap -d`，不会丢精度。
- `display_state`：`ON` / `DOZE` / `OFF` / `UNKNOWN`；`DOZE`、`OFF` 时截图必黑。
- `warning`：`DISPLAY_DOZING` / `DISPLAY_OFF` / `DISPLAY_TOKEN_UNAVAILABLE` / `APP_NOT_RUNNING` / `DISPLAY_GONE` / `RELEASE_FAILED`。
- `generation`：该会话每次受理 +1。
- `last_seen_*`：接收器入口心跳，`last_seen_at` 不变 = 广播没送达。
- 旧版（schema v2）文件会被自动迁移为 `sessions.default`，写回即 v3。

| code | 含义 |
| --- | --- |
| `NOT_SUPPORTED` | 两个开关有一关着 |
| `ROOT_UNAVAILABLE` | root 通道不可用 |
| `DISPLAY_CREATE_FAILED` | 建屏失败 |
| `APP_LAUNCH_FAILED` | 应用没起来 / 无启动入口 |
| `PACKAGE_NOT_FOUND` | 包名不存在（或缺 `package`） |
| `SESSION_INVALID` | 会话名不合法 |
| `SESSION_LIMIT` | 会话数已达 3 个上限 |
| `SESSION_NOT_FOUND` | `RELEASE` 指定了不存在的会话 |
| `BUSY` | 会话被别的应用占用（`state=FAILED`）或该会话有请求在执行（`state=BUSY`） |
| `TIMEOUT` | 单次请求超过 25s |

## 4. 实现要点

- `CanvasControlReceiver.onReceive` 先写 `last_seen_*`，再解析参数立即返回；建屏/启动/释放都在
  `CanvasControlCoordinator` 的单线程执行器里完成。
- 每块画布由 `CanvasSessionHost` 承载：独立 `ImageReader`（只驱动合成，取到即丢）+ 独立
  `app_process`（`RootVirtualDisplayBridge` → `VirtualDisplayCommandMain`），一个会话崩溃不影响其他会话。
- 画布名 `EtaAgentVirtualDisplay[<session>]`，`display_token` 用 `dumpsys SurfaceFlinger --display-id`
  按名字精确匹配；解析不出就给 `null` + `DISPLAY_TOKEN_UNAVAILABLE`，绝不猜。
- flags 保持 `TRUSTED_INTERACTIVE_FLAGS`（含 `OWN_FOCUS` / `ALWAYS_UNLOCKED`），多会话输入焦点互不干扰。
- 会话级看门狗：`STATUS`/`LIST` 按会话核对 display 与 `pidof` 存活，异常会话单独回收。
- 不新增常驻资源：无 wakelock、无周期定时器、无新进程（`app_process` 只在会话存活期间存在）、无新 Service。

## 5. 调用示例

```sh
# 三个会话并存
su -c 'am broadcast -n io.github.mangi.eta/.agent.virtualdisplay.CanvasControlReceiver \
  -a io.github.mangi.eta.action.CANVAS_LAUNCH --es session dd --es package com.alibaba.android.rimet'
su -c 'am broadcast -n io.github.mangi.eta/.agent.virtualdisplay.CanvasControlReceiver \
  -a io.github.mangi.eta.action.CANVAS_LAUNCH --es session wx --es package com.tencent.wework'
su -c 'am broadcast -n io.github.mangi.eta/.agent.virtualdisplay.CanvasControlReceiver \
  -a io.github.mangi.eta.action.CANVAS_LAUNCH --es session aj --es package com.taobao.idlefish.x'

# 列出全部
su -c 'am broadcast -n io.github.mangi.eta/.agent.virtualdisplay.CanvasControlReceiver \
  -a io.github.mangi.eta.action.CANVAS_LIST'

# 只释放 dd
su -c 'am broadcast -n io.github.mangi.eta/.agent.virtualdisplay.CanvasControlReceiver \
  -a io.github.mangi.eta.action.CANVAS_RELEASE --es session dd'
```

完整脚本见 `scripts/canvas_control.sh`，使用说明见 `打卡/外部调用入口_使用说明.md`。

## 6. 验收清单

| # | 场景 | 预期 |
| --- | --- | --- |
| 1 | 同时 LAUNCH dd + wx | 两个会话都 `READY`，各自 `display_token` 截图正常 |
| 2 | 再加 aj（第 3 个） | 三块屏共存，Auto.js 不出现在主屏 |
| 3 | `RELEASE session=dd` | dd 变 `IDLE`，wx / aj 不受影响 |
| 4 | 第 4 个会话 | `FAILED` + `SESSION_LIMIT`，不崩不残留 |
| 5 | 不传 session | 与 v2 行为一致，顶层字段可读 |
| 6 | 锁屏 | 所有会话可用 |
| 7 | 息屏 | `READY` + `display_state=DOZE` + `warning=DISPLAY_DOZING` |
| 8 | 杀 Eta 进程 | 全部 display 消失，重开 `STATUS` 回 `IDLE` |
| 9 | 单会话异常（bridge 退出 / 手动 force-stop） | 只回收该会话，其他继续 `READY` |
| 10 | 同一会话 LAUNCH 另一个包 | `FAILED` + `BUSY`，画布不变 |
| 11 | `CANVAS_REPLACE` | 同会话换包，`display_id` 不变 |
| 12 | uid 2000 发广播 | `last_seen_at` 不变 |

## 7. 回归清单

- [ ] GUI 工具 `launch_app display=virtual` 行为不变（仍走 `VirtualDisplayController` 单例画布）
- [ ] 定时任务、无障碍、语音正常
- [ ] `present_to_user` / 破壁移交正常
- [ ] `dumpsys display` 空闲时只有 display 0

## 8. 回滚

删除 `CanvasControlReceiver` / `CanvasControlCoordinator` / `CanvasSessionHost` / `CanvasDisplayProbe`、manifest 里的
`<permission>` 与 `<receiver>`、设置页那一行 `SwitchPref` 与三个字符串资源即可；`display_name` 参数有默认值，
不传即旧行为，无需回滚。
