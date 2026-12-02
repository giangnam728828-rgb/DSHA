#!/usr/bin/env python3
"""ZCode 页面诊断接入的边界检查。

前端把草稿会话创建的四种收口压成同一句文案，唯一的现场证据是 console 里的结构化 warn。
这里校验注入脚本只做观测（不碰协议、不碰 WebSocket），以及原生侧确实把它落进运行日志。
"""
from pathlib import Path
import json
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "app/src/main/java/com/deepseekharness/app/ui/ZcodeWebScripts.java"
ACTIVITY = ROOT / "app/src/main/java/com/deepseekharness/app/ui/ZcodeWebActivity.java"
DIAGNOSTICS = ROOT / "app/src/main/java/com/deepseekharness/app/core/DiagnosticRepository.java"

NODE = shutil.which("node")


def extract_diagnostic_js():
    """把 Java 里的字符串拼接还原成真正会注入页面的那段 JS。

    不能按 "+" 切分：JS 字面量内部本身就有 "+"（例如 `v.name+': '`），那样会把字符串切碎。
    这里按 Java 字面量逐字符扫描，跳过行注释，只拼接字面量与 DIAGNOSTIC_PREFIX。
    """
    src = SCRIPTS.read_text(encoding="utf8")
    start = src.index("static final String DIAGNOSTIC_JS")
    end = src.index('})();";', start) + len('})();";')
    body = src[start:end]
    body = body[body.index("=") + 1 :]
    parts = []
    i, n = 0, len(body)
    escapes = {"n": "\n", "t": "\t", "r": "\r", '"': '"', "\\": "\\"}
    while i < n:
        ch = body[i]
        if ch == '"':
            i += 1
            buf = []
            while i < n:
                cur = body[i]
                if cur == "\\" and i + 1 < n:
                    buf.append(escapes.get(body[i + 1], body[i + 1]))
                    i += 2
                    continue
                if cur == '"':
                    i += 1
                    break
                buf.append(cur)
                i += 1
            parts.append("".join(buf))
        elif ch == "/" and i + 1 < n and body[i + 1] == "/":
            while i < n and body[i] != "\n":
                i += 1
        elif ch.isalpha() or ch == "_":
            j = i
            while j < n and (body[j].isalnum() or body[j] == "_"):
                j += 1
            if body[i:j] == "DIAGNOSTIC_PREFIX":
                parts.append("[dsha-zc]")
            i = j
        else:
            i += 1
    return "".join(parts)


class WebDiagnosticsTest(unittest.TestCase):
    def setUp(self):
        self.scripts = SCRIPTS.read_text(encoding="utf8")
        self.activity = ACTIVITY.read_text(encoding="utf8")

    def test_compose_prepends_diagnostics(self):
        """诊断必须在 mobile.js 之前执行，否则页面早期的握手失败抓不到。"""
        body = self.scripts[self.scripts.index("static String compose(") :]
        self.assertIn("DIAGNOSTIC_JS", body)
        self.assertLess(
            body.index("DIAGNOSTIC_JS"),
            body.index("window.__DSHA_ZCODE_CSS__"),
            "诊断脚本要排在 CSS 变量与 mobile.js 之前",
        )

    def test_diagnostics_cover_console_and_uncaught_errors(self):
        for token in ["CONSOLE_", "PAGE_ERROR", "UNHANDLED_REJECTION", "__dshaZcDiagInstalled"]:
            self.assertIn(token, self.scripts, "缺少诊断事件 " + token)

    def test_diagnostics_serialize_arguments(self):
        """对象必须序列化：原样传给 console 只会在 onConsoleMessage 里变成 [object Object]。"""
        self.assertIn("JSON.stringify", self.scripts)
        self.assertIn("instanceof Error", self.scripts)

    def test_diagnostics_do_not_patch_websocket(self):
        """包 WebSocket 会把诊断本身变成新的故障源，明确禁止。"""
        self.assertNotIn("window.WebSocket", self.scripts)
        self.assertNotIn("WebSocket =", self.scripts)

    def test_diagnostics_keep_original_console_behaviour(self):
        self.assertIn("orig.apply(this,arguments)", self.scripts)

    def test_activity_persists_console_lines(self):
        self.assertIn("onConsoleMessage(ConsoleMessage message)", self.activity)
        self.assertIn("WEB_CONSOLE", self.activity)
        self.assertIn("new ZcodeFileLog(this)", self.activity)

    def test_console_sink_is_bounded(self):
        """必须有每秒预算与单条截断，诊断不能自己把日志冲爆。"""
        self.assertIn("CONSOLE_LINES_PER_SECOND", self.activity)
        self.assertIn("CONSOLE_MAX_CHARS", self.activity)

    def test_only_diagnostics_and_errors_are_persisted(self):
        body = self.activity[self.activity.index("onConsoleMessage") :]
        self.assertIn("DIAGNOSTIC_PREFIX", body)
        self.assertIn("MessageLevel.ERROR", body)

    def test_diagnostic_report_exposes_runtime_log(self):
        """落盘了但导出里看不到等于没做：报告必须带上 zcode/runtime.log 的尾部。"""
        source = DIAGNOSTICS.read_text(encoding="utf8")
        self.assertIn('"zcode-runtime"', source)
        self.assertIn('"zcode/runtime.log"', source)
        self.assertIn("24L * 1024L", source, "必须只读尾部，不能把整份日志塞进报告")

    # ---------------------------------------------------------------- 真实执行

    def test_emit_does_not_recurse_into_its_own_hook(self):
        """emit 若走被替换后的 console.error，会命中自己的过滤正则无限递归。"""
        if NODE is None:
            self.skipTest("node 不在 PATH 上，无法执行注入脚本")
        js = extract_diagnostic_js()
        self.assertIn("rawError", js, "必须持有原始 console.error 引用")
        harness = """
const vm = require("vm");
const seen = [];
const native = (...a) => seen.push(a.join(" "));
const sandbox = { console: { error: native, warn: native, log: () => {} },
                  window: { addEventListener: () => {} } };
sandbox.console = Object.assign({}, sandbox.console);
vm.createContext(sandbox);
vm.runInContext(process.env.DIAG_SOURCE, sandbox);
sandbox.console.error("createSession 被拒", { status: "rejected", reasonCode: "x" });
sandbox.console.log("irrelevant line");
sandbox.console.error("plain failure");
console.log("SEEN " + JSON.stringify(seen));
"""
        with tempfile.NamedTemporaryFile("w", suffix=".js", delete=False) as f:
            f.write(harness)
            path = f.name
        try:
            done = subprocess.run(
                [NODE, path],
                capture_output=True,
                text=True,
                timeout=60,
                env={"DIAG_SOURCE": js, "PATH": "/usr/bin:/bin"},
            )
        finally:
            Path(path).unlink(missing_ok=True)
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertNotIn("Maximum call stack", done.stderr)
        seen = json.loads(done.stdout.split("SEEN ", 1)[1])
        diagnostic = [line for line in seen if line.startswith("[dsha-zc] CONSOLE_ERROR")]
        # 只有一条诊断行：递归会让这里出现成百上千条。
        self.assertEqual(len(diagnostic), 1, seen)
        self.assertIn("createSession 被拒", diagnostic[0])
        self.assertIn("reasonCode", diagnostic[0], "对象参数必须被序列化")
        # 原 console.error 行为必须保留：两条 error 调用各自仍然落到原始输出。
        raw_calls = [
            line
            for line in seen
            if line.startswith("createSession 被拒") and not line.startswith("[dsha-zc]")
        ]
        self.assertEqual(len(raw_calls), 1, seen)
        self.assertIn("plain failure", seen)
        # 不含关键词的 log 不产生诊断噪音。
        self.assertFalse([line for line in seen if "irrelevant" in line and "dsha-zc" in line])


if __name__ == "__main__":
    unittest.main()
