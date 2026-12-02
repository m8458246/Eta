# 外部调用入口（虚拟画布托管）

> 适用版本：Eta Fork `v4.0.3`（`versionCode 2026120202`）及以上。
> 目标：让 root shell / 脚本（Auto.js、侧键命令）把应用拉到后台虚拟画布上，全程不动用户主屏。

## 1. 组件

| 组件 | 值 |
| --- | --- |
| 接收器 | `io.github.mangi.eta/.agent.virtualdisplay.CanvasControlReceiver` |
| 权限 | `io.github.mangi.eta.permission.CONTROL_CANVAS`（`protectionLevel="signature"`） |
| 状态文件 | `/sdcard/Android/data/io.github.mangi.eta/files/canvas_state.json` |
| 开关 | 设置 → 工具 → `后台虚拟屏执行` + `外部画布调用入口`（新开关默认关闭） |

`exported="true"` + 签名级权限：普通三方应用拿不到该权限，**只有同签名应用与 root/shell（uid 0）能送达**。
必须使用显式 intent（`-n ...`），以规避 Android 14+ 的隐式广播限制。

## 2. Action 与参数

| Action | extras | 语义 |
| --- | --- | --- |
| `io.github.mangi.eta.action.CANVAS_LAUNCH` | `package`（必填）、`activity`（可选）、`request_id`（可选，回显） | 确保画布存在并在其上启动应用 |
| `io.github.mangi.eta.action.CANVAS_RELEASE` | `request_id`（可选） | 停应用、销毁画布、回到 `IDLE` |
| `io.github.mangi.eta.action.CANVAS_STATUS` | 无 | 只做状态对账，不触发任何动作 |

不接受 `shell` / `command` / `url` 之类的参数：这个入口只做一件事——把应用拉到画布上。
尺寸 / DPI 不开放配置，沿用现有画布逻辑（与主屏一致）。

## 3. 结果契约

广播是异步的，`am broadcast` 立即返回，因此结果统一写状态文件（先写 `.tmp` 再 `rename`，不会读到半截 JSON）：

```json
{
  "state": "READY",
  "request_id": "punch-0800",
  "package": "com.alibaba.android.rimet",
  "display_id": 11,
  "updated_at": 1764661234567,
  "error_code": null,
  "error_message": null
}
```

`state`：`IDLE` / `CREATING` / `READY` / `FAILED` / `BUSY` / `RELEASING`。

| code | 含义 |
| --- | --- |
| `NOT_SUPPORTED` | `agent_virtual_display_enabled` 或 `canvas_control_enabled` 关闭 |
| `ROOT_UNAVAILABLE` | 建屏所需的 root 通道不可用 |
| `DISPLAY_CREATE_FAILED` | 建屏失败 |
| `APP_LAUNCH_FAILED` | 建屏成功但应用没起来 / 无启动入口 |
| `PACKAGE_NOT_FOUND` | 包名不存在或未安装（也用于缺少 `package` 参数） |
| `BUSY` | 已有会话在进行 |
| `TIMEOUT` | 单次请求超过 25s 未完成（兜底后自动释放画布） |

## 4. 实现要点

- `CanvasControlReceiver.onReceive` 只解析参数并立即返回，建屏 / 启动 / 释放全部在 `CanvasControlCoordinator`
  的单线程执行器里完成；调用方靠状态文件轮询。
- 复用 `VirtualDisplayController.ensureVirtualDisplay` / `launchAppOnVirtualDisplay` / `release`，不复制建屏逻辑，
  也不改这些方法的签名与分支。
- 幂等：同一 `package` 已在画布上且存活时直接回 `READY` 与同一 `display_id`，不重建画布。
- 串行化：进程内 `AtomicBoolean` 锁，同一时刻只允许一个托管会话，冲突立即回 `BUSY`（不排队）。
- 清理兜底：`RELEASE`、异常、25s 兜底超时都会释放画布；每次广播入口做一次状态对账，
  `READY` 但画布已不存在、或进程重启后遗留的 `CREATING` / `RELEASING` / `BUSY` 都会回到 `IDLE`。
- 不新增常驻资源：无 wakelock、无周期定时器、无新进程、无新 Service。

## 5. 调用示例

```sh
su -c 'am broadcast -n io.github.mangi.eta/.agent.virtualdisplay.CanvasControlReceiver \
  -a io.github.mangi.eta.action.CANVAS_LAUNCH \
  --es package com.alibaba.android.rimet --es request_id punch-0800'
```

完整轮询脚本见 `打卡/canvas_control.sh`，使用说明见 `打卡/外部调用入口_使用说明.md`。

## 6. 回归清单

- [ ] GUI 工具 `launch_app display=virtual` 行为不变
- [ ] 定时任务（含 `launch_app` / `observe_screen`）正常
- [ ] 无障碍服务连接、节点读取正常
- [ ] 语音助手（ASSIST）正常
- [ ] 虚拟屏开关开 / 关两种状态下，画布行为与改动前一致
- [ ] `dumpsys display` 空闲时只有 display 0

## 7. 回滚

删除 `CanvasControlReceiver` / `CanvasControlCoordinator`、manifest 里的 `<permission>` 与 `<receiver>`、
设置页那一行 `SwitchPref` 与三个字符串资源即可，不涉及数据迁移。
