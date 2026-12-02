#!/usr/bin/env python3
"""ZCode must treat the user's Documents folder as the workspace, never its own install tree.

`zcode-start.sh serve` used to `cd <home>/package` and exec the CLI without `--workspace`.
The CLI then falls back to `process.cwd()`, so the program files became the user's project:
workspace identity, file indexing and session context all pointed at the CLI install directory.

These tests run the real start script against throwaway trees. The serve path is exercised by
replacing `bin/zcode.mjs` with a real Node program that echoes its argv and cwd, so the
assertions cover the actual exec, not a grep of the source.
"""
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
START = ROOT / "app/src/main/assets/zcode-start.sh"
CONTROL = ROOT / "app/src/main/java/com/deepseekharness/app/zcode/ZcodeGuestControl.java"
MANAGER = ROOT / "app/src/main/java/com/deepseekharness/app/zcode/ZcodeRuntimeManager.java"

BASH = shutil.which("bash")
NODE = shutil.which("node")

ARGV_PROBE = """console.log("PROBE_ARGV " + JSON.stringify(process.argv.slice(2)));
console.log("PROBE_CWD " + process.cwd());
"""


def run(args, home, workspace=None):
    env = dict(os.environ)
    env["ZCODE_HOME"] = str(home)
    env.pop("ZCODE_VERSION", None)
    env.pop("ZCODE_FORCE", None)
    if workspace is None:
        env.pop("ZCODE_WORKSPACE", None)
    else:
        env["ZCODE_WORKSPACE"] = workspace
    done = subprocess.run(
        [BASH, str(START)] + list(args),
        capture_output=True,
        text=True,
        timeout=120,
        env=env,
        cwd=str(ROOT),
    )
    return done.returncode, done.stdout + done.stderr


class WorkspaceTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="zcode-workspace-test-")
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.home = self.root / "home"
        self.workspace = self.root / "Documents"
        package = self.home / "package"
        (package / "bin").mkdir(parents=True, exist_ok=True)
        (package / "runtime/server").mkdir(parents=True, exist_ok=True)
        (package / "package.json").write_text(
            '{\n  "name": "@ljwei-stak/zcode-cli",\n  "version": "3.17.1"\n}\n', encoding="utf8"
        )
        (package / "bin/zcode.mjs").write_text(ARGV_PROBE, encoding="utf8")
        (package / "runtime/server/entry-http.js").write_text(
            "// DSHA_LOCAL_HOST_ALIAS\n// DSHA_PROJECT_SAVE_NORMALIZE\n// DSHA_REUSE_ROOT\n// DSHA_SESSION_PROJECT_BIND\n", encoding="utf8"
        )
        (self.home / ".ready").write_text("", encoding="utf8")
        self.workspace.mkdir(parents=True, exist_ok=True)

    # ---------------------------------------------------------------- 默认值与一致性

    def test_default_workspace_is_documents(self):
        """不传 ZCODE_WORKSPACE 时默认必须是 /root/Documents，不是安装目录。"""
        code, out = run(["inspect"], self.home)
        self.assertEqual(code, 0, out)
        self.assertIn("ZCODE_WORKSPACE /root/Documents", out)
        self.assertNotIn("ZCODE_WORKSPACE %s" % (self.home / "package"), out)

    def test_java_and_shell_workspace_default_agree(self):
        java = CONTROL.read_text(encoding="utf8")
        match = re.search(r'RUNTIME_WORKSPACE\s*=\s*"([^"]+)"', java)
        self.assertIsNotNone(match, "ZcodeGuestControl.RUNTIME_WORKSPACE 缺失")
        shell = START.read_text(encoding="utf8")
        default = re.search(r'WS="\$\{ZCODE_WORKSPACE:-([^}]+)\}"', shell)
        self.assertIsNotNone(default, "zcode-start.sh 的 ZCODE_WORKSPACE 默认值缺失")
        self.assertEqual(match.group(1), default.group(1))
        self.assertEqual(match.group(1), "/root/Documents")

    def test_shell_default_matches_file_manager_directory(self):
        """默认工作区必须与 WorkspaceFilesActivity 的文档根目录是同一个 Guest 路径。"""
        activity = (
            ROOT / "app/src/main/java/com/deepseekharness/app/ui/WorkspaceFilesActivity.java"
        ).read_text(encoding="utf8")
        self.assertIn('"linux/ubuntu/root/Documents"', activity)
        self.assertIn('WS="${ZCODE_WORKSPACE:-/root/Documents}"', START.read_text(encoding="utf8"))

    # ---------------------------------------------------------------- 传给 CLI

    def test_serve_passes_workspace_flag_to_cli(self):
        """真实 exec：argv 必须带 --workspace <ws>，且 cwd 仍是安装目录（身份核验依赖它）。"""
        if NODE is None:
            self.skipTest("node 不在 PATH 上，无法执行 serve 的 exec 路径")
        code, out = run(["serve"], self.home, str(self.workspace))
        self.assertEqual(code, 0, out)
        self.assertIn("PROBE_ARGV ", out)
        argv = out.split("PROBE_ARGV ", 1)[1].split("\n", 1)[0]
        self.assertIn('"--workspace"', argv)
        self.assertIn('"%s"' % self.workspace, argv)
        self.assertIn("SERVER_WORKSPACE %s" % self.workspace, out)
        # cwd 不能挪走：probe/stop 按 cwd + cmdline 核验进程身份。
        self.assertIn("PROBE_CWD %s" % (self.home / "package"), out)

    def test_serve_creates_missing_workspace(self):
        if NODE is None:
            self.skipTest("node 不在 PATH 上")
        target = self.root / "fresh/Documents"
        self.assertFalse(target.exists())
        code, out = run(["serve"], self.home, str(target))
        self.assertEqual(code, 0, out)
        self.assertTrue(target.is_dir(), "缺失的工作区目录必须被创建")
        self.assertIn('"%s"' % target, out)

    # ---------------------------------------------------------------- 拒绝无效工作区

    def test_workspace_inside_install_dir_is_rejected(self):
        code, out = run(["serve"], self.home, str(self.home / "package"))
        self.assertEqual(code, 27, out)
        self.assertIn("WORKSPACE_UNAVAILABLE WORKSPACE_IS_INSTALL_DIR", out)
        self.assertNotIn("PROBE_ARGV", out, "非法工作区不能真的把 CLI 拉起来")

    def test_relative_workspace_is_rejected(self):
        code, out = run(["serve"], self.home, "relative/path")
        self.assertEqual(code, 27, out)
        self.assertIn("WORKSPACE_UNAVAILABLE WORKSPACE_NOT_ABSOLUTE", out)

    def test_uncreatable_workspace_is_rejected(self):
        # /proc 下无法创建目录；root 也一样。用它模拟"建不出来"的真实失败。
        code, out = run(["serve"], self.home, "/proc/zcode-workspace-uncreatable")
        self.assertEqual(code, 27, out)
        self.assertIn("WORKSPACE_UNAVAILABLE", out)

    def test_start_rejects_bad_workspace_before_launch(self):
        code, out = run(["start"], self.home, str(self.home / "package"))
        self.assertEqual(code, 27, out)
        self.assertIn("WORKSPACE_UNAVAILABLE", out)
        self.assertNotIn("SERVER_IDLE", out)

    def test_inspect_reports_state_without_side_effects(self):
        """inspect 只读：缺失目录应报 missing，而不是顺手建出来。"""
        target = self.root / "not-there"
        code, out = run(["inspect"], self.home, str(target))
        self.assertEqual(code, 0, out)
        self.assertIn("ZCODE_WORKSPACE_STATE missing", out)
        self.assertFalse(target.exists(), "inspect 不能创建目录")

    def test_inspect_flags_install_dir_workspace(self):
        code, out = run(["inspect"], self.home, str(self.home / "package"))
        self.assertEqual(code, 0, out)
        self.assertIn("ZCODE_WORKSPACE_STATE install-dir", out)

    def test_inspect_reports_ok_for_writable_workspace(self):
        code, out = run(["inspect"], self.home, str(self.workspace))
        self.assertEqual(code, 0, out)
        self.assertIn("ZCODE_WORKSPACE_STATE ok", out)

    # ---------------------------------------------------------------- Java 侧接线

    def test_manager_maps_exit_27_to_workspace_failure(self):
        source = MANAGER.read_text(encoding="utf8")
        self.assertIn("pre.exitCode() == 27", source)
        self.assertIn('fail("WORKSPACE_UNAVAILABLE"', source)

    def test_serve_command_exports_workspace(self):
        source = CONTROL.read_text(encoding="utf8")
        # 工作区不再写死常量：由用户选择的手机目录决定，常量只作兜底。
        self.assertIn("ZcodeLocalHost.workspace(context)", source)
        self.assertIn("ZCODE_WORKSPACE=", source)
        self.assertIn("ZCODE_SERVER_ID=", source)
        self.assertIn("ZCODE_SERVER_NAME=", source)
        serve = source[source.index("private String serveCommand") :]
        self.assertIn("workspaceEnv()", serve)

    def test_shell_quote_survives_spaces_and_quotes(self):
        source = CONTROL.read_text(encoding="utf8")
        self.assertIn("static String shellQuote(String value)", source)
        # 目录名可能带空格或单引号；必须做 '\'' 转义，不能直接拼进单引号里。
        self.assertIn("value.replace(\"'\", \"'\\\\''\")", source)


if __name__ == "__main__":
    unittest.main()
