"""ZCode standalone Host 别名：补丁必须精确命中、幂等、错配即拒绝，且旧服务不能绕过代际检查。

上游 3.17.1 把浏览器传来的 hostId="local" 当成另一台设备，route() 只认 ownerHostId
（恒为 remote:server:<id>），项目/目录/会话因此报 project.host-offline；V4 createSession
又只送 workspaceId，服务端预留任务拿不到 workspacePath/projectId。DSHA 在运行时入口上
做 4 处定点补丁，这里逐条验证：四条都命中、重复执行不再改字节、源码漂移时 fail-closed、
缺文件时明确报错。

更重要的是"补丁写进磁盘"不等于"运行中的 Node 已加载补丁"。这里把代际证据也当成被测对象：
真实拉起一个带 ZCode 身份的 Node 服务，分别覆盖
  A 入口未打补丁 + 旧服务在跑          → 必须要求重启，不能回 SERVER_ALREADY_RUNNING
  B 磁盘已打补丁 + 旧进程早于补丁      → 进程侧必须是 stale，必须要求重启
  C 补丁已加载 + 代次有效              → 正常复用，不重启
  D 3030 被陌生进程占用                → PORT_CONFLICT / STOP_REFUSED，绝不停止未知进程
  E 停止失败（脚本侧拒绝）             → 不启动第二个 Node（Java 侧用例见 ZcodeRuntimeManagerTest）
"""

import hashlib
import json
import os
import re
import shutil
import socket
import subprocess
import tempfile
import time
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


def synthetic_entry():
    """4 段原文放进合法位置，node --check 才有意义。"""
    return (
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
        + "\n};\n"
    )


# 真实可核验的 ZCode 身份：cwd 是安装目录，cmdline 带 bin/zcode.mjs --web --port <n>。
# bin/zcode.mjs 是 ESM：桩必须用 import，否则 require 未定义，服务根本起不来。
SERVER_JS = """
import http from 'node:http';
const index = process.argv.indexOf('--port');
const port = Number(index >= 0 ? process.argv[index + 1] : 3030);
const body = '<html><head><title>ZCode</title></head><body><div id="root"></div></body></html>';
http.createServer((req, res) => {
  res.writeHead(200, { 'Content-Type': 'text/html' });
  res.end(body);
}).listen(port, '127.0.0.1', () => console.log('LISTENING ' + port));
setInterval(() => {}, 1000);
"""


def patch_source():
    source = read(START)
    match = re.search(r"<<'DSHA_PATCH_JS'\n(.*?)\nDSHA_PATCH_JS\n", source, re.S)
    if not match:
        raise AssertionError("zcode-start.sh 里找不到补丁脚本")
    return match.group(1)


def patch_script():
    with tempfile.TemporaryDirectory() as temp:
        path = Path(temp) / "patch.cjs"
        path.write_text(patch_source(), encoding="utf8")
        return path.read_text(encoding="utf8")


PATCH_JS = patch_script()


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def wait_port(port, timeout=15.0):
    deadline = time.time() + timeout
    while time.time() < deadline:
        with socket.socket() as sock:
            sock.settimeout(0.2)
            if sock.connect_ex(("127.0.0.1", port)) == 0:
                return True
        time.sleep(0.05)
    raise AssertionError(f"端口 {port} 没有在 {timeout}s 内监听")


def proc_start_ticks(pid):
    data = Path(f"/proc/{pid}/stat").read_text()
    return data[data.rindex(")") + 1 :].split()[19]


class PatchFixture(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        server = self.root / "package/runtime/server"
        server.mkdir(parents=True)
        self.target = server / "entry-http.js"
        # 4 段片段放进合法位置，node --check 才有意义。
        self.target.write_text(
            "// header\nfunction createProjectService(options2) {\n"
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


class LiveService(unittest.TestCase):
    """真实拉起带 ZCode 身份的服务，验证"旧服务不能绕过补丁代际"。"""

    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        self.home = self.root / "zcode-cli"
        self.pkg = self.home / "package"
        (self.pkg / "bin").mkdir(parents=True)
        (self.pkg / "runtime/server").mkdir(parents=True)
        (self.pkg / "package.json").write_text(
            json.dumps({"name": "@ljwei-stak/zcode-cli", "version": "3.17.1"}), encoding="utf8"
        )
        (self.pkg / "bin/zcode.mjs").write_text(SERVER_JS, encoding="utf8")
        self.entry = self.pkg / "runtime/server/entry-http.js"
        self.entry.write_text(synthetic_entry(), encoding="utf8")
        (self.home / ".ready").write_text("installed", encoding="utf8")
        self.ws = self.root / "ws"
        self.ws.mkdir()
        self.port = free_port()
        self.env = dict(os.environ)
        self.env.update(
            {
                "ZCODE_HOME": str(self.home),
                "ZCODE_PORT": str(self.port),
                "ZCODE_WORKSPACE": str(self.ws),
            }
        )
        self.proc = None
        self.foreign = None

    def tearDown(self):
        for process in (self.proc, self.foreign):
            if process is not None and process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    process.kill()
        self.temp.cleanup()

    # ---------------------------------------------------------------- 夹具动作
    def start_service(self):
        self.proc = subprocess.Popen(
            [
                node(),
                "bin/zcode.mjs",
                "--web",
                "--port",
                str(self.port),
                "--no-open",
                "--workspace",
                str(self.ws),
            ],
            cwd=str(self.pkg),
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        wait_port(self.port)

    def apply_patch(self):
        path = self.root / "patch.cjs"
        path.write_text(PATCH_JS, encoding="utf8")
        result = subprocess.run(
            [node(), str(path), str(self.entry)], capture_output=True, text=True, timeout=60
        )
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def digest(self):
        return hashlib.sha256(self.entry.read_bytes()).hexdigest()

    def write_record(self, sha, generation=1):
        pid = self.proc.pid
        content = (
            f"pid={pid}\n"
            f"start={proc_start_ticks(pid)}\n"
            f"cwd={os.readlink(f'/proc/{pid}/cwd')}\n"
            f"port={self.port}\n"
            f"alias_sha={sha}\n"
            f"alias_gen={generation}\n"
            "cli_version=3.17.1\n"
        )
        (self.home / "runtime.json").write_text(content, encoding="utf8")

    def run_script(self, subcommand):
        return subprocess.run(
            ["bash", str(START), subcommand],
            capture_output=True,
            text=True,
            env=self.env,
            timeout=120,
        )

    def token(self, output, key):
        for line in output.splitlines():
            if line.startswith(key + " "):
                return line[len(key) + 1 :].strip()
        return ""

    # ---------------------------------------------------------------- 用例
    def test_a_running_unpatched_service_requires_restart(self):
        """用例 A：入口未打补丁 + 身份完全匹配的旧服务在跑 + HTTP 200。"""
        self.start_service()
        precheck = self.run_script("start")
        self.assertEqual(precheck.returncode, 29, precheck.stdout + precheck.stderr)
        self.assertIn("SERVER_REQUIRES_RESTART", precheck.stdout)
        self.assertIn("HOST_ALIAS_MISSING", precheck.stdout)
        # 关键回归：不能只凭 PID + HTTP 200 就回"已在运行"。
        self.assertNotIn("SERVER_ALREADY_RUNNING", precheck.stdout)
        self.assertEqual("missing", self.token(precheck.stdout, "ZCODE_HOST_ALIAS_DISK"))

        # serve 是最后一道闸门，同样不能复用未加载补丁的旧服务。
        serve = self.run_script("serve")
        self.assertEqual(serve.returncode, 29, serve.stdout + serve.stderr)
        self.assertIn("SERVER_REQUIRES_RESTART", serve.stdout)
        # 脚本没有按端口或进程名杀掉旧服务，停止必须交给 Java 的安全停止路径。
        self.assertIsNone(self.proc.poll())

    def test_b_disk_patched_but_older_process_is_stale(self):
        """用例 B：磁盘补丁已写入，但运行中的进程在补丁写入之前启动。"""
        self.start_service()
        self.apply_patch()
        self.write_record("0" * 64)  # 旧进程启动时的摘要与当前磁盘不一致

        precheck = self.run_script("start")
        self.assertEqual(precheck.returncode, 29, precheck.stdout + precheck.stderr)
        self.assertIn("alias_disk=patched", precheck.stdout)
        self.assertIn("alias_process=stale", precheck.stdout)
        self.assertNotIn("SERVER_ALREADY_RUNNING", precheck.stdout)

        probe = self.run_script("probe")
        self.assertEqual("patched", self.token(probe.stdout, "ZCODE_HOST_ALIAS_DISK"))
        self.assertEqual("stale", self.token(probe.stdout, "ZCODE_HOST_ALIAS_PROCESS"))

    def test_c_patched_instance_with_matching_generation_is_reused(self):
        """用例 C：运行进程确实由已打补丁的入口启动，代次有效。"""
        self.start_service()
        self.apply_patch()
        self.write_record(self.digest())

        precheck = self.run_script("start")
        self.assertEqual(precheck.returncode, 0, precheck.stdout + precheck.stderr)
        self.assertIn("SERVER_ALREADY_RUNNING_PATCHED", precheck.stdout)
        self.assertNotIn("SERVER_REQUIRES_RESTART", precheck.stdout)

        probe = self.run_script("probe")
        self.assertEqual("patched", self.token(probe.stdout, "ZCODE_HOST_ALIAS_DISK"))
        self.assertEqual("loaded", self.token(probe.stdout, "ZCODE_HOST_ALIAS_PROCESS"))
        self.assertIsNone(self.proc.poll())

    def test_c2_serve_does_not_restart_a_loaded_service(self):
        """用例 C：serve 在补丁已加载时也不重启，只报复用。"""
        self.start_service()
        self.apply_patch()
        self.write_record(self.digest())
        serve = self.run_script("serve")
        self.assertEqual(serve.returncode, 0, serve.stdout + serve.stderr)
        self.assertIn("SERVER_ALREADY_RUNNING_PATCHED", serve.stdout)
        self.assertIsNone(self.proc.poll())

    def test_d_unknown_port_occupier_is_never_stopped(self):
        """用例 D：3030 有监听但身份无法确认属于 DSHA。"""
        script = self.root / "other-server.js"
        script.write_text(SERVER_JS, encoding="utf8")
        # 进程名、工作目录都不属于 ZCode 安装目录：身份核验必然失败。
        self.foreign = subprocess.Popen(
            [node(), str(script), "--port", str(self.port)],
            cwd=str(self.root),
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        wait_port(self.port)

        precheck = self.run_script("start")
        self.assertEqual(precheck.returncode, 24, precheck.stdout + precheck.stderr)
        self.assertIn("SERVER_PORT_OCCUPIED", precheck.stdout)

        serve = self.run_script("serve")
        self.assertEqual(serve.returncode, 24, serve.stdout + serve.stderr)

        stop = self.run_script("stop")
        self.assertEqual(stop.returncode, 25, stop.stdout + stop.stderr)
        self.assertIn("STOP_REFUSED", stop.stdout)
        self.assertIsNone(self.foreign.poll(), "未知进程不得被停止")

    def test_e_serve_refuses_when_start_is_blocked(self):
        """用例 E（脚本侧）：预检要求重启时，serve 不会偷偷再起一个 Node。"""
        self.start_service()
        serve = self.run_script("serve")
        self.assertEqual(serve.returncode, 29, serve.stdout + serve.stderr)
        self.assertIn("SERVER_REQUIRES_RESTART", serve.stdout)
        # 旧进程仍在，且没有第二个服务被拉起（端口仍由原进程持有）。
        self.assertIsNone(self.proc.poll())

    def test_inspect_is_read_only_and_reports_generation(self):
        """inspect 只读：不改入口文件、不写代际记录。"""
        before = self.entry.read_bytes()
        result = self.run_script("inspect")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual("missing", self.token(result.stdout, "ZCODE_HOST_ALIAS_DISK"))
        self.assertEqual("unknown", self.token(result.stdout, "ZCODE_HOST_ALIAS_PROCESS"))
        self.assertEqual(before, self.entry.read_bytes())
        self.assertFalse((self.home / "host-alias.state").exists())


class StartScriptContract(unittest.TestCase):
    def setUp(self):
        self.source = read(START)

    def test_serve_requires_patch_before_launch(self):
        self.assertIn(
            'ensure_host_alias_patch || { say "HOST_ALIAS_UNAVAILABLE"; exit 28; }', self.source
        )
        serve = self.source[self.source.index("cmd_serve()") :]
        self.assertLess(
            serve.index("ensure_host_alias_patch"),
            serve.index("exec node bin/zcode.mjs"),
            "补丁必须在 exec 之前",
        )

    def test_serve_checks_cli_version_before_patching(self):
        serve = self.source[self.source.index("cmd_serve()") :]
        self.assertLess(serve.index("read_cli_version"), serve.index("ensure_host_alias_patch"))
        self.assertLess(serve.index("ensure_host_alias_patch"), serve.index("write_record"))

    def test_inspect_reports_both_alias_facts(self):
        self.assertIn('echo "ZCODE_HOST_ALIAS_DISK $ALIAS_DISK"', self.source)
        self.assertIn('echo "ZCODE_HOST_ALIAS_PROCESS $ALIAS_PROCESS"', self.source)
        self.assertIn('alias_disk_state', self.source)
        self.assertIn('ALIAS_DISK="patched"', self.source)
        self.assertIn('ALIAS_DISK="missing"', self.source)

    def test_start_and_serve_do_not_short_circuit_on_http_200(self):
        # 复用标记只能紧跟在"磁盘 patched 且进程 loaded"的判定之后，两处（start / serve）各一次。
        guarded = re.compile(
            r'if \[ "\$ALIAS_DISK" = "patched" \] && \[ "\$ALIAS_PROCESS" = "loaded" \]; then\n'
            r'\s*say "SERVER_ALREADY_RUNNING_PATCHED \$PORT"'
        )
        self.assertEqual(
            len(guarded.findall(self.source)), 2, "start 与 serve 都必须先判代际再报复用"
        )
        for command in ("cmd_start()", "cmd_serve()"):
            body = self.source[self.source.index(command) :]
            self.assertIn("SERVER_REQUIRES_RESTART", body)
            self.assertIn("exit 29", body)

    def test_generation_recorded_before_exec(self):
        serve = self.source[self.source.index("cmd_serve()") :]
        self.assertIn("record_alias_generation", self.source)
        self.assertIn('say "HOST_ALIAS_PATCH_READY gen=$ALIAS_GEN', self.source)
        self.assertLess(serve.index("write_record"), serve.index("exec node bin/zcode.mjs"))

    def test_patch_blocks_match_checked_in_text(self):
        for block in BLOCKS:
            self.assertIn(block, self.source, "补丁原文与脚本不一致")


class RuntimeManagerContract(unittest.TestCase):
    def setUp(self):
        self.source = read(
            ROOT / "app/src/main/java/com/deepseekharness/app/zcode/ZcodeRuntimeManager.java"
        )

    def test_exit_28_is_reported_as_host_alias_unavailable(self):
        self.assertIn("exit.code() == 28", self.source)
        self.assertIn('fail(\n            "HOST_ALIAS_UNAVAILABLE"', self.source)

    def test_alias_facts_gate_every_readiness_path(self):
        self.assertIn("ZCODE_HOST_ALIAS_DISK", self.source)
        self.assertIn("ZCODE_HOST_ALIAS_PROCESS", self.source)
        self.assertIn("provenLoaded()", self.source)
        # READY 只在 aliasOk 成立时才允许。
        self.assertIn("if (aliasOk && identityOk", self.source)
        self.assertIn('"HOST_ALIAS_NOT_LOADED"', self.source)

    def test_restart_uses_existing_stop_mechanism(self):
        # P0-2：重启必须复用受管停止，不得新增 pkill/killall/按端口强杀。
        for forbidden in ("pkill", "killall", "lsof", "fuser", "Runtime.getRuntime().exec"):
            self.assertNotIn(forbidden, self.source, f"不得引入 {forbidden}")
        self.assertIn("restartRequiredStop", self.source)
        self.assertIn("stopService()", self.source)
        self.assertIn('"RESTART_STOP_UNCONFIRMED"', self.source)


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
    """真实执行 zcode-start.sh serve：先查版本、打补丁，再 exec 启动器。"""

    def test_serve_patches_before_exec(self):
        with tempfile.TemporaryDirectory() as temp:
            home = Path(temp) / "zcode-cli"
            server = home / "package/runtime/server"
            server.mkdir(parents=True)
            target = server / "entry-http.js"
            target.write_text(synthetic_entry(), encoding="utf8")
            (home / "package/package.json").write_text(
                json.dumps({"name": "@ljwei-stak/zcode-cli", "version": "3.17.1"}),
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
                    "ZCODE_PORT": str(free_port()),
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
            self.assertIn("CLI_VERSION 3.17.1", result.stdout)
            self.assertIn("HOST_ALIAS_PATCHED edits=4", result.stdout)
            self.assertIn("HOST_ALIAS_PATCH_READY", result.stdout)
            self.assertIn("STUB_STARTED", result.stdout)
            self.assertLess(
                result.stdout.index("HOST_ALIAS_PATCHED"), result.stdout.index("STUB_STARTED")
            )
            text = target.read_text(encoding="utf8")
            for marker in MARKERS:
                self.assertIn(marker, text)
            # 代次记录必须落盘，运行记录才能带上"本次启动用的是哪份字节"。
            state = (home / "host-alias.state").read_text(encoding="utf8")
            self.assertIn("gen=1", state)
            self.assertIn("sha=" + hashlib.sha256(target.read_bytes()).hexdigest(), state)
            record = (home / "runtime.json").read_text(encoding="utf8")
            self.assertIn("alias_sha=" + hashlib.sha256(target.read_bytes()).hexdigest(), record)
            self.assertIn("alias_gen=1", record)


if __name__ == "__main__":
    unittest.main(verbosity=2)
