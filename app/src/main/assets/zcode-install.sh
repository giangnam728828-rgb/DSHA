#!/bin/bash
# ZCode 运行时安装器（在 DSHA 的 Ubuntu guest 内执行）。
#
# 装的是社区的独立发行版 @ljwei-stak/zcode-cli：把官方 Electron 包里的 Agent 与 Web
# 服务抽出来，不需要 Electron、不需要虚拟显示，`zcode --web` 直接起 HTTP 服务。
#
# 可靠性约定：
#   * 下载先写 .part，校验通过才改名，半个包不会被当成已下载；
#   * 有 npm 元数据时核对 dist.integrity，没有就至少验证 tar 完整；
#   * 解包、postinstall 全在 staging 目录，成功后才替换原安装，失败保留旧版本；
#   * 跳过安装只看"文件完整 + package.json 版本等于期望版本"，.ready 单凭自身不构成完成；
#   * 安装期间用目录锁互斥，不并发跑两份。
set -u

export PATH="/root/dsh-bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin${PATH:+:$PATH}"

Z="${ZCODE_HOME:-/root/.zcode-cli}"
# 期望版本：正常路径由 ZcodeGuestControl 通过 ZCODE_VERSION 显式传入，这里的默认值只服务
# 手工执行。两边必须一致，tools/test-zcode-runtime-version.py 会断言这一点。
V="${ZCODE_VERSION:-3.17.1}"
PRIMARY="https://registry.npmjs.org/@ljwei-stak/zcode-cli/-/zcode-cli-$V.tgz"
MIRROR="https://registry.npmmirror.com/@ljwei-stak/zcode-cli/-/zcode-cli-$V.tgz"
META="https://registry.npmjs.org/@ljwei-stak/zcode-cli/$V"
MARK="$Z/.installed-version"
NEED_KB=1500000
say() { echo "[zcode] $*"; }

# 只从 package.json 读版本：.ready 只是一个"上次装完了"的旗标，不携带版本信息，
# 单看它无法发现"APK 换了期望版本、设备上还是旧运行时"。
pkg_version() {
  local file="$Z/package/package.json"
  [ -f "$file" ] || return 0
  if [ -n "${NODE:-}" ]; then
    "$NODE" -e 'try{const p=require(process.argv[1]);process.stdout.write(String(p.version||""))}catch(e){}' \
      "$file" 2>/dev/null && return 0
  fi
  sed -n 's/.*"version"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' "$file" 2>/dev/null | head -1
}

mark_installed_version() {
  printf '%s\n' "$1" > "$MARK.tmp" 2>/dev/null \
    && mv -f "$MARK.tmp" "$MARK" 2>/dev/null \
    && say "VERSION_MARK $1"
}

marked_version() {
  [ -f "$MARK" ] || return 0
  tr -d '[:space:]' < "$MARK" 2>/dev/null || true
}

# 安装判定。READY 只有在"文件完整 + 实际版本等于期望版本"时成立；
# OUTDATED 表示旧运行时还完整可用，可以继续跑，但必须升级。
install_state() {
  if [ ! -f "$Z/.ready" ] || [ ! -f "$Z/package/bin/zcode.mjs" ] \
    || [ ! -f "$Z/package/runtime/server/entry-http.js" ]; then
    echo "INCOMPLETE"
    return 0
  fi
  local have
  have=$(pkg_version)
  if [ -z "$have" ]; then
    echo "UNKNOWN"
    return 0
  fi
  if [ "$have" = "$V" ]; then
    echo "READY $have"
  else
    echo "OUTDATED $have"
  fi
}

# --check / --version：只读判定，不下载、不加锁、不写任何文件。供测试与排障使用。
case "${1:-}" in
  --check|--version)
    NODE=$(command -v node 2>/dev/null || true)
    STATE=$(install_state)
    echo "ZCODE_TARGET $V"
    echo "ZCODE_STATE $STATE"
    case "$STATE" in
      READY*) exit 0 ;;
      *) exit 1 ;;
    esac
    ;;
esac

mkdir -p "$Z" || { say "MKDIR_FAILED"; exit 10; }
cd "$Z" || { say "CD_FAILED"; exit 10; }

LOCK="$Z/.install.lock"
if [ -d "$LOCK" ] && [ -n "$(find "$LOCK" -maxdepth 0 -mmin +60 2>/dev/null)" ]; then
  rmdir "$LOCK" 2>/dev/null || true
fi
if ! mkdir "$LOCK" 2>/dev/null; then
  say "INSTALL_BUSY"
  exit 19
fi
trap 'rmdir "$LOCK" 2>/dev/null || true' EXIT INT TERM

NODE=$(command -v node 2>/dev/null || true)
if [ -z "$NODE" ]; then say "NO_NODE"; exit 12; fi
NV=$("$NODE" -p "process.versions.node" 2>/dev/null || echo "0.0.0")
MAJOR=${NV%%.*}
REST=${NV#*.}
MINOR=${REST%%.*}
if [ "$MAJOR" -lt 24 ] || { [ "$MAJOR" -eq 24 ] && [ "$MINOR" -lt 14 ]; }; then
  say "NODE_TOO_OLD $NV"
  exit 13
fi

if [ "${ZCODE_FORCE:-0}" != "1" ]; then
  STATE=$(install_state)
  case "$STATE" in
    READY*)
      HAVE=${STATE#READY }
      # 老安装器只写 .ready；标记缺失时补写，不为此重装 500MB。
      if [ "$(marked_version)" != "$HAVE" ]; then
        mark_installed_version "$HAVE"
      fi
      say "RUNTIME_READY $NV version=$HAVE"
      exit 0
      ;;
    OUTDATED*)
      say "VERSION_UPDATE installed=${STATE#OUTDATED } want=$V"
      ;;
    *)
      say "INSTALL_INCOMPLETE state=$STATE"
      ;;
  esac
fi

FREE_KB=$(df -Pk "$Z" 2>/dev/null | awk 'NR==2{print $4}')
if [ -n "${FREE_KB:-}" ] && [ "$FREE_KB" -lt "$NEED_KB" ]; then
  say "DISK_LOW free_kb=$FREE_KB need_kb=$NEED_KB"
  exit 11
fi

say "下载 ZCode CLI $V（约 85MB）"
rm -f "$Z/pkg.tgz.part"
if ! curl -fL --retry 3 --connect-timeout 20 -o "$Z/pkg.tgz.part" "$PRIMARY"; then
  say "主源不可用，改用镜像"
  rm -f "$Z/pkg.tgz.part"
  if ! curl -fL --retry 3 --connect-timeout 20 -o "$Z/pkg.tgz.part" "$MIRROR"; then
    rm -f "$Z/pkg.tgz.part"
    say "DOWNLOAD_FAILED"
    exit 14
  fi
fi
mv -f "$Z/pkg.tgz.part" "$Z/pkg.tgz" || { say "DOWNLOAD_FAILED"; exit 14; }

INTEG=""
META_BODY=$(curl -fsSL --max-time 20 "$META" 2>/dev/null || true)
if [ -n "$META_BODY" ]; then
  INTEG=$(printf '%s' "$META_BODY" | "$NODE" -e '
    let s = "";
    process.stdin.on("data", (d) => (s += d)).on("end", () => {
      try { const j = JSON.parse(s); process.stdout.write((j.dist && j.dist.integrity) || ""); } catch (e) {}
    });' 2>/dev/null || true)
fi
if [ -n "$INTEG" ]; then
  ACTUAL="sha512-$("$NODE" -e '
    const c = require("crypto"), fs = require("fs");
    process.stdout.write(c.createHash("sha512").update(fs.readFileSync(process.argv[1])).digest("base64"));' \
    "$Z/pkg.tgz" 2>/dev/null)"
  if [ "$INTEG" != "$ACTUAL" ]; then
    say "INTEGRITY_MISMATCH"
    rm -f "$Z/pkg.tgz"
    exit 18
  fi
  say "INTEGRITY_OK"
else
  # 元数据不可用时不编造校验值；至少确认 gzip 结构完整，能挡住截断下载。
  say "INTEGRITY_UNAVAILABLE"
  if ! tar -tzf "$Z/pkg.tgz" >/dev/null 2>&1; then
    say "ARCHIVE_CORRUPT"
    rm -f "$Z/pkg.tgz"
    exit 18
  fi
fi

say "解包到临时目录"
rm -rf "$Z/stage"
mkdir -p "$Z/stage" || { say "MKDIR_FAILED"; exit 15; }
if ! tar -xzf "$Z/pkg.tgz" -C "$Z/stage"; then say "UNTAR_FAILED"; rm -rf "$Z/stage"; exit 15; fi
[ -d "$Z/stage/package" ] || { say "NO_PACKAGE_DIR"; rm -rf "$Z/stage"; exit 15; }
[ -f "$Z/stage/package/scripts/postinstall.mjs" ] || { say "NO_POSTINSTALL"; rm -rf "$Z/stage"; exit 15; }

say "展开运行时（约 500MB，需要几分钟）"
cd "$Z/stage/package" || { say "CD_FAILED"; exit 15; }
if ! "$NODE" scripts/postinstall.mjs > "$Z/install.log" 2>&1; then
  say "POSTINSTALL_FAILED"
  tail -15 "$Z/install.log"
  rm -rf "$Z/stage"
  exit 16
fi
if [ ! -f "$Z/stage/package/runtime/server/entry-http.js" ] || [ ! -f "$Z/stage/package/bin/zcode.mjs" ]; then
  say "NO_SERVER_ENTRY"
  tail -15 "$Z/install.log"
  rm -rf "$Z/stage"
  exit 17
fi
if ! "$NODE" --check "$Z/stage/package/bin/zcode.mjs" >/dev/null 2>&1; then
  say "ENTRY_SYNTAX"
  rm -rf "$Z/stage"
  exit 17
fi

# 验证通过后才切换：旧目录先留一份，切换失败可以回退。
rm -rf "$Z/package.old"
if [ -d "$Z/package" ] && ! mv "$Z/package" "$Z/package.old"; then
  say "SWAP_FAILED"
  rm -rf "$Z/stage"
  exit 20
fi
if ! mv "$Z/stage/package" "$Z/package"; then
  say "SWAP_FAILED"
  [ -d "$Z/package.old" ] && mv "$Z/package.old" "$Z/package"
  rm -rf "$Z/stage"
  exit 20
fi
rm -rf "$Z/stage" "$Z/package.old" "$Z/pkg.tgz" "$Z/package/payload/zcode-runtime.tar.gz"
rm -f "$Z/.ready"
touch "$Z/.ready" 2>/dev/null || { say "READY_MARK_FAILED"; exit 20; }
mark_installed_version "$V"

say "INSTALL_OK $V (node $NV)"
exit 0
