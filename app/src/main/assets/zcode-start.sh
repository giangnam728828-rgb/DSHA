#!/bin/bash
# ZCode 本地 Web 服务的启动/停止/探测入口（在 DSHA 的 Ubuntu guest 内执行）。
#
# 子命令：
#   start   （默认）幂等启动；已有可确认的 ZCode 实例就复用，端口被别的进程占用就失败
#   stop    先核验身份再停止；身份无法确认时拒绝，绝不按端口或进程名杀
#   probe   只读：端口、进程身份、页面健康
#   inspect 只读：Node 版本、安装完整性、可用空间
#
# 就绪判定不看端口监听，而是真的发一次 HTTP GET，确认状态码与 ZCode 页面标识。
# 进程身份 = PID + 内核出生时刻 + 工作目录 + 完整命令行；PID 只当查找线索。
set -u

export PATH="/root/dsh-bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin${PATH:+:$PATH}"

Z="${ZCODE_HOME:-/root/.zcode-cli}"
PORT="${ZCODE_PORT:-3030}"
BASE="http://127.0.0.1:$PORT/"
PROBE="${TMPDIR:-/tmp}/.zcode-page-probe.html"
REC="$Z/runtime.json"
say() { echo "[zcode] $*"; }

port_open() { (exec 3<>"/dev/tcp/127.0.0.1/$PORT") >/dev/null 2>&1; }

# 真实 HTTP GET：优先 curl（能看到状态码），没有 curl 时退回 bash /dev/tcp。
http_get() {
  local timeout="$1"
  PROBE_CODE=000
  if command -v curl >/dev/null 2>&1; then
    PROBE_CODE=$(curl -sS --max-time "$timeout" -H 'Accept: text/html' \
      -o "$PROBE" -w '%{http_code}' "$BASE" 2>/dev/null)
    [ -f "$PROBE" ] || PROBE_CODE=000
    return 0
  fi
  PROBE_CODE=000
  exec 3<>"/dev/tcp/127.0.0.1/$PORT" || return 0
  printf 'GET / HTTP/1.0\r\nHost: 127.0.0.1:%s\r\nAccept: text/html\r\nConnection: close\r\n\r\n' \
    "$PORT" >&3
  timeout "$timeout" cat <&3 > "$PROBE" 2>/dev/null
  exec 3<&- 3>&-
  if grep -q 'ZCode' "$PROBE" 2>/dev/null; then PROBE_CODE=200; fi
  return 0
}

# 页面就绪 = 200 + 真的是 ZCode 前端（标题或挂载点），两者都满足才算。
page_ready() {
  local timeout="${1:-5}"
  PROBE_CODE=000
  http_get "$timeout" || return 1
  if [ "$PROBE_CODE" != "200" ]; then
    PAGE_REASON="HTTP $PROBE_CODE"
    return 1
  fi
  if grep -qi '<title>ZCode</title>' "$PROBE" 2>/dev/null \
    || grep -q 'id="root"' "$PROBE" 2>/dev/null; then
    return 0
  fi
  PAGE_REASON="unexpected body"
  return 1
}

wait_page() {
  local deadline=$((SECONDS + $1))
  while [ $SECONDS -lt $deadline ]; do
    if page_ready 4; then return 0; fi
    sleep 1
  done
  return 1
}

# /proc/<pid>/stat 的第 22 个字段是开机后的启动 ticks；去掉 "pid (comm) " 之后是第 20 个。
proc_start() { sed 's/^.*) //' "/proc/$1/stat" 2>/dev/null | awk '{print $20}'; }
proc_cwd() { readlink "/proc/$1/cwd" 2>/dev/null; }
proc_cmd() { tr '\0' ' ' < "/proc/$1/cmdline" 2>/dev/null; }

# 只有"工作目录 + 入口脚本 + --web + 本端口"同时成立才算 ZCode。
is_zcode() {
  local pid="$1" cwd cmd
  [ -n "$pid" ] || return 1
  [ -r "/proc/$pid/cmdline" ] || return 1
  cwd=$(proc_cwd "$pid") || return 1
  # proot 内外看到的 cwd 可能带/不带 rootfs 前缀；两种都认，但必须仍以安装目录结尾。
  case "$cwd" in
    "$Z/package"|*"$Z/package") ;;
    *) return 1 ;;
  esac
  cmd=$(proc_cmd "$pid")
  case "$cmd" in *"bin/zcode.mjs"*) ;; *) return 1 ;; esac
  case " $cmd " in *" --web "*) ;; *) return 1 ;; esac
  case " $cmd " in *" --port $PORT "*|*" --port=$PORT "*) ;; *) return 1 ;; esac
  return 0
}

read_record() {
  REC_PID=$(sed -n 's/^pid=//p' "$REC" 2>/dev/null | head -1)
  REC_START=$(sed -n 's/^start=//p' "$REC" 2>/dev/null | head -1)
}

# 找到可确认的 ZCode 进程：先看记录，再扫 /proc；两者都要过身份核验。
verified_pid() {
  local pid="" d
  read_record
  if [ -n "${REC_PID:-}" ] && [ -n "${REC_START:-}" ]; then
    if [ "$(proc_start "$REC_PID")" = "$REC_START" ] && is_zcode "$REC_PID"; then
      echo "$REC_PID"
      return 0
    fi
  fi
  for d in /proc/[0-9]*; do
    pid=${d#/proc/}
    [ "$pid" = "$$" ] && continue
    [ "$pid" = "${PPID:-0}" ] && continue
    if is_zcode "$pid"; then
      echo "$pid"
      return 0
    fi
  done
  return 1
}

write_record() {
  local pid="$1" start
  start=$(proc_start "$pid")
  [ -n "$start" ] || return 1
  {
    echo "pid=$pid"
    echo "start=$start"
    echo "cwd=$(proc_cwd "$pid")"
    echo "port=$PORT"
  } > "$REC.tmp" 2>/dev/null || return 1
  mv -f "$REC.tmp" "$REC" 2>/dev/null || return 1
}

cmd_inspect() {
  local node nv inst disk
  node=$(command -v node 2>/dev/null || true)
  nv=""
  if [ -n "$node" ]; then nv=$("$node" -p "process.versions.node" 2>/dev/null || true); fi
  inst="missing"
  if [ -f "$Z/.ready" ] && [ -f "$Z/package/bin/zcode.mjs" ] \
    && [ -f "$Z/package/runtime/server/entry-http.js" ]; then
    inst="ready"
  fi
  disk=$(df -Pk "$Z" 2>/dev/null | awk 'NR==2{print $4}')
  echo "ZCODE_HOME $Z"
  echo "ZCODE_NODE ${nv:-none}"
  echo "ZCODE_INSTALL $inst"
  echo "ZCODE_DISK_KB ${disk:-0}"
}

cmd_probe() {
  local pid open=0
  echo "ZCODE_HOME $Z"
  echo "ZCODE_PORT $PORT"
  if port_open; then open=1; fi
  echo "ZCODE_PORT_OPEN $open"
  if pid=$(verified_pid); then
    echo "ZCODE_PID $pid"
    echo "ZCODE_START $(proc_start "$pid")"
    echo "ZCODE_CWD $(proc_cwd "$pid")"
    tr '\0' '\n' < "/proc/$pid/cmdline" 2>/dev/null | while IFS= read -r argument; do
      [ -n "$argument" ] && echo "ZCODE_ARG $argument"
    done
  fi
  if page_ready 5; then
    echo "ZCODE_PAGE ok"
  else
    echo "ZCODE_PAGE fail"
    echo "ZCODE_PAGE_REASON ${PAGE_REASON:-unknown}"
  fi
  echo "ZCODE_HTTP $PROBE_CODE"
}

cmd_stop() {
  local pid start i
  if ! pid=$(verified_pid); then
    if port_open; then
      say "STOP_REFUSED PORT_OCCUPIED_BY_OTHER"
      exit 25
    fi
    rm -f "$REC"
    say "STOPPED"
    exit 0
  fi
  start=$(proc_start "$pid")
  say "停止 ZCode PID $pid"
  kill -TERM "$pid" 2>/dev/null || true
  i=0
  while [ "$i" -lt 20 ]; do
    sleep 0.5
    kill -0 "$pid" 2>/dev/null || break
    i=$((i + 1))
  done
  if kill -0 "$pid" 2>/dev/null; then
    # 只有再次确认还是同一个 ZCode 进程，才允许强杀。
    if [ "$(proc_start "$pid")" = "$start" ] && is_zcode "$pid"; then
      say "强杀同身份 ZCode PID $pid"
      kill -KILL "$pid" 2>/dev/null || true
      i=0
      while [ "$i" -lt 10 ]; do
        sleep 0.5
        kill -0 "$pid" 2>/dev/null || break
        i=$((i + 1))
      done
    else
      say "STOP_REFUSED IDENTITY_CHANGED"
      exit 25
    fi
  fi
  if kill -0 "$pid" 2>/dev/null; then
    say "STILL_RUNNING $pid"
    exit 26
  fi
  rm -f "$REC"
  if port_open; then
    say "STOP_REFUSED PORT_STILL_OPEN"
    exit 25
  fi
  say "STOPPED"
}

cmd_start() {
  local pid i
  if pid=$(verified_pid); then
    if page_ready 5; then
      echo "ZCODE_PID $pid"
      say "SERVER_ALREADY_RUNNING $PORT"
      exit 0
    fi
    # 自己的进程还在，但页面没就绪：不重复拉起，交给上层判定 DEGRADED。
    echo "ZCODE_PID $pid"
    say "SERVER_EXISTING_UNHEALTHY $PORT (${PAGE_REASON:-unknown})"
    exit 23
  fi
  if port_open; then
    say "SERVER_PORT_OCCUPIED $PORT (${PAGE_REASON:-unknown})"
    say "端口已监听但不属于可确认的 ZCode 进程，拒绝重复启动"
    exit 24
  fi

  cd "$Z/package" 2>/dev/null || { say "NO_PACKAGE"; exit 21; }
  [ -f bin/zcode.mjs ] || { say "NO_ENTRY"; exit 21; }

  [ -f "$Z/web.log" ] && mv -f "$Z/web.log" "$Z/web.log.1" 2>/dev/null
  : > "$Z/web.log"
  if command -v setsid >/dev/null 2>&1; then
    setsid nohup node bin/zcode.mjs --web --port "$PORT" --no-open \
      >> "$Z/web.log" 2>&1 < /dev/null &
  else
    nohup node bin/zcode.mjs --web --port "$PORT" --no-open \
      >> "$Z/web.log" 2>&1 < /dev/null &
  fi
  LAUNCH_PID=$!
  echo "ZCODE_PID $LAUNCH_PID"
  write_record "$LAUNCH_PID" || say "RECORD_FAILED $LAUNCH_PID"

  i=0
  while [ "$i" -lt 90 ]; do
    sleep 1
    if port_open; then break; fi
    i=$((i + 1))
    if ! kill -0 "$LAUNCH_PID" 2>/dev/null; then
      say "SERVER_EXITED $PORT 启动进程已退出"
      tail -20 "$Z/web.log" 2>/dev/null
      exit 22
    fi
  done
  if ! port_open; then
    say "SERVER_TIMEOUT $PORT 端口未监听"
    tail -20 "$Z/web.log" 2>/dev/null
    exit 22
  fi

  if wait_page 60; then
    say "SERVER_READY $PORT"
    exit 0
  fi
  say "SERVER_TIMEOUT $PORT 端口已监听但页面未就绪（${PAGE_REASON:-unknown}）"
  tail -20 "$Z/web.log" 2>/dev/null
  exit 22
}

case "${1:-start}" in
  start) cmd_start ;;
  stop) cmd_stop ;;
  probe) cmd_probe ;;
  inspect) cmd_inspect ;;
  *) say "UNKNOWN_COMMAND $1"; exit 2 ;;
esac
