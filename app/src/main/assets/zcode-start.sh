#!/bin/bash
# ZCode 本地 Web 服务的启动/停止/探测入口（在 DSHA 的 Ubuntu guest 内执行）。
#
# 子命令：
#   start   启动前判定：已有可确认实例就复用，端口被别的进程占用就失败，可以新起时报 SERVER_IDLE。
#           它不拉起服务本身：后台化的 Node 会随本脚本一起被 proot 的 --kill-on-exit 收走。
#   serve   （长期）前台运行 Node Web 服务，exec 成容器主进程；由 Java 侧 ProcessOwner 持有。
#   stop    先核验身份再停止；身份无法确认时拒绝，绝不按端口或进程名杀
#   probe   只读：端口、进程身份、页面健康
#   inspect 只读：Node 版本、安装完整性、已安装/期望版本、可用空间
#
# 就绪判定不看端口监听，而是真的发一次 HTTP GET，确认状态码与 ZCode 页面标识。
# 进程身份 = PID + 内核出生时刻 + 工作目录 + 完整命令行；PID 只当查找线索。
#
# probe 的身份诊断键（不打印命令行原文/凭据）：
#   ZCODE_RECORD_PRESENT/RECORD_PID/RECORD_START  运行记录是否存在及其内容
#   ZCODE_PROC_VISIBLE/PROC_START_MATCH/PROC_CWD_MATCH/PROC_CMD_MATCH  各项核验结果
#   ZCODE_SCAN_MATCH_COUNT   /proc 扫描命中的唯一完整身份数量
#   ZCODE_IDENTITY_STATUS/IDENTITY_REASON  结论与原因码：
#     VERIFIED / RECORD_MISSING / RECORD_INVALID / PID_NOT_VISIBLE /
#     START_TICKS_MISMATCH / CWD_MISMATCH / CMDLINE_MISMATCH /
#     NO_PROCESS_MATCH / MULTIPLE_PROCESS_MATCH / PROC_READ_FAILED
#   只有 VERIFIED（唯一完整匹配）才允许外部进程复用和 Guest 侧停止；端口开放不认领未知进程。
#
# 退出码（供 Java 侧结构化判定，不再靠猜文本）：
#   0  正常；21 安装不完整；23 已有实例但页面不健康；24 端口被别的进程占用；
#   25 停止被拒绝；26 停止未确认；27 工作区不可用（缺失且建不出来/不可写/指向安装目录）；
#   28 运行时补丁不可用；29 旧服务存在但补丁代际不成立，必须安全停止后重建。
#
# Host 补丁的两条独立事实（start/probe/serve 都会报告）：
#   ZCODE_HOST_ALIAS_DISK     patched / missing / unavailable  —— 磁盘上的入口文件
#   ZCODE_HOST_ALIAS_PROCESS  loaded / stale / unknown         —— 运行进程是否加载了同一份字节
# 只有磁盘 patched 且进程 loaded 才允许复用旧服务；磁盘 marker 存在不能证明进程已加载补丁。
set -u

export PATH="/root/dsh-bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin${PATH:+:$PATH}"

Z="${ZCODE_HOME:-/root/.zcode-cli}"
PORT="${ZCODE_PORT:-3030}"
# 默认工作区必须与 DSHA 文件管理器（WorkspaceFilesActivity 的 linux/ubuntu/root/Documents）
# 和 DSH 的 DSHA_WORKSPACE_DOCUMENTS 指向同一目录。
# 不传 --workspace 时 CLI 会回退 process.cwd()，也就是下面的 CLI 安装目录——
# 那会把 program files 当用户项目，工作区标识、文件索引和会话上下文全部错位。
WS="${ZCODE_WORKSPACE:-/root/Documents}"
BASE="http://127.0.0.1:$PORT/"
PROBE="${TMPDIR:-/tmp}/.zcode-page-probe.html"
REC="$Z/runtime.json"
# 运行时入口与补丁代际记录：磁盘摘要 + 代次 + CLI 版本。
ENTRY="$Z/package/runtime/server/entry-http.js"
ALIAS_STATE_FILE="$Z/host-alias.state"
ALIAS_MARKERS="DSHA_LOCAL_HOST_ALIAS DSHA_PROJECT_SAVE_NORMALIZE DSHA_REUSE_ROOT DSHA_SESSION_PROJECT_BIND"
ALIAS_DISK="unavailable"
ALIAS_PROCESS="unknown"
ALIAS_GEN=0
ALIAS_CLI_VERSION="none"
say() { echo "[zcode] $*"; }

# 工作区校验：必须存在、是目录、可写，且绝不能是 CLI 安装目录本身。
# 失败只报原因码与路径，不打印目录内容。
WS_REASON=""
WS_KIND="guest"

# 手机共享存储：由 DSHA 的 PRoot bind 把 /storage/emulated/0 映射到 Guest 的
# /sdcard 与 /storage/emulated/0。未授权存储时压根不会 bind，这里必须报缺失，
# 不能 mkdir 出一个假的空目录——那会让工作区看起来可用、实际与手机文件无关。
is_phone_storage() {
  case "$1" in
    /sdcard|/sdcard/*|/storage/emulated/0|/storage/emulated/0/*|\
    /mnt/sdcard|/mnt/sdcard/*|/storage/self/primary|/storage/self/primary/*) return 0 ;;
    *) return 1 ;;
  esac
}

# root 下 [ -w ] 几乎恒为真，不能作为写权限判据。真实写一个临时文件再删掉：
# 目录只读、FUSE 拒绝、bind 断裂都会在这里暴露。
workspace_writable() {
  local dir="$1" probe
  probe="$dir/.zcode-write-probe.$$"
  ( : > "$probe" ) 2>/dev/null || return 1
  rm -f "$probe" 2>/dev/null
  return 0
}

resolve_workspace() {
  local ws="$WS"
  WS_REASON=""
  WS_KIND="guest"
  case "$ws" in
    /*) ;;
    *) WS_REASON="WORKSPACE_NOT_ABSOLUTE"; return 1 ;;
  esac
  case "$ws" in
    "$Z"|"$Z"/*) WS_REASON="WORKSPACE_IS_INSTALL_DIR"; return 1 ;;
  esac
  if is_phone_storage "$ws"; then
    WS_KIND="phone"
    # 存储根本身不作为项目目录：文件量太大，文件树与索引都会被拖垮。
    case "$ws" in
      /sdcard|/storage/emulated/0|/mnt/sdcard|/storage/self/primary)
        WS_REASON="WORKSPACE_PHONE_STORAGE_ROOT"; return 1 ;;
    esac
    # 不建目录：手机目录必须由用户在选择器里真实选中。
    [ -e "$ws" ] || { WS_REASON="WORKSPACE_PHONE_STORAGE_MISSING"; return 1; }
    [ -d "$ws" ] || { WS_REASON="WORKSPACE_NOT_DIRECTORY"; return 1; }
    workspace_writable "$ws" || { WS_REASON="WORKSPACE_NOT_WRITABLE"; return 1; }
    return 0
  fi
  if [ ! -d "$ws" ]; then
    mkdir -p "$ws" 2>/dev/null || { WS_REASON="WORKSPACE_CREATE_FAILED"; return 1; }
  fi
  [ -d "$ws" ] || { WS_REASON="WORKSPACE_NOT_DIRECTORY"; return 1; }
  workspace_writable "$ws" || { WS_REASON="WORKSPACE_NOT_WRITABLE"; return 1; }
  return 0
}

# 启动前统一闸门：解析工作区，失败时给出可判定的退出码 27。
require_workspace() {
  if resolve_workspace; then return 0; fi
  say "WORKSPACE_UNAVAILABLE $WS_REASON"
  exit 27
}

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

# /proc/<pid>/stat 的第 22 个字段是开机后的启动 ticks；去掉 "pid (comm) " 之后是第 20 个。
proc_start() { sed 's/^.*) //' "/proc/$1/stat" 2>/dev/null | awk '{print $20}'; }
proc_cwd() { readlink "/proc/$1/cwd" 2>/dev/null; }
proc_cmd() { tr '\0' ' ' < "/proc/$1/cmdline" 2>/dev/null; }

# 进程身份诊断的状态位：verified_pid 逐项写入，probe 统一输出。
# 不缓存 PID 就认领、不因为端口开放就停别人的进程；只有完整身份唯一匹配才给 VERIFIED。
ID_RECORD_PRESENT=0
ID_RECORD_PID=""
ID_RECORD_START=""
ID_PROC_VISIBLE=0
ID_START_MATCH=0
ID_CWD_MATCH=0
ID_CMD_MATCH=0
ID_SCAN_MATCH_COUNT=0
ID_REASON=""

id_reason() { ID_REASON="$1"; }

# 只核对"工作目录 + 入口脚本 + --web + 本端口"，逐项写入诊断位；不打印命令行原文。
check_zcode_cmd() {
  local pid="$1" cwd cmd
  ID_CWD_MATCH=0
  ID_CMD_MATCH=0
  [ -n "$pid" ] || { id_reason "RECORD_INVALID"; return 1; }
  [ -r "/proc/$pid/cmdline" ] || { id_reason "PROC_READ_FAILED"; return 1; }
  cwd=$(proc_cwd "$pid") || cwd=""
  # proot 内外看到的 cwd 可能带/不带 rootfs 前缀；两种都认，但必须仍以安装目录结尾。
  case "$cwd" in
    "$Z/package"|*"$Z/package") ID_CWD_MATCH=1 ;;
    *) id_reason "CWD_MISMATCH"; return 1 ;;
  esac
  cmd=$(proc_cmd "$pid")
  case "$cmd" in *"bin/zcode.mjs"*) ;; *) id_reason "CMDLINE_MISMATCH"; return 1 ;; esac
  case " $cmd " in *" --web "*) ;; *) id_reason "CMDLINE_MISMATCH"; return 1 ;; esac
  case " $cmd " in *" --port $PORT "*|*" --port=$PORT "*) ;; *) id_reason "CMDLINE_MISMATCH"; return 1 ;; esac
  ID_CMD_MATCH=1
  return 0
}

read_record() {
  ID_RECORD_PRESENT=0
  ID_RECORD_PID=""
  ID_RECORD_START=""
  if [ -f "$REC" ]; then
    ID_RECORD_PRESENT=1
    ID_RECORD_PID=$(sed -n 's/^pid=//p' "$REC" 2>/dev/null | head -1)
    ID_RECORD_START=$(sed -n 's/^start=//p' "$REC" 2>/dev/null | head -1)
  fi
}

# 找到可确认的 ZCode 进程：先看记录再扫 /proc。写入完整诊断证据，不打印任何参数原文。
# 命中唯一候选时把 PID 写入 VERIFIED_PID 并返回 0；多个候选时拒绝，绝不随便挑一个。
# 必须在当前 shell 调用（不要用 $(verified_pid)），否则诊断全局位留在子 shell 里丢失。
VERIFIED_PID=""
verified_pid() {
  local pid="" d
  VERIFIED_PID=""
  ID_PROC_VISIBLE=0
  ID_START_MATCH=0
  ID_CWD_MATCH=0
  ID_CMD_MATCH=0
  ID_SCAN_MATCH_COUNT=0
  ID_REASON=""
  read_record

  if [ "$ID_RECORD_PRESENT" -ne 1 ]; then
    id_reason "RECORD_MISSING"
  elif [ -z "${ID_RECORD_PID:-}" ] || [ -z "${ID_RECORD_START:-}" ]; then
    id_reason "RECORD_INVALID"
  else
    if [ ! -r "/proc/$ID_RECORD_PID/stat" ]; then
      id_reason "PID_NOT_VISIBLE"
    else
      ID_PROC_VISIBLE=1
      if [ "$(proc_start "$ID_RECORD_PID")" != "$ID_RECORD_START" ]; then
        id_reason "START_TICKS_MISMATCH"
        ID_PROC_VISIBLE=0
      elif check_zcode_cmd "$ID_RECORD_PID"; then
        ID_START_MATCH=1
        id_reason "VERIFIED"
        VERIFIED_PID="$ID_RECORD_PID"
        return 0
      fi
    fi
  fi

  # 记录不可用或身份不符时，扫 /proc 找唯一完整匹配；不因为端口开放就认领。
  for d in /proc/[0-9]*; do
    pid=${d#/proc/}
    [ "$pid" = "$$" ] && continue
    [ "$pid" = "${PPID:-0}" ] && continue
    [ -r "/proc/$pid/stat" ] || continue
    if check_zcode_cmd "$pid"; then
      ID_SCAN_MATCH_COUNT=$((ID_SCAN_MATCH_COUNT + 1))
      if [ "$ID_SCAN_MATCH_COUNT" -eq 1 ]; then
        MATCH_PID="$pid"
      fi
    fi
  done
  if [ "$ID_SCAN_MATCH_COUNT" -eq 1 ]; then
    ID_PROC_VISIBLE=1
    ID_START_MATCH=1
    id_reason "VERIFIED"
    VERIFIED_PID="$MATCH_PID"
    return 0
  fi
  if [ "$ID_SCAN_MATCH_COUNT" -gt 1 ]; then
    id_reason "MULTIPLE_PROCESS_MATCH"
  elif [ -z "${ID_REASON:-}" ]; then
    id_reason "NO_PROCESS_MATCH"
  fi
  return 1
}

# probe 专用：把最近一次 verified_pid 的诊断证据按稳定键输出，不含命令行原文/凭据。
emit_identity_diagnostics() {
  echo "ZCODE_RECORD_PRESENT $ID_RECORD_PRESENT"
  echo "ZCODE_RECORD_PID ${ID_RECORD_PID:-0}"
  echo "ZCODE_RECORD_START ${ID_RECORD_START:-0}"
  echo "ZCODE_PROC_VISIBLE $ID_PROC_VISIBLE"
  echo "ZCODE_PROC_START_MATCH $ID_START_MATCH"
  echo "ZCODE_PROC_CWD_MATCH $ID_CWD_MATCH"
  echo "ZCODE_PROC_CMD_MATCH $ID_CMD_MATCH"
  echo "ZCODE_SCAN_MATCH_COUNT $ID_SCAN_MATCH_COUNT"
  echo "ZCODE_IDENTITY_STATUS ${ID_REASON:-NO_PROCESS_MATCH}"
  echo "ZCODE_IDENTITY_REASON ${ID_REASON:-NO_PROCESS_MATCH}"
}

# 运行记录同时保存本次启动所用的补丁摘要与代次：这是"进程是否加载了当前字节"的唯一证据。
# 记录里没有 alias_sha / alias_gen 的，一律视为代际未知，不能当成已加载。
write_record() {
  local pid="$1" start sha
  start=$(proc_start "$pid")
  [ -n "$start" ] || return 1
  sha=$(file_digest "$ENTRY")
  {
    echo "pid=$pid"
    echo "start=$start"
    echo "cwd=$(proc_cwd "$pid")"
    echo "port=$PORT"
    echo "alias_sha=$sha"
    echo "alias_gen=${ALIAS_GEN:-0}"
    echo "cli_version=${ALIAS_CLI_VERSION:-none}"
  } > "$REC.tmp" 2>/dev/null || return 1
  mv -f "$REC.tmp" "$REC" 2>/dev/null || return 1
}

# 只读 key=value 字段；文件不存在时返回空串。
field() {
  local key="$1" file="$2"
  [ -f "$file" ] || return 0
  sed -n "s/^${key}=//p" "$file" 2>/dev/null | head -1
}

# 文件内容摘要（sha256）。取不到摘要时返回 none，调用方据此判 unknown，绝不猜成"已加载"。
file_digest() {
  local file="$1" out=""
  [ -f "$file" ] || { echo none; return 0; }
  if command -v sha256sum >/dev/null 2>&1; then
    out=$(sha256sum "$file" 2>/dev/null | awk 'NR==1{print $1}')
  elif command -v node >/dev/null 2>&1; then
    out=$(node -e 'try{const c=require("node:crypto"),f=require("node:fs");process.stdout.write(c.createHash("sha256").update(f.readFileSync(process.argv[1])).digest("hex"))}catch(e){process.stdout.write("")}' "$file" 2>/dev/null)
  fi
  case "$out" in
    ""|*[!0-9a-f]*) echo none ;;
    *) echo "$out" ;;
  esac
}

# 四项补丁是否都在磁盘文件里。任一缺失即不成立（fail-closed）。
alias_markers_present() {
  local file="$1" marker
  [ -f "$file" ] || return 1
  for marker in $ALIAS_MARKERS; do
    grep -q "$marker" "$file" 2>/dev/null || return 1
  done
  return 0
}

# 磁盘状态：只看文件，不证明任何运行中的进程。inspect 也用它，必须无副作用。
alias_disk_state() {
  ALIAS_DISK="unavailable"
  if [ -f "$ENTRY" ]; then
    if alias_markers_present "$ENTRY"; then ALIAS_DISK="patched"; else ALIAS_DISK="missing"; fi
  fi
}

# 运行代际：记录里的摘要必须等于磁盘当前摘要，且记录仍指向同一个活着的 ZCode 进程。
#   loaded  —— 运行进程由当前这份已打补丁的入口启动
#   stale   —— 磁盘换了字节，但进程还是旧的
#   unknown —— 没有记录、记录失效、进程不是 ZCode、或摘要算不出来
alias_process_state() {
  ALIAS_PROCESS="unknown"
  local disk_sha rec_pid rec_start rec_sha
  alias_disk_state
  [ "$ALIAS_DISK" = "patched" ] || return 0
  disk_sha=$(file_digest "$ENTRY")
  [ "$disk_sha" = "none" ] && return 0
  rec_pid=$(field pid "$REC")
  rec_start=$(field start "$REC")
  rec_sha=$(field alias_sha "$REC")
  [ -n "$rec_pid" ] && [ -n "$rec_start" ] && [ -n "$rec_sha" ] || return 0
  [ -r "/proc/$rec_pid/stat" ] || return 0
  [ "$(proc_start "$rec_pid")" = "$rec_start" ] || return 0
  if [ -n "${VERIFIED_PID:-}" ] && [ "$rec_pid" != "$VERIFIED_PID" ]; then return 0; fi
  check_zcode_cmd "$rec_pid" || return 0
  if [ "$rec_sha" = "$disk_sha" ]; then ALIAS_PROCESS="loaded"; else ALIAS_PROCESS="stale"; fi
}

# CLI 实际版本：以安装目录里的 package.json 为准；读不到就是 none，启动闸门据此拒绝。
read_cli_version() {
  local node have=""
  ALIAS_CLI_VERSION="none"
  node=$(command -v node 2>/dev/null || true)
  [ -n "$node" ] && [ -f "$Z/package/package.json" ] || return 1
  have=$("$node" -e 'try{const p=require(process.argv[1]);process.stdout.write(String(p.version||""))}catch(e){}' \
    "$Z/package/package.json" 2>/dev/null || true)
  case "$have" in
    ""|none) return 1 ;;
    *) ALIAS_CLI_VERSION="$have" ;;
  esac
  return 0
}

cmd_inspect() {
  local node nv inst disk want have ws_state
  node=$(command -v node 2>/dev/null || true)
  nv=""
  if [ -n "$node" ]; then nv=$("$node" -p "process.versions.node" 2>/dev/null || true); fi
  # 已安装版本只认 package.json；.ready 只说明上次装完，不携带版本。
  have=""
  if [ -n "$node" ] && [ -f "$Z/package/package.json" ]; then
    have=$("$node" -e 'try{const p=require(process.argv[1]);process.stdout.write(String(p.version||""))}catch(e){}' \
      "$Z/package/package.json" 2>/dev/null || true)
  fi
  want="${ZCODE_VERSION:-}"
  inst="missing"
  if [ -f "$Z/.ready" ] && [ -f "$Z/package/bin/zcode.mjs" ] \
    && [ -f "$Z/package/runtime/server/entry-http.js" ]; then
    inst="ready"
    # 期望版本与已安装版本不一致时明确报 outdated：调用方据此重装，
    # 不能因为 .ready 存在就跳过，否则改版本固定值不会生效。
    if [ -n "$want" ] && [ -n "$have" ] && [ "$have" != "$want" ]; then
      inst="outdated"
    fi
  fi
  disk=$(df -Pk "$Z" 2>/dev/null | awk 'NR==2{print $4}')
  # 工作区只做只读判定，不创建目录、不写探针：inspect 不能有副作用。
  ws_state="ok"
  ws_kind="guest"
  case "$WS" in /*) ;; *) ws_state="not-absolute" ;; esac
  case "$WS" in "$Z"|"$Z"/*) ws_state="install-dir" ;; esac
  if is_phone_storage "$WS"; then
    ws_kind="phone"
    case "$WS" in
      /sdcard|/storage/emulated/0|/mnt/sdcard|/storage/self/primary)
        ws_state="phone-storage-root" ;;
    esac
  fi
  if [ "$ws_state" = "ok" ]; then [ -d "$WS" ] || ws_state="missing"; fi
  if [ "$ws_state" = "ok" ]; then [ -w "$WS" ] || ws_state="read-only"; fi
  # 共享存储是否真的 bind 进来：未授权时 /sdcard 不存在或不可读。
  shared_storage="absent"
  if [ -d /sdcard ] && [ -r /sdcard ]; then shared_storage="mounted"; fi
  # Host 补丁：磁盘状态与运行代际是两条独立事实，必须分开报告。
  # inspect 只读：不写文件、不打补丁、不改记录。
  alias_process_state
  echo "ZCODE_HOME $Z"
  echo "ZCODE_NODE ${nv:-none}"
  echo "ZCODE_INSTALL $inst"
  echo "ZCODE_INSTALLED_VERSION ${have:-none}"
  echo "ZCODE_TARGET_VERSION ${want:-none}"
  echo "ZCODE_WORKSPACE $WS"
  echo "ZCODE_WORKSPACE_KIND $ws_kind"
  echo "ZCODE_WORKSPACE_STATE $ws_state"
  echo "ZCODE_SHARED_STORAGE $shared_storage"
  # 前三个键并存：ZCODE_HOST_ALIAS 保留给旧读取方，判定只用后面两条独立事实。
  echo "ZCODE_HOST_ALIAS $ALIAS_DISK"
  echo "ZCODE_HOST_ALIAS_DISK $ALIAS_DISK"
  echo "ZCODE_HOST_ALIAS_PROCESS $ALIAS_PROCESS"
  echo "ZCODE_HOST_ALIAS_GEN $(field gen "$ALIAS_STATE_FILE" | grep -E '^[0-9]+$' || echo 0)"
  echo "ZCODE_DEVICE_ID ${ZCODE_SERVER_ID:-none}"
  echo "ZCODE_DISK_KB ${disk:-0}"
}

cmd_probe() {
  local pid open=0 verified=0
  echo "ZCODE_HOME $Z"
  echo "ZCODE_PORT $PORT"
  if port_open; then open=1; fi
  echo "ZCODE_PORT_OPEN $open"
  if verified_pid; then verified=1; fi
  emit_identity_diagnostics
  # 磁盘状态永远报告；运行代际必须绑定到刚核验通过的那个进程，否则就是 unknown。
  alias_disk_state
  if [ "$verified" -eq 1 ]; then alias_process_state; else ALIAS_PROCESS="unknown"; fi
  echo "ZCODE_HOST_ALIAS_DISK $ALIAS_DISK"
  echo "ZCODE_HOST_ALIAS_PROCESS $ALIAS_PROCESS"
  if [ "$verified" -eq 1 ]; then
    pid="$VERIFIED_PID"
    echo "ZCODE_PID $pid"
    echo "ZCODE_START $(proc_start "$pid")"
    echo "ZCODE_CWD $(proc_cwd "$pid")"
    tr '\0' '\n' < "/proc/$pid/cmdline" 2>/dev/null | while IFS= read -r argument; do
      # 只输出身份判定所需的参数，不输出可能含 token 的其它参数原文。
      case "$argument" in
        *bin/zcode.mjs|--web|--port) echo "ZCODE_ARG $argument" ;;
        [0-9]*) [ "$argument" = "$PORT" ] && echo "ZCODE_ARG $argument" ;;
      esac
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
  if ! verified_pid; then
    if port_open; then
      say "STOP_REFUSED PORT_OCCUPIED_BY_OTHER"
      exit 25
    fi
    rm -f "$REC"
    say "STOPPED"
    exit 0
  fi
  pid="$VERIFIED_PID"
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
    if [ "$(proc_start "$pid")" = "$start" ] && check_zcode_cmd "$pid"; then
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
  local pid
  if verified_pid; then
    pid="$VERIFIED_PID"
    # P0-3：旧进程存在 + HTTP 200 不能直接算"已在运行"。必须先看清补丁代际：
    #   磁盘 patched 且进程 loaded  → 复用（SERVER_ALREADY_RUNNING_PATCHED）
    #   其余情况（missing / stale / unknown）→ 交回 Java 安全停止后重建（退出码 29）
    alias_process_state
    echo "ZCODE_PID $pid"
    echo "ZCODE_HOST_ALIAS_DISK $ALIAS_DISK"
    echo "ZCODE_HOST_ALIAS_PROCESS $ALIAS_PROCESS"
    if page_ready 5; then
      if [ "$ALIAS_DISK" = "patched" ] && [ "$ALIAS_PROCESS" = "loaded" ]; then
        say "SERVER_ALREADY_RUNNING_PATCHED $PORT"
        exit 0
      fi
      [ "$ALIAS_DISK" = "missing" ] && say "HOST_ALIAS_MISSING"
      say "SERVER_REQUIRES_RESTART $PORT alias_disk=$ALIAS_DISK alias_process=$ALIAS_PROCESS"
      exit 29
    fi
    if [ "$ALIAS_PROCESS" != "loaded" ]; then
      # 自己的进程还在但页面没起来，且补丁代际不成立：重建才是正确处置，而不是 DEGRADED。
      [ "$ALIAS_DISK" = "missing" ] && say "HOST_ALIAS_MISSING"
      say "SERVER_REQUIRES_RESTART $PORT alias_disk=$ALIAS_DISK alias_process=$ALIAS_PROCESS"
      exit 29
    fi
    # 补丁已加载、自己的进程还在，但页面没就绪：不重复拉起，交给上层判定 DEGRADED。
    say "SERVER_EXISTING_UNHEALTHY $PORT (${PAGE_REASON:-unknown})"
    exit 23
  fi
  if port_open; then
    say "SERVER_PORT_OCCUPIED $PORT (${PAGE_REASON:-unknown})"
    say "端口已监听但不属于可确认的 ZCode 进程，拒绝重复启动"
    exit 24
  fi
  # 只报"可以新起"；真正的服务进程由 serve 以前台方式拉起，Java 侧持有它的 proot 进程。
  cd "$Z/package" 2>/dev/null || { say "NO_PACKAGE"; exit 21; }
  [ -f bin/zcode.mjs ] || { say "NO_ENTRY"; exit 21; }
  require_workspace
  say "SERVER_IDLE $PORT"
  say "SERVER_WORKSPACE $WS"
}

# 上游 3.17.1 的 standalone server 把浏览器传来的 hostId="local" 当成"另一台设备"：
# route() 只认 ownerHostId（恒为 remote:server:<id>），于是项目/目录/会话一路
# project.host-offline；同时 V4 createSession 只送 workspaceId，而服务端预留任务要
# workspacePath 与 projectId。这里在运行时入口上做定点补丁：
#   * local 只映射到当前服务自己的 ownerHostId，其他 hostId 仍走原路由（远程依旧 offline）；
#   * 写库前把 local 归一化成 ownerHostId，绝不把别名当归属；
#   * 只放开"服务自身身份"复用已有根目录，其他远程身份不变；
#   * createSession 按 workspaceId 解析真实路径并绑定所属项目，找不到项目仍按上游拒绝。
# 补丁按确切字节匹配，4 处任一不匹配就失败（fail-closed），不会带着旧行为启动。
ensure_host_alias_patch() {
  local file="runtime/server/entry-http.js"
  [ -f "$file" ] || { say "HOST_ALIAS_PATCH_NO_TARGET"; return 2; }
  local tmp
  tmp="$(mktemp "${TMPDIR:-/tmp}/.dsha-host-alias.XXXXXX.cjs" 2>/dev/null || true)"
  [ -n "$tmp" ] || { say "HOST_ALIAS_PATCH_NO_TMP"; return 2; }
  cat > "$tmp" <<'DSHA_PATCH_JS'
const fs = require('node:fs');
const { execFileSync } = require('node:child_process');

const target = process.argv[2];
if (!target || !fs.existsSync(target)) {
  console.error('HOST_ALIAS_PATCH_NO_TARGET');
  process.exit(2);
}

const EDITS = [
  {
    id: 'ROUTE',
    marker: 'DSHA_LOCAL_HOST_ALIAS',
    old: `  const route = async (hostId) => {
    if (!hostId || hostId === (options2.ownerHostId ?? "local")) return null;
    if (!options2.resolveHost) throw new Error("project.host-offline");
    return options2.resolveHost(hostId);
  };`,
    next: `  const route = async (hostId) => {
    if (!hostId || hostId === (options2.ownerHostId ?? "local")) return null;
    // DSHA_LOCAL_HOST_ALIAS: in a standalone server the browser's "local" is this server.
    if (hostId === "local" && typeof options2.ownerHostId === "string" && options2.ownerHostId.startsWith("remote:server:")) {
      console.warn("[ZCODE_HOST_ALIAS_RESOLVE] " + JSON.stringify({ requestHostId: "local", ownerHostId: options2.ownerHostId, standaloneWebMode: true, resolveHostAvailable: typeof options2.resolveHost === "function", normalizedHostId: options2.ownerHostId }));
      return null;
    }
    if (!options2.resolveHost) throw new Error("project.host-offline");
    return options2.resolveHost(hostId);
  };`
  },
  {
    id: 'SAVE_NORMALIZE',
    marker: 'DSHA_PROJECT_SAVE_NORMALIZE',
    old: `    async saveProject(input2) {
      input2 = saveProjectSchema.parse(input2);
      if (input2.reuseExistingRoot && options2.ownerHostId && options2.ownerHostId !== "local")
        throw new Error("project.invalid-directory-open");`,
    next: `    async saveProject(input2) {
      input2 = saveProjectSchema.parse(input2);
      // DSHA_PROJECT_SAVE_NORMALIZE: never persist the browser's local alias as an owner.
      if (input2.hostId === "local" && typeof options2.ownerHostId === "string" && options2.ownerHostId.startsWith("remote:server:")) {
        console.warn("[ZCODE_PROJECT_SAVE_NORMALIZE] " + JSON.stringify({ requestHostId: "local", normalizedHostId: options2.ownerHostId }));
        input2 = { ...input2, hostId: options2.ownerHostId };
      }
      if (input2.reuseExistingRoot && options2.ownerHostId && options2.ownerHostId !== "local" && !options2.ownerHostId.startsWith("remote:server:"))
        throw new Error("project.invalid-directory-open");`
  },
  {
    id: 'REUSE_ROOT',
    marker: 'DSHA_REUSE_ROOT',
    old: `        if (hostId !== "local" || old || roots.length !== 1)
          throw new Error("project.invalid-directory-open");`,
    next: `        // DSHA_REUSE_ROOT: a server-owned host may reuse an existing root on itself.
        if (hostId !== "local" && !hostId.startsWith("remote:server:") || old || roots.length !== 1)
          throw new Error("project.invalid-directory-open");`
  },
  {
    id: 'SESSION_BIND',
    marker: 'DSHA_SESSION_PROJECT_BIND',
    old: `    prepareSessionCreation: async (target2) => {
      const prepared2 = (await taskIndexRepo.getProjectRepository()).reserveCreatedTask({
        task: { ...target2, taskId: target2.sessionId },
        projectId: target2.projectId,
        creationCommand: target2.creationCommand,
        additionalDirectories: target2.additionalDirectories
      });
      return { sessionId: prepared2.taskId, additionalDirectories: prepared2.additionalDirectories };
    },`,
    next: `    prepareSessionCreation: async (target2) => {
      // DSHA_SESSION_PROJECT_BIND: V4 carries only workspaceId; resolve the real path and owner.
      let workspacePath = target2?.workspacePath;
      if (!workspacePath && typeof target2?.workspaceId === "string") {
        const parsed = parseRemoteWorkspaceIdentity(target2.workspaceId);
        workspacePath = parsed?.workspacePath ?? (target2.workspaceId.startsWith("/") ? target2.workspaceId : void 0);
      }
      const projectRepository = await taskIndexRepo.getProjectRepository();
      let projectId = target2?.projectId;
      if (!projectId && workspacePath) {
        const match = projectRepository.readTree({ includeDeleted: false, includeTasks: false }).projects.find(
          (candidate) => candidate.roots.some((root) => root.rootPath === workspacePath)
        );
        projectId = match?.id;
      }
      console.log("[ZCODE_SESSION_PROJECT_BIND] " + JSON.stringify({ requestWorkspaceId: target2?.workspaceId, resolvedWorkspacePath: workspacePath ?? null, projectId: projectId ?? null }));
      const prepared2 = projectRepository.reserveCreatedTask({
        task: { ...target2, ...(workspacePath ? { workspacePath } : {}), taskId: target2.sessionId },
        projectId,
        creationCommand: target2.creationCommand,
        additionalDirectories: target2.additionalDirectories
      });
      return { sessionId: prepared2.taskId, additionalDirectories: prepared2.additionalDirectories };
    },`
  }
];

let source = fs.readFileSync(target, 'utf8');
let changed = 0;
const skipped = [];
for (const edit of EDITS) {
  if (source.includes(edit.marker)) {
    skipped.push(edit.id);
    continue;
  }
  const parts = source.split(edit.old);
  if (parts.length !== 2) {
    console.error('HOST_ALIAS_PATCH_MISMATCH ' + edit.id + ' count=' + (parts.length - 1));
    process.exit(3);
  }
  source = parts.join(edit.next);
  changed += 1;
}
if (changed === 0) {
  console.log('HOST_ALIAS_PATCH already');
  process.exit(0);
}
const tmp = target + '.dsha-tmp.js';
fs.writeFileSync(tmp, source, 'utf8');
try {
  execFileSync(process.execPath, ['--check', tmp], { stdio: 'pipe' });
} catch (error) {
  fs.rmSync(tmp, { force: true });
  console.error('HOST_ALIAS_PATCH_SYNTAX');
  console.error(String((error && error.stderr) || (error && error.message) || '').slice(0, 1200));
  process.exit(4);
}
fs.renameSync(tmp, target);
console.log('HOST_ALIAS_PATCHED edits=' + changed + ' skipped=' + skipped.join(','));
DSHA_PATCH_JS
  node "$tmp" "$file"
  local code=$?
  rm -f "$tmp"
  [ "$code" -eq 0 ] || { say "HOST_ALIAS_PATCH_FAILED $code"; return 3; }
  # 补丁脚本说成功还不够：四项标记必须都在磁盘上，且入口文件仍能被 Node 解析。
  if ! alias_markers_present "$file"; then
    say "HOST_ALIAS_PATCH_VERIFY_FAILED"
    return 3
  fi
  if ! node --check "$file" >/dev/null 2>&1; then
    say "HOST_ALIAS_PATCH_SYNTAX_INVALID"
    return 3
  fi
  record_alias_generation "$file" || return 3
  say "HOST_ALIAS_PATCH_READY gen=$ALIAS_GEN version=$ALIAS_CLI_VERSION"
  return 0
}

# 补丁代次：只有入口字节变化时才递增，重复执行不会凭空刷新代次。
# 代次 + 摘要写进 host-alias.state，随后被 serve 抄进运行记录，形成"磁盘 ↔ 进程"的对应关系。
record_alias_generation() {
  local file="$1" sha prev_gen prev_sha
  sha=$(file_digest "$file")
  if [ "$sha" = "none" ]; then
    say "HOST_ALIAS_PATCH_DIGEST_UNKNOWN"
    return 3
  fi
  prev_gen=$(field gen "$ALIAS_STATE_FILE")
  prev_sha=$(field sha "$ALIAS_STATE_FILE")
  case "$prev_gen" in ''|*[!0-9]*) prev_gen=0 ;; esac
  ALIAS_GEN="$prev_gen"
  if [ "$sha" != "$prev_sha" ]; then ALIAS_GEN=$((prev_gen + 1)); fi
  [ "$ALIAS_GEN" -gt 0 ] || ALIAS_GEN=1
  {
    echo "gen=$ALIAS_GEN"
    echo "sha=$sha"
    echo "version=${ALIAS_CLI_VERSION:-none}"
  } > "$ALIAS_STATE_FILE" 2>/dev/null || { say "HOST_ALIAS_PATCH_STATE_WRITE_FAILED"; return 3; }
  return 0
}

# 长期运行：node 必须留在前台并 exec 成容器主进程。
# 后台化（setsid nohup … &）在这里必然被 proot 的 --kill-on-exit 收走：脚本一退出，
# proot 退出，容器里的全部 tracee 一起消失，表现就是端口 3030 消失、HTTP 返回 000。
cmd_serve() {
  local pid
  if verified_pid; then
    pid="$VERIFIED_PID"
    echo "ZCODE_PID $pid"
    # P0-3：serve 是最后一道闸门。补丁代际不成立就不复用旧服务，交给 Java 停掉再走新进程路径。
    alias_process_state
    echo "ZCODE_HOST_ALIAS_DISK $ALIAS_DISK"
    echo "ZCODE_HOST_ALIAS_PROCESS $ALIAS_PROCESS"
    if [ "$ALIAS_DISK" = "patched" ] && [ "$ALIAS_PROCESS" = "loaded" ]; then
      say "SERVER_ALREADY_RUNNING_PATCHED $PORT"
      exit 0
    fi
    [ "$ALIAS_DISK" = "missing" ] && say "HOST_ALIAS_MISSING"
    say "SERVER_REQUIRES_RESTART $PORT alias_disk=$ALIAS_DISK alias_process=$ALIAS_PROCESS"
    exit 29
  fi
  if port_open; then
    say "SERVER_PORT_OCCUPIED $PORT"
    exit 24
  fi
  cd "$Z/package" 2>/dev/null || { say "NO_PACKAGE"; exit 21; }
  [ -f bin/zcode.mjs ] || { say "NO_ENTRY"; exit 21; }
  # cwd 保持在安装目录：进程身份（probe/stop）按 cwd + cmdline 核验，不能动。
  # 工作区改用 CLI 的显式参数：它会同时设置子进程 cwd 与 ZCODE_SERVER_WORKSPACE。
  require_workspace
  # 起服务前确认装的到底是哪个 CLI：版本读不出来说明安装不完整，不能带着不确定上新进程。
  if ! read_cli_version; then
    say "CLI_VERSION_UNKNOWN"
    exit 21
  fi
  say "CLI_VERSION $ALIAS_CLI_VERSION"
  # Host 身份别名必须在起服务前就位：补丁失败就明确拒绝启动，不能带着 host-offline 上线。
  # 放在工作区校验之后：目录问题是用户输入，优先报出来。
  # ensure_host_alias_patch 内部依次完成：应用补丁 → 核验四项 → 语法检查 → 记录代次。
  ensure_host_alias_patch || { say "HOST_ALIAS_UNAVAILABLE"; exit 28; }
  mkdir -p "$Z" 2>/dev/null || true
  # exec 之前写记录：进程号不变，出生时刻不变，probe/stop 仍能按同一身份核验。
  # 记录同时带上本次补丁摘要与代次，这是"运行进程已加载补丁"的唯一证据。
  echo "ZCODE_PID $$"
  write_record "$$" || say "RECORD_FAILED $$"
  say "SERVER_LAUNCH $PORT"
  say "SERVER_WORKSPACE $WS"
  say "SERVER_WORKSPACE_KIND $WS_KIND"
  exec node bin/zcode.mjs --web --port "$PORT" --no-open --workspace "$WS"
}

case "${1:-start}" in
  start) cmd_start ;;
  serve) cmd_serve ;;
  stop) cmd_stop ;;
  probe) cmd_probe ;;
  inspect) cmd_inspect ;;
  *) say "UNKNOWN_COMMAND $1"; exit 2 ;;
esac
