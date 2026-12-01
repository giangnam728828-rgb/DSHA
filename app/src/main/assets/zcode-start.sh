#!/bin/bash
# 启动 ZCode 本地 Web 服务（在 DSHA 的 Ubuntu guest 内执行）。
#
# 幂等：页面已可用就直接返回；端口被别的进程占住则明确报错，不盲目再拉一个进程。
# 就绪判定不看端口监听，而是真的发一次 HTTP GET，确认状态码与 ZCode 页面标识。
# 这样 WebView 不会在服务只开了 socket、前端资源还没起来时打开而拿到空白页。
set -u

export PATH="/root/dsh-bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin${PATH:+:$PATH}"

Z="${ZCODE_HOME:-/root/.zcode-cli}"
PORT="${ZCODE_PORT:-3030}"
BASE="http://127.0.0.1:$PORT/"
PROBE="${TMPDIR:-/tmp}/.zcode-page-probe.html"
say() { echo "[zcode] $*"; }

port_open() { (exec 3<>"/dev/tcp/127.0.0.1/$PORT") >/dev/null 2>&1; }

# 真实 HTTP GET：优先 curl（能看到状态码），没有 curl 时退回 bash /dev/tcp。
http_get() {
  local timeout="$1"
  if command -v curl >/dev/null 2>&1; then
    PROBE_CODE=$(curl -sS --max-time "$timeout" -H 'Accept: text/html' \
      -o "$PROBE" -w '%{http_code}' "$BASE" 2>/dev/null)
    [ -f "$PROBE" ] || PROBE_CODE=000
    return 0
  fi
  PROBE_CODE=200
  exec 3<>"/dev/tcp/127.0.0.1/$PORT" || { PROBE_CODE=000; return 0; }
  printf 'GET / HTTP/1.0\r\nHost: 127.0.0.1:%s\r\nAccept: text/html\r\nConnection: close\r\n\r\n' \
    "$PORT" >&3
  timeout "$timeout" cat <&3 > "$PROBE" 2>/dev/null
  exec 3<&- 3>&-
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

echo "ZCODE_PROBE $BASE"

# 1) 已经有可用的 ZCode 页面：直接复用，不重复拉起进程。
if page_ready 5; then say "SERVER_ALREADY_RUNNING $PORT"; exit 0; fi

# 2) 端口有人监听但页面不是 ZCode：说明被别的进程占用，报错而不是再起一个。
if port_open; then
  say "SERVER_PORT_OCCUPIED $PORT (${PAGE_REASON:-unknown})"
  say "端口已监听但 HTTP 页面校验失败，拒绝重复启动"
  exit 24
fi

cd "$Z/package" || { say "NO_PACKAGE"; exit 21; }
[ -f bin/zcode.mjs ] || { say "NO_ENTRY"; exit 21; }

: > "$Z/web.log"
if command -v setsid >/dev/null 2>&1; then
  setsid nohup node bin/zcode.mjs --web --port "$PORT" --no-open \
    >> "$Z/web.log" 2>&1 < /dev/null &
else
  nohup node bin/zcode.mjs --web --port "$PORT" --no-open \
    >> "$Z/web.log" 2>&1 < /dev/null &
fi
LAUNCH_PID=$!
echo "$LAUNCH_PID" > "$Z/web.pid" 2>/dev/null || true

# 3) 先等端口，再等真正的页面标识；两者都过才算就绪。
#    进程提前退出时不必空等满超时，立刻把真实日志交出去。
for _ in $(seq 1 90); do
  sleep 1
  if port_open; then break; fi
  if [ -n "$LAUNCH_PID" ] && ! kill -0 "$LAUNCH_PID" 2>/dev/null; then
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
