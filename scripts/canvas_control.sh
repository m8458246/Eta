#!/system/bin/sh
# Eta 外部画布调用示例（v4.0.6+，多会话 / schema v3）
#
# 用法（必须 root）：
#   su -c 'sh /sdcard/eta/打卡/canvas_control.sh launch <package> [activity] [session]'
#   su -c 'sh /sdcard/eta/打卡/canvas_control.sh replace <package> [activity] [session]'
#   su -c 'sh /sdcard/eta/打卡/canvas_control.sh release [session]'
#   su -c 'sh /sdcard/eta/打卡/canvas_control.sh status [session]'
#   su -c 'sh /sdcard/eta/打卡/canvas_control.sh list'
#   su -c 'sh /sdcard/eta/打卡/canvas_control.sh release-all'
#
# 可选环境变量：
#   ETD_SESSION=default   默认会话名
#   ETD_WAIT=15           轮询状态文件的最长秒数
#   ETD_REQUEST_ID        自定义 request_id（默认按时间生成）

set -u

ACTION_PREFIX="io.github.mangi.eta.action"
COMPONENT="io.github.mangi.eta/.agent.virtualdisplay.CanvasControlReceiver"
STATE="/sdcard/Android/data/io.github.mangi.eta/files/canvas_state.json"
WAIT="${ETD_WAIT:-15}"
DEFAULT_SESSION="${ETD_SESSION:-default}"

usage() {
  echo "usage: $0 {launch <package> [activity] [session] | replace <package> [activity] [session] | release [session] | status [session] | list | release-all}" >&2
  exit 2
}

# 从单行 JSON 里取字段（去掉引号与 JSON null）
field() {
  [ -f "$STATE" ] || return 0
  sed -n 's/.*"'"$1"'": *"\{0,1\}\([^",}]*\)"\{0,1\}.*/\1/p' "$STATE" | head -1 | sed 's/^null$//'
}

# 取某个会话对象里的字段（会话对象内部只有标量，可直接按 [^}]* 截取）
session_field() {
  [ -f "$STATE" ] || return 0
  obj=$(sed -n 's/.*"'"$1"'":{\([^}]*\)}.*/\1/p' "$STATE" | head -1)
  [ -n "$obj" ] || return 0
  echo "$obj" | sed -n 's/.*"'"$2"'": *"\{0,1\}\([^",}]*\)"\{0,1\}.*/\1/p' | head -1 | sed 's/^null$//'
}

send() {
  am broadcast -n "$COMPONENT" "$@" >/dev/null 2>&1
}

print_session() {
  echo "session=$1"
  for f in state display_id display_token display_state package app_alive warning generation error_code error_message; do
    echo "$f=$(session_field "$1" "$f")"
  done
}

list_sessions() {
  [ -f "$STATE" ] || { echo "state file missing: $STATE"; return 1; }
  echo "count=$(field count)"
  names=$(sed -n 's/.*"sessions":{\(.*\)},"state".*/\1/p' "$STATE" \
    | grep -o '"[a-z0-9_-]\{1,16\}":{"state"' | sed 's/":{"state"//; s/"//g')
  for n in $names; do
    echo "--- $n ---"
    print_session "$n"
  done
}

# 轮询到终态
wait_terminal() {
  i=0
  while [ "$i" -lt $((WAIT * 2)) ]; do
    s="$(session_field "$1" state)"
    case "$s" in
      READY|FAILED|IDLE|BUSY) break ;;
    esac
    i=$((i + 1))
    sleep 0.5
  done
  print_session "$1"
}

cmd="${1:-}"
[ -n "$cmd" ] || usage
shift 2>/dev/null || true

case "$cmd" in
  launch|replace)
    pkg="${1:-}"
    act="${2:-}"
    sess="${3:-$DEFAULT_SESSION}"
    [ -n "$pkg" ] || usage
    rid="${ETD_REQUEST_ID:-punch-$(date +%H%M%S)}"
    if [ "$cmd" = "replace" ]; then
      action="$ACTION_PREFIX.CANVAS_REPLACE"
    else
      action="$ACTION_PREFIX.CANVAS_LAUNCH"
    fi
    if [ -n "$act" ]; then
      send -a "$action" --es session "$sess" --es package "$pkg" --es activity "$act" --es request_id "$rid"
    else
      send -a "$action" --es session "$sess" --es package "$pkg" --es request_id "$rid"
    fi
    wait_terminal "$sess"
    ;;
  release)
    sess="${1:-$DEFAULT_SESSION}"
    rid="${ETD_REQUEST_ID:-release-$(date +%H%M%S)}"
    send -a "$ACTION_PREFIX.CANVAS_RELEASE" --es session "$sess" --es request_id "$rid"
    wait_terminal "$sess"
    ;;
  status)
    sess="${1:-$DEFAULT_SESSION}"
    send -a "$ACTION_PREFIX.CANVAS_STATUS" --es session "$sess"
    sleep 0.5
    print_session "$sess"
    ;;
  list)
    send -a "$ACTION_PREFIX.CANVAS_LIST"
    sleep 0.8
    list_sessions
    ;;
  release-all)
    rid="${ETD_REQUEST_ID:-release-all-$(date +%H%M%S)}"
    send -a "$ACTION_PREFIX.CANVAS_RELEASE_ALL" --es request_id "$rid"
    sleep 1
    echo "count=$(field count)"
    ;;
  *)
    usage
    ;;
esac
