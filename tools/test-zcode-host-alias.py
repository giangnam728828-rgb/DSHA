"""ZCode standalone Host 别名：补丁必须精确命中、幂等、错配即拒绝。

上游 3.17.1 把浏览器传来的 hostId="local" 当成另一台设备，route() 只认 ownerHostId
（恒为 remote:server:<id>），项目/目录/会话因此报 project.host-offline；V4 createSession
又只送 workspaceId，服务端预留任务拿不到 workspacePath/projectId。DSHA 在运行时入口上
做 4 处定点补丁，这里逐条验证：四条都命中、重复执行不再改字节、源码漂移时 fail-closed、
缺文件时明确报错，以及启动闸门确实在起服务前调用它。
"""

import json
import os
import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
START = ROOT / "app/src/main/assets/zcode-start.sh"


def read(path):
    return Path(path).read_text(encoding="utf8")


def node():
    found = shutil.which("node")
    if not found:
        raise unittest.SkipTest("node 不在 PATH 中")
    return found


# 与 @ljwei-stak/zcode-cli@3.17.1 的 server/entry-http.js 逐字一致的四段原文。
BLOCKS = [
    """  const route = async (hostId) => {
    if (!hostId || hostId === (options2.ownerHostId ?? "local")) return null;
    if (!options2.resolveHost) throw new Error("project.host-offline");
    return options2.resolveHost(hostId);
  };""",
    """    async saveProject(input2) {
      input2 = saveProjectSchema.parse(input2);
      if (input2.reuseExistingRoot && options2.ownerHostId && options2.ownerHostId !== "local")
        throw new Error("project.invalid-directory-open");""",
    """        if (hostId !== "local" || old || roots.length !== 1)
          throw new Error("project.invalid-directory-open");""",
    """    prepareSessionCreation: async (target2) => {
      const prepared2 = (await taskIndexRepo.getProjectRepository()).reserveCreatedTask({
        task: { ...target2, taskId: target2.sessionId },
        projectId: target2.projectId,
        creationCommand: target2.creationCommand,
        additionalDirectories: target2.additionalDirectories
      });
      return { sessionId: prepared2.taskId, additionalDirectories: prepared2.additionalDirectories };
    },""",
]

MARKERS = [
    "DSHA_LOCAL_HOST_ALIAS",
    "DSHA_PROJECT_SAVE_NORMALIZE",
    "DSHA_REUSE_ROOT",
    "DSHA_SESSION_PROJECT_BIND",
]


def patch_source():
    source = read(START)
    match = re.search(r"<<'DSHA_PATCH_JS'\n(.*?)\nDSHA_PATCH_JS\n", source, re.S)
    if not match:
        raise AssertionError("zcode-start.sh 里找不到补丁脚本")
    return match.group(1)


class PatchFixture(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        server = self.root / "package/runtime/server"
        server.mkdir(parents=True)
        self.target = server / "entry-http.js"
        # 4 段片段放进合法位置，node --check 才有意义。
        self.target.write_text(
            "// header\n"
            "function createProjectService(options2) {\n"
            + BLOCKS[0]
            + "\n  const service = {\n"
            + BLOCKS[1]
            + "\n    }\n  };\n  return service;\n}\n"
            "var ProjectRepository = class {\n"
            "  saveProject(input2) {\n"
            "    const old = null;\n"
            "    const roots = [];\n"
            "    const hostId = this.ownerHostId ?? \"local\";\n"
            + BLOCKS[2]
            + "\n  }\n};\n"
            "var extra = {\n"
            + BLOCKS[3]
            + "\n};\n// tail\n",
            encoding="utf8",
        )
        self.patch = self.root / "patch.cjs"
        self.patch.write_text(patch_source(), encoding="utf8")

    def tearDown(self):
        self.temp.cleanup()

    def run_patch(self):
        return subprocess.run(
            [node(), str(self.patch), str(self.target)],
            capture_output=True,
            text=True,
            timeout=60,
        )

    def test_applies_all_four_edits(self):
        result = self.run_patch()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("HOST_ALIAS_PATCHED edits=4", result.stdout)
        text = self.target.read_text(encoding="utf8")
        for marker in MARKERS:
            self.assertIn(marker, text)
        self.assertIn('hostId === "local" && typeof options2.ownerHostId === "string"', text)
        self.assertIn('startsWith("remote:server:")', text)
        # 别名只返回本机，绝不返回某个"远程服务"。
        self.assertIn('return null;', text)
        self.assertIn('resolvedWorkspacePath', text)
        self.assertIn('projectId: projectId ?? null', text)

    def test_is_idempotent(self):
        self.assertEqual(self.run_patch().returncode, 0)
        first = self.target.read_bytes()
        again = self.run_patch()
        self.assertEqual(again.returncode, 0, again.stderr)
        self.assertIn("HOST_ALIAS_PATCH already", again.stdout)
        self.assertEqual(self.target.read_bytes(), first)

    def test_fails_closed_on_source_drift(self):
        # 上游改了一个字节：必须报错且不改文件，不能"尽量打"。
        original = self.target.read_text(encoding="utf8").replace(
            'throw new Error("project.host-offline")',
            'throw new Error("project.host-unreachable")',
        )
        self.target.write_text(original, encoding="utf8")
        result = self.run_patch()
        self.assertEqual(result.returncode, 3, result.stdout + result.stderr)
        self.assertIn("HOST_ALIAS_PATCH_MISMATCH", result.stderr)
        self.assertEqual(self.target.read_text(encoding="utf8"), original)

    def test_missing_target_is_reported(self):
        self.target.unlink()
        result = self.run_patch()
        self.assertEqual(result.returncode, 2)
        self.assertIn("HOST_ALIAS_PATCH_NO_TARGET", result.stderr)

    def test_patch_source_keeps_only_server_owned_alias(self):
        source = patch_source()
        # 只认服务端自己的身份格式；别的远程 hostId 仍然走原路由。
        self.assertIn('options2.ownerHostId.startsWith("remote:server:")', source)
        self.assertNotIn('if (hostId === "local") return null;', source)
        self.assertNotIn('resolveHost("local")', source)
        # 不碰认证与 trusted host 通道。
        self.assertNotIn("/ws/host", source)
        self.assertNotIn("Authorization", source)


class StartScriptContract(unittest.TestCase):
    def setUp(self):
        self.source = read(START)

    def test_serve_requires_patch_before_launch(self):
        self.assertIn("ensure_host_alias_patch || { say \"HOST_ALIAS_UNAVAILABLE\"; exit 28; }", self.source)
        serve = self.source[self.source.index("cmd_serve()") :]
        self.assertLess(
            serve.index("ensure_host_alias_patch"),
            serve.index("exec node bin/zcode.mjs"),
            "补丁必须在 exec 之前",
        )

    def test_inspect_reports_alias_state(self):
        self.assertIn('echo "ZCODE_HOST_ALIAS $alias_state"', self.source)
        self.assertIn('alias_state="patched"', self.source)
        self.assertIn('alias_state="missing"', self.source)

    def test_patch_blocks_match_checked_in_text(self):
        for block in BLOCKS:
            self.assertIn(block, self.source, "补丁原文与脚本不一致")


class RuntimeManagerContract(unittest.TestCase):
    def test_exit_28_is_reported_as_host_alias_unavailable(self):
        source = read(ROOT / "app/src/main/java/com/deepseekharness/app/zcode/ZcodeRuntimeManager.java")
        self.assertIn("exit.code() == 28", source)
        self.assertIn('fail(\n            "HOST_ALIAS_UNAVAILABLE"', source)


class RealPackage(unittest.TestCase):
    """本机有 3.17.1 运行时副本时，直接在真实字节上验一次。"""

    CANDIDATES = [
        Path("/tmp/p0-entry-http.orig.js"),
        Path("/tmp/zrt/zcode/server/entry-http.js"),
        Path(os.environ.get("ZCODE_ENTRY_HTTP", "")),
    ]

    def test_real_entry_http_accepts_the_patch(self):
        source = next((p for p in self.CANDIDATES if p and p.is_file()), None)
        if source is None:
            self.skipTest("本机没有 3.17.1 运行时副本")
        with tempfile.TemporaryDirectory() as temp:
            target = Path(temp) / "entry-http.js"
            shutil.copyfile(source, target)
            patch = Path(temp) / "patch.cjs"
            patch.write_text(patch_source(), encoding="utf8")
            result = subprocess.run(
                [node(), str(patch), str(target)], capture_output=True, text=True, timeout=120
            )
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn("HOST_ALIAS_PATCHED edits=4", result.stdout)
            check = subprocess.run(
                [node(), "--check", str(target)], capture_output=True, text=True, timeout=120
            )
            self.assertEqual(check.returncode, 0, check.stderr)


class ServeFlow(unittest.TestCase):
    """真实执行 zcode-start.sh serve：先打补丁，再 exec 启动器。"""

    def test_serve_patches_before_exec(self):
        with tempfile.TemporaryDirectory() as temp:
            home = Path(temp) / "zcode-cli"
            server = home / "package/runtime/server"
            server.mkdir(parents=True)
            target = server / "entry-http.js"
            target.write_text(
                "function createProjectService(options2) {\n"
                + BLOCKS[0]
                + "\n  const service = {\n"
                + BLOCKS[1]
                + "\n    }\n  };\n  return service;\n}\n"
                "var ProjectRepository = class {\n"
                "  saveProject(input2) {\n"
                "    const old = null;\n"
                "    const roots = [];\n"
                "    const hostId = this.ownerHostId ?? \"local\";\n"
                + BLOCKS[2]
                + "\n  }\n};\n"
                "var extra = {\n"
                + BLOCKS[3]
                + "\n};\n",
                encoding="utf8",
            )
            entry = home / "package/bin"
            entry.mkdir(parents=True)
            # 启动器换成只会打印的桩：验证 exec 前补丁已落地。
            (entry / "zcode.mjs").write_text("console.log('STUB_STARTED');\n", encoding="utf8")
            workspace = Path(temp) / "ws"
            workspace.mkdir()
            env = dict(os.environ)
            env.update(
                {
                    "ZCODE_HOME": str(home),
                    "ZCODE_PORT": "3997",
                    "ZCODE_WORKSPACE": str(workspace),
                }
            )
            result = subprocess.run(
                ["bash", str(START), "serve"],
                capture_output=True,
                text=True,
                env=env,
                timeout=120,
            )
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertIn("HOST_ALIAS_PATCHED edits=4", result.stdout)
            self.assertIn("STUB_STARTED", result.stdout)
            self.assertLess(result.stdout.index("HOST_ALIAS_PATCHED"), result.stdout.index("STUB_STARTED"))
            text = target.read_text(encoding="utf8")
            for marker in MARKERS:
                self.assertIn(marker, text)


if __name__ == "__main__":
    unittest.main(verbosity=2)
