#!/usr/bin/env python3
"""The installed runtime version, not the .ready flag, decides whether to install.

Runs the real zcode-install.sh / zcode-start.sh against throwaway ZCODE_HOME trees so the
outdated path is exercised without downloading anything. Also pins the expected version in
Java and in the shell default together: a drift there makes devices reinstall forever or
never upgrade at all.
"""
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
INSTALL = ROOT / "app/src/main/assets/zcode-install.sh"
START = ROOT / "app/src/main/assets/zcode-start.sh"
CONTROL = ROOT / "app/src/main/java/com/deepseekharness/app/zcode/ZcodeGuestControl.java"
MANAGER = ROOT / "app/src/main/java/com/deepseekharness/app/zcode/ZcodeRuntimeManager.java"

BASH = shutil.which("bash")
NODE = shutil.which("node")


def run(script, args, home, version=None):
    env = dict(os.environ)
    env["ZCODE_HOME"] = str(home)
    env.pop("ZCODE_FORCE", None)
    if version is None:
        env.pop("ZCODE_VERSION", None)
    else:
        env["ZCODE_VERSION"] = version
    done = subprocess.run(
        [BASH, str(script)] + list(args),
        capture_output=True,
        text=True,
        timeout=120,
        env=env,
    )
    return done.returncode, done.stdout + done.stderr


class RuntimeVersionTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="zcode-version-test-")
        self.addCleanup(self.temp.cleanup)
        self.home = Path(self.temp.name)

    def tree(self, version, ready=True, entry=True):
        """A complete install at `version`; entry=False removes the server entry file."""
        package = self.home / "package"
        (package / "bin").mkdir(parents=True, exist_ok=True)
        (package / "runtime/server").mkdir(parents=True, exist_ok=True)
        if version is not None:
            (package / "package.json").write_text(
                '{\n  "name": "@ljwei-stak/zcode-cli",\n  "version": "%s"\n}\n' % version,
                encoding="utf8",
            )
        (package / "bin/zcode.mjs").write_text("console.log(1)\n", encoding="utf8")
        if entry:
            (package / "runtime/server/entry-http.js").write_text("//\n", encoding="utf8")
        if ready:
            (self.home / ".ready").write_text("", encoding="utf8")
        return self.home

    def test_java_and_shell_default_agree(self):
        java = CONTROL.read_text(encoding="utf8")
        match = re.search(r'RUNTIME_VERSION\s*=\s*"([^"]+)"', java)
        self.assertIsNotNone(match, "ZcodeGuestControl.RUNTIME_VERSION 缺失")
        shell = INSTALL.read_text(encoding="utf8")
        default = re.search(r'V="\$\{ZCODE_VERSION:-([^}]+)\}"', shell)
        self.assertIsNotNone(default, "zcode-install.sh 的 ZCODE_VERSION 默认值缺失")
        self.assertEqual(match.group(1), default.group(1))

    def test_ready_install_on_target_version_is_skipped(self):
        self.tree("3.17.2")
        code, out = run(INSTALL, ["--check"], self.home, "3.17.2")
        self.assertEqual(code, 0, out)
        self.assertIn("ZCODE_STATE READY 3.17.2", out)

    def test_old_ready_install_is_reported_outdated(self):
        """The decisive case: .ready exists but the version is behind, so it must not skip."""
        self.tree("3.17.1")
        code, out = run(INSTALL, ["--check"], self.home, "3.17.2")
        self.assertEqual(code, 1, out)
        self.assertIn("ZCODE_STATE OUTDATED 3.17.1", out)
        self.assertIn("ZCODE_TARGET 3.17.2", out)

    def test_ready_flag_without_package_json_is_not_ready(self):
        self.tree(None)
        code, out = run(INSTALL, ["--check"], self.home, "3.17.1")
        self.assertEqual(code, 1, out)
        self.assertIn("ZCODE_STATE UNKNOWN", out)

    def test_missing_entry_is_incomplete_even_on_target_version(self):
        self.tree("3.17.1", entry=False)
        code, out = run(INSTALL, ["--check"], self.home, "3.17.1")
        self.assertEqual(code, 1, out)
        self.assertIn("ZCODE_STATE INCOMPLETE", out)

    def test_missing_home_is_incomplete(self):
        code, out = run(INSTALL, ["--check"], self.home / "absent", "3.17.1")
        self.assertEqual(code, 1, out)
        self.assertIn("ZCODE_STATE INCOMPLETE", out)

    def test_inspect_reports_installed_version(self):
        if NODE is None:
            self.skipTest("node 不在 PATH 上，无法读取 package.json")
        self.tree("3.17.1")
        code, out = run(START, ["inspect"], self.home, "3.17.1")
        self.assertEqual(code, 0, out)
        self.assertIn("ZCODE_INSTALL ready", out)
        self.assertIn("ZCODE_INSTALLED_VERSION 3.17.1", out)
        self.assertIn("ZCODE_TARGET_VERSION 3.17.1", out)

    def test_inspect_reports_outdated_for_behind_install(self):
        if NODE is None:
            self.skipTest("node 不在 PATH 上，无法读取 package.json")
        self.tree("3.17.1")
        code, out = run(START, ["inspect"], self.home, "3.17.2")
        self.assertEqual(code, 0, out)
        self.assertIn("ZCODE_INSTALL outdated", out)
        self.assertIn("ZCODE_INSTALLED_VERSION 3.17.1", out)

    def test_inspect_without_expected_version_stays_ready(self):
        """旧调用方不传版本时行为不变，避免升级脚本与 App 的时序耦合。"""
        if NODE is None:
            self.skipTest("node 不在 PATH 上，无法读取 package.json")
        self.tree("3.17.1")
        code, out = run(START, ["inspect"], self.home, None)
        self.assertEqual(code, 0, out)
        self.assertIn("ZCODE_INSTALL ready", out)
        self.assertIn("ZCODE_TARGET_VERSION none", out)

    def test_manager_installs_for_anything_but_ready(self):
        source = MANAGER.read_text(encoding="utf8")
        self.assertIn('"ready".equals(installState)', source)
        self.assertIn('"outdated".equals(installState)', source)
        self.assertIn("RUNTIME_OUTDATED", source)

    def test_expected_version_reaches_both_scripts(self):
        source = CONTROL.read_text(encoding="utf8")
        self.assertIn(
            'script(START_SCRIPT, "inspect", INSPECT_TIMEOUT_MS, versionEnv() + workspaceEnv())',
            source,
        )
        self.assertIn('"ZCODE_FORCE=1 " + versionEnv()', source)
        self.assertIn('"ZCODE_VERSION=" + RUNTIME_VERSION', source)

    def test_install_writes_marker_on_success(self):
        source = INSTALL.read_text(encoding="utf8")
        self.assertIn('mark_installed_version "$V"', source)
        self.assertLess(
            source.index('mark_installed_version "$V"'),
            source.index('say "INSTALL_OK'),
            "版本标记必须在安装成功之后、INSTALL_OK 之前写入",
        )


if __name__ == "__main__":
    unittest.main()
