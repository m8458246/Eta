#!/system/bin/sh
# Eta 外部画布调用示例（v4.0.4+，schema v2）
#
# 用法（必须 root）：
#   su -c 'sh /sdcard/eta/打卡/canvas_control.sh launch com.alibaba.android.rimet'
#   su -c 'sh /sdcard/eta/打卡/canvas_control.sh replace com.coloros.calculator'
#   su -c 'sh /sdcard/eta/打卡/canvas_control.sh status'
#   su -c 'sh /sdcard/eta/打卡/canvas_control.sh release'
#
# 可选环境变量：
#   ETD_WAIT=15        轮询状态文件的最长秒数
#   ETD_REQUEST_ID     自定义 request_id（默认按时间生成）

set -u

ACTION_PREFIX="io.github.mangi.eta.action"
COMPONENT="io.github.mangi.eta/.agent.virtualdisplay.CanvasControlReceiver"
STATE="/sdcard/Android/data/io.github.mangi.eta/files/canvas_state.json"
WAIT="${ETD_WAIT:-15}"

usage() {
  echo "usage: $0 {launch <package> [activity] | replace <package> [activity] | release | status}" >&2
  exit 2
}

# 从单行 JSON 里取字段（去掉引号与 JSON null）
field() {
  [ -f "$STATE" ] || return 0
  sed -n 's/.*"'"$1"'": *"\{0,1\}\([^",}]*\)"\{0,1\}.*/\1/p' "$STATE" | head -1 | sed 's/^null$//'
}

send() {
  am broadcast -n "$COMPONENT" "$@" >/dev/null 2>&1
}

print_state() {
  echo "state=$(field state)"
  echo "display_id=$(field display_id)"
  echo "display_token=$(field display_token)"
  echo "display_state=$(field display_state)"
  echo "package=$(field package)"
  echo "app_alive=$(field app_alive)"
  echo "warning=$(field warning)"
  echo "generation=$(field generation)"
  echo "error_code=$(field error_code)"
  echo "error_message=$(field error_message)"
}

# 轮询到终态；输出 state / display_id / display_token / error_code 等
wait_terminal() {
  i=0
  while [ "$i" -lt $((WAIT * 2)) ]; do
    s="$(field state)"
    case "$s" in
      READY|FAILED|IDLE|BUSY) break ;;
    esac
    i=$((i + 1))
    sleep 0.5
  done
  print_state
}

cmd="${1:-}"
[ -n "$cmd" ] || usage
shift 2>/dev/null || true

case "$cmd" in
  launch|replace)
    pkg="${1:-}"
    act="${2:-}"
    [ -n "$pkg" ] || usage
    rid="${ETD_REQUEST_ID:-punch-$(date +%H%M%S)}"
    if [ "$cmd" = "replace" ]; then
      action="$ACTION_PREFIX.CANVAS_REPLACE"
    else
      action="$ACTION_PREFIX.CANVAS_LAUNCH"
    fi
    if [ -n "$act" ]; then
      send -a "$action" --es package "$pkg" --es activity "$act" --es request_id "$rid"
    else
      send -a "$action" --es package "$pkg" --es request_id "$rid"
    fi
    wait_terminal
    ;;
  release)
    rid="${ETD_REQUEST_ID:-release-$(date +%H%M%S)}"
    send -a "$ACTION_PREFIX.CANVAS_RELEASE" --es request_id "$rid"
    wait_terminal
    ;;
  status)
    send -a "$ACTION_PREFIX.CANVAS_STATUS"
    sleep 0.5
    print_state
    ;;
  *)
    usage
    ;;
esac
