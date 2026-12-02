#!/usr/bin/env python3
"""ZCode on Android must run as an Android local host, not as a desktop host.

Three things have to hold together and are covered here:

1. identity — the CLI is given a stable `ZCODE_SERVER_ID` / `ZCODE_SERVER_NAME` so the phone is
   addressable as itself across restarts;
2. workspace — the CLI is given a `ZCODE_WORKSPACE` that really exists on the phone and is reachable
   from the PRoot guest through the `/storage/emulated/0` bind;
3. wiring — the page can only ask for the native picker; it can never inject a path itself.

The shell assertions run the real `zcode-start.sh` against throwaway trees. Phone storage is
simulated with a real `/sdcard` directory (the guest path the bind produces); creating it requires
root, which this test skips cleanly without.
"""
import os
import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
START = ROOT / "app/src/main/assets/zcode-start.sh"
INSTALL = ROOT / "app/src/main/assets/zcode-install.sh"
CONTROL = ROOT / "app/src/main/java/com/deepseekharness/app/zcode/ZcodeGuestControl.java"
LOCAL_HOST = ROOT / "app/src/main/java/com/deepseekharness/app/zcode/ZcodeLocalHost.java"
BRIDGE = ROOT / "app/src/main/java/com/deepseekharness/app/zcode/ZcodeBridge.java"
PROTOCOL = ROOT / "app/src/main/java/com/deepseekharness/app/zcode/ZcodeBridgeProtocol.java"
WEB_ACTIVITY = ROOT / "app/src/main/java/com/deepseekharness/app/ui/ZcodeWebActivity.java"
PICKER = ROOT / "app/src/main/java/com/deepseekharness/app/ui/ZcodeWorkspacePickerActivity.java"
MANIFEST = ROOT / "app/src/main/AndroidManifest.xml"
MOBILE_JS = ROOT / "app/src/main/assets/zcode/mobile.js"

BASH = shutil.which("bash")
NODE = shutil.which("node")

ARGV_PROBE = """console.log("PROBE_ARGV " + JSON.stringify(process.argv.slice(2)));
console.log("PROBE_CWD " + process.cwd());
"""


def read(path):
    return path.read_text(encoding="utf8")


def run(args, home, workspace=None, extra_env=None):
    env = dict(os.environ)
    env["ZCODE_HOME"] = str(home)
    env.pop("ZCODE_VERSION", None)
    env.pop("ZCODE_FORCE", None)
    if workspace is None:
        env.pop("ZCODE_WORKSPACE", None)
    else:
        env["ZCODE_WORKSPACE"] = workspace
    if extra_env:
        env.update(extra_env)
    done = subprocess.run(
        [BASH, str(START)] + list(args),
        capture_output=True,
        text=True,
        timeout=120,
        env=env,
        cwd=str(ROOT),
    )
    return done.returncode, done.stdout + done.stderr


class FakeInstall(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="zcode-local-host-")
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


class IdentityTest(unittest.TestCase):
    """Stable device identity: one value per install, never per launch."""

    def test_device_id_is_persisted_not_random_per_launch(self):
        source = read(LOCAL_HOST)
        self.assertIn("SharedPreferences", source)
        self.assertIn('KEY_DEVICE = "deviceId"', source)
        self.assertIn("UUID.randomUUID()", source)
        # 生成后必须先读回持久值，不能再生成一次。
        device = source[source.index("public static synchronized String deviceId") :]
        self.assertLess(device.index("getString(KEY_DEVICE"), device.index("UUID.randomUUID"))

    def test_device_id_is_prefixed_and_shell_safe(self):
        source = read(LOCAL_HOST)
        self.assertIn('DEVICE_PREFIX = "android-"', source)
        # 只含 [a-z0-9-]，才能安全拼进 shell 环境变量。
        self.assertIn('replace("-", "")', source)

    def test_server_id_and_name_are_exported_to_the_cli(self):
        source = read(CONTROL)
        self.assertIn("ZCODE_SERVER_ID=", source)
        self.assertIn("ZCODE_SERVER_NAME=", source)
        self.assertIn("ZcodeLocalHost.deviceId(context)", source)
        self.assertIn("ZcodeLocalHost.DISPLAY_NAME", source)
        # 每个启动入口都要带上，不能只有 serve 带。
        for entry in ('"inspect"', '"start"'):
            self.assertIn(entry, source)
        serve = source[source.index("private String serveCommand") :]
        self.assertIn("workspaceEnv()", serve)

    def test_display_name_is_the_android_local_host(self):
        source = read(LOCAL_HOST)
        self.assertIn('"本机（Android）"', source)


class WorkspaceContractTest(unittest.TestCase):
    """The workspace must be a real phone directory, never the install tree."""

    def test_default_matches_script_and_control(self):
        local = re.search(r'DEFAULT_WORKSPACE = "([^"]+)"', read(LOCAL_HOST)).group(1)
        control = re.search(r'RUNTIME_WORKSPACE = "([^"]+)"', read(CONTROL)).group(1)
        script = re.search(r'WS="\$\{ZCODE_WORKSPACE:-([^}]+)\}"', read(START)).group(1)
        self.assertEqual(local, control)
        self.assertEqual(local, script)

    def test_validator_rejects_install_tree_and_relative_paths(self):
        source = read(LOCAL_HOST)
        self.assertIn('INSTALL_HOME = "/root/.zcode-cli"', source)
        self.assertIn("value.startsWith(INSTALL_HOME", source)
        self.assertIn('if (!value.startsWith("/")) return false;', source)
        self.assertIn('value.contains("/../")', source)

    def test_validator_rejects_storage_root(self):
        source = read(LOCAL_HOST)
        self.assertIn("phoneStorageRoot()", source)
        self.assertIn("isPhoneStorage(value)", source)
        self.assertIn("value.equals(phoneStorageRoot())", source)

    def test_phone_storage_prefixes_match_the_proroot_bind(self):
        source = read(LOCAL_HOST)
        for prefix in ("/sdcard", "/storage/emulated/0", "/mnt/sdcard", "/storage/self/primary"):
            self.assertIn(prefix, source)
        # bind 的来源就是 ContainerRuntime 的 /storage/emulated/0 -> /sdcard。
        runtime = read(ROOT / "app/src/main/java/com/deepseekharness/app/runtime/ContainerRuntime.java")
        self.assertIn('new Bind("/storage/emulated/0", "/sdcard")', runtime)


class ShellWorkspaceTest(FakeInstall):
    """Run the real script: phone storage is accepted only when it exists and is writable."""

    PHONE_ROOT = Path("/sdcard")
    PHONE_DIR = Path("/sdcard/dsha-zcode-test-project")

    def setUp(self):
        super().setUp()
        if os.geteuid() != 0:
            self.skipTest("phone-storage simulation needs root to create /sdcard")
        if not self.PHONE_ROOT.exists():
            self.PHONE_ROOT.mkdir(parents=True)
            self.addCleanup(self._remove_if_empty, self.PHONE_ROOT)
        if not self.PHONE_DIR.exists():
            self.PHONE_DIR.mkdir(parents=True)
            self.addCleanup(self._remove_if_empty, self.PHONE_DIR)

    @staticmethod
    def _remove_if_empty(path):
        try:
            if path.exists() and not any(path.iterdir()):
                path.rmdir()
        except OSError:
            pass

    def test_serve_passes_the_phone_directory_to_the_cli(self):
        code, out = run(["serve"], self.home, str(self.PHONE_DIR))
        self.assertEqual(code, 0, out)
        self.assertIn("SERVER_WORKSPACE_KIND phone", out)
        self.assertIn(str(self.PHONE_DIR), out)
        self.assertIn("--workspace", out)
        # CLI 收到的就是手机目录，而不是安装目录或 guest 私有目录。
        self.assertNotIn('"--workspace","%s/package"' % self.home, out)

    def test_inspect_reports_phone_kind_and_shared_storage(self):
        code, out = run(["inspect"], self.home, str(self.PHONE_DIR))
        self.assertEqual(code, 0, out)
        self.assertIn("ZCODE_WORKSPACE_KIND phone", out)
        self.assertIn("ZCODE_WORKSPACE_STATE ok", out)
        self.assertIn("ZCODE_SHARED_STORAGE mounted", out)

    def test_storage_root_is_not_a_project_directory(self):
        code, out = run(["inspect"], self.home, str(self.PHONE_ROOT))
        self.assertEqual(code, 0, out)
        self.assertIn("ZCODE_WORKSPACE_STATE phone-storage-root", out)
        code, out = run(["serve"], self.home, str(self.PHONE_ROOT))
        self.assertNotEqual(code, 0, out)
        self.assertIn("WORKSPACE_UNAVAILABLE WORKSPACE_PHONE_STORAGE_ROOT", out)

    def test_missing_phone_directory_fails_instead_of_being_created(self):
        missing = str(self.PHONE_DIR / "not-created")
        code, out = run(["serve"], self.home, missing)
        self.assertNotEqual(code, 0, out)
        self.assertIn("WORKSPACE_UNAVAILABLE WORKSPACE_PHONE_STORAGE_MISSING", out)
        self.assertFalse(Path(missing).exists(), "script must not fabricate a phone directory")

    def test_guest_workspace_still_creates_private_directories(self):
        target = self.root / "fresh" / "project"
        code, out = run(["serve"], self.home, str(target))
        self.assertEqual(code, 0, out)
        self.assertIn("SERVER_WORKSPACE_KIND guest", out)
        self.assertTrue(target.is_dir())


class WiringTest(unittest.TestCase):
    """The page can only request the picker; it cannot supply a path."""

    def test_bridge_exposes_pick_workspace_without_parameters(self):
        protocol = read(PROTOCOL)
        self.assertIn('case "pick-workspace" -> new Command(method, Map.of());', protocol)
        bridge = read(BRIDGE)
        self.assertIn('case "pick-workspace" -> host.onPickWorkspace();', bridge)
        self.assertIn("void onPickWorkspace();", bridge)

    def test_page_never_sends_a_path(self):
        js = read(MOBILE_JS)
        self.assertIn("type: 'pick-workspace'", js)
        # 只发类型，不带任何路径字段。
        at = js.index("type: 'pick-workspace'")
        block = js[max(0, at - 160) : at + 40]
        self.assertNotIn("path", block)

    def test_picker_is_registered_and_not_exported(self):
        manifest = read(MANIFEST)
        self.assertIn(".ui.ZcodeWorkspacePickerActivity", manifest)
        block = manifest[manifest.index("ZcodeWorkspacePickerActivity") :][:260]
        self.assertIn('android:exported="false"', block)

    def test_picker_returns_a_posix_path_not_a_content_uri(self):
        source = read(PICKER)
        self.assertIn("getAbsolutePath()", source)
        self.assertIn("EXTRA_PATH", source)
        # 不解析、不传递 SAF 的 content URI：Node 只认 POSIX 路径。
        self.assertNotIn("getContentResolver", source)
        self.assertNotIn("DocumentsContract", source)

    def test_picker_requires_storage_access(self):
        source = read(PICKER)
        self.assertIn("StorageAccess.granted(this)", source)
        self.assertIn("ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION", source)

    def test_web_activity_restarts_the_service_after_a_change(self):
        source = read(WEB_ACTIVITY)
        self.assertIn("REQ_WORKSPACE", source)
        self.assertIn("ZcodeLocalHost.setWorkspace(this, path)", source)
        self.assertIn("reloadAfterWorkspaceChange = true", source)
        self.assertIn("runtime.restart()", source)


class RelabelTest(unittest.TestCase):
    """The displayed host name is fixed at the DOM layer only."""

    def test_mobile_js_renames_this_computer(self):
        js = read(MOBILE_JS)
        self.assertIn("此电脑", js)
        self.assertIn("This PC", js)
        self.assertIn("LOCAL_NAME", js)
        self.assertIn("本机（Android）", js)

    def test_relabel_skips_scripts_and_code(self):
        js = read(MOBILE_JS)
        block = js[js.index("function relabel()") : js.index("function phone()")]
        for tag in ("SCRIPT", "STYLE", "TEXTAREA", "CODE", "PRE"):
            self.assertIn(tag, block)

    def test_mobile_js_does_not_touch_the_protocol(self):
        js = read(MOBILE_JS)
        for forbidden in ("WebSocket", "createSession", "workspaceKey"):
            self.assertNotIn(forbidden, js)

    def test_topbar_has_the_project_folder_button(self):
        js = read(MOBILE_JS)
        self.assertIn('id="dsha-zc-workspace"', js)
        css = read(ROOT / "app/src/main/assets/zcode/mobile.css")
        self.assertIn("#dsha-zc-workspace", css)


if __name__ == "__main__":
    unittest.main()
