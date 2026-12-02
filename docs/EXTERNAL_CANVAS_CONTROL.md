# 外部调用入口（虚拟画布托管）

> 适用版本：Eta Fork `v4.0.4`（`versionCode 2026120203`）及以上；状态文件 schema v2。
> 目标：让 root shell / 脚本（Auto.js、侧键命令）把应用拉到后台虚拟画布上，全程不动用户主屏。

## 1. 组件

| 组件 | 值 |
| --- | --- |
| 接收器 | `io.github.mangi.eta/.agent.virtualdisplay.CanvasControlReceiver` |
| 权限 | `io.github.mangi.eta.permission.CONTROL_CANVAS`（`protectionLevel="signature"`） |
| 状态文件 | `/sdcard/Android/data/io.github.mangi.eta/files/canvas_state.json` |
| 开关 | 设置 → 工具 → `后台虚拟屏执行` + `外部画布调用入口`（新开关默认关闭） |

`exported="true"` + 签名级权限：普通三方应用拿不到该权限，**只有同签名应用与 root（uid 0）能送达**。
必须使用显式 intent（`-n ...`），以规避 Android 14+ 的隐式广播限制。

## 2. Action 与参数

| Action | extras | 语义 |
| --- | --- | --- |
| `io.github.mangi.eta.action.CANVAS_LAUNCH` | `package`（必填）、`activity`（可选）、`request_id`（可选，回显） | 确保画布存在并在其上启动应用；画布已被别的应用占用时回 `BUSY` |
| `io.github.mangi.eta.action.CANVAS_REPLACE` | 同上 | 显式换包：复用同一块画布切到新应用（会 force-stop 上一个应用） |
| `io.github.mangi.eta.action.CANVAS_RELEASE` | `request_id`（可选） | 停应用、销毁画布、回到 `IDLE` |
| `io.github.mangi.eta.action.CANVAS_STATUS` | 无 | 状态对账：画布没了 → `IDLE`；画布在但应用没了 → 回收画布并 `IDLE` |

不接受 `shell` / `command` / `url` 之类的参数：这个入口只做一件事——把应用拉到画布上。
尺寸 / DPI 不开放配置，沿用现有画布逻辑（与主屏一致）。

## 3. 结果契约（schema v2）

广播是异步的，`am broadcast` 立即返回，因此结果统一写状态文件（先写 `.tmp` 再 `rename`，不会读到半截 JSON）：

```json
{
  "schema_version": 2,
  "state": "READY",
  "generation": 7,
  "request_id": "punch-0800",
  "package": "com.alibaba.android.rimet",
  "display_id": 6,
  "display_token": "11529215049128019232",
  "display_state": "ON",
  "app_alive": true,
  "warning": null,
  "elapsed_ms": 1842,
  "last_seen_request_id": "punch-0800",
  "last_seen_action": "CANVAS_LAUNCH",
  "last_seen_at": 1764661234567,
  "updated_at": 1764661234567,
  "error_code": null,
  "error_message": null
}
```

`state`：`IDLE` / `CREATING` / `READY` / `FAILED` / `BUSY` / `RELEASING`。

| 字段 | 说明 |
| --- | --- |
| `schema_version` | 固定 2；老调用方忽略即可 |
| `generation` | 每次受理请求（launch / replace / release）+1，单调递增；调用方只在 `generation >=` 自己那次时信任状态 |
| `display_token` | SurfaceFlinger token，**JSON 字符串**（19~20 位十进制，避免 JS `Number` 精度丢失） |
| `display_state` | `ON` / `DOZE` / `OFF` / `UNKNOWN`；`DOZE`/`OFF` 下 SurfaceFlinger 不合成，截图会是黑的 |
| `app_alive` | 目标应用是否还有进程；`null` 表示无法判定 |
| `warning` | 非致命提示：`DISPLAY_DOZING` / `DISPLAY_OFF` / `DISPLAY_TOKEN_UNAVAILABLE` / `APP_NOT_RUNNING` |
| `elapsed_ms` | 本次请求耗时（`CREATING` 期间为已耗时） |
| `last_seen_*` | 接收器入口心跳：`last_seen_at` 不变即说明广播没送达（权限被拒、开关关闭、进程被冻结） |

| code | 含义 |
| --- | --- |
| `NOT_SUPPORTED` | `agent_virtual_display_enabled` 或 `canvas_control_enabled` 关闭 |
| `ROOT_UNAVAILABLE` | 建屏所需的 root 通道不可用 |
| `DISPLAY_CREATE_FAILED` | 建屏失败 |
| `APP_LAUNCH_FAILED` | 建屏成功但应用没起来 / 无启动入口 |
| `PACKAGE_NOT_FOUND` | 包名不存在或未安装（也用于缺少 `package` 参数） |
| `BUSY` | `state=FAILED` + `error_code=BUSY`：画布已被另一个应用占用，换包请用 `CANVAS_REPLACE` |
| `TIMEOUT` | 单次请求超过 25s 未完成（兜底后自动释放画布） |

> 请求级并发（同一瞬间两条命令）仍回 `state=BUSY`；会话级占用回 `state=FAILED` + `code=BUSY`，
> 两者用 `state` 就能区分。

## 4. 实现要点

- `CanvasControlReceiver.onReceive` 先写 `last_seen_*` 心跳，再解析参数并立即返回；建屏 / 启动 / 释放
  全部在 `CanvasControlCoordinator` 的单线程执行器里完成，调用方靠状态文件轮询。
- 复用 `VirtualDisplayController.ensureVirtualDisplay` / `launchAppOnVirtualDisplay` / `release`，不复制建屏逻辑。
- 幂等：同一 `package` 已在画布上且进程存活 → 直接回 `READY` 与同一 `display_id`。
- 会话级冲突：`READY` 且占用者不同 → `FAILED` + `BUSY`，不再静默切包。
- 可观测性：`CanvasDisplayProbe` 负责 SurfaceFlinger token 解析、显示电源状态、`pidof` 应用存活判定；
  探测失败一律返回 `null`（未知），不会因为探测失败去销毁画布。
- 清理兜底：`RELEASE`、异常、25s 兜底超时都会释放画布；`STATUS` 对账会回收「画布在、应用没了」的残留。
- 不新增常驻资源：无 wakelock、无周期定时器、无新进程、无新 Service。

## 5. 调用示例

```sh
su -c 'am broadcast -n io.github.mangi.eta/.agent.virtualdisplay.CanvasControlReceiver \
  -a io.github.mangi.eta.action.CANVAS_LAUNCH \
  --es package com.alibaba.android.rimet --es request_id punch-0800'
```

完整轮询脚本见 `scripts/canvas_control.sh`，使用说明见 `打卡/外部调用入口_使用说明.md`。

## 6. 验收清单

| # | 场景 | 预期 |
| --- | --- | --- |
| 1 | 锁屏 `LAUNCH` | 10s 内 `READY`，`screencap -d <display_token>` 能截到画面 |
| 2 | 观察主屏 | 用户当前应用不变、无闪屏、无弹窗 |
| 3 | 重复 `LAUNCH` 同一包 | `READY`，`display_id` 不变 |
| 4 | `RELEASE` | 画布消失、应用被停、`IDLE`，`package`/`display_*`/`app_alive` 清空 |
| 5 | `LAUNCH` 不存在的包 | `FAILED` + `PACKAGE_NOT_FOUND`，无残留画布 |
| 6 | 关掉开关后 `LAUNCH` | `FAILED` + `NOT_SUPPORTED` |
| 7 | 连续两条命令 | 请求级冲突 `BUSY`，只有一个 display |
| 8 | 杀进程后 `STATUS` | `IDLE`，无残留 display |
| 9 | uid 2000 发广播 | `last_seen_at` 不变，调用方可判定未送达 |
| 10 | `READY` 时 `LAUNCH` 另一个包 | `FAILED` + `BUSY`，画布上的应用不变 |
| 11 | `CANVAS_REPLACE` 换包 | `READY`，`package` 变更，`display_id` 不变 |
| 12 | 用 `display_token` 直接截图 | 一次成功，不需要再跑 `dumpsys` |
| 13 | 息屏下 `LAUNCH` | `READY` + `display_state=DOZE` + `warning=DISPLAY_DOZING` |
| 14 | force-stop 画布应用后 `STATUS` | `IDLE`，画布被回收 |

## 7. 回归清单

- [ ] GUI 工具 `launch_app display=virtual` 行为不变
- [ ] 定时任务（含 `launch_app` / `observe_screen`）正常
- [ ] 无障碍服务连接、节点读取正常
- [ ] 语音助手（ASSIST）正常
- [ ] 虚拟屏开关开 / 关两种状态下，画布行为与改动前一致
- [ ] `dumpsys display` 空闲时只有 display 0

## 8. 回滚

删除 `CanvasControlReceiver` / `CanvasControlCoordinator` / `CanvasDisplayProbe`、manifest 里的 `<permission>` 与
`<receiver>`、设置页那一行 `SwitchPref` 与三个字符串资源即可，不涉及数据迁移。
