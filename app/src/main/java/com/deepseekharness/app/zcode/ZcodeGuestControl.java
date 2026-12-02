package com.deepseekharness.app.zcode;

import android.content.Context;

import com.deepseekharness.app.runtime.ProotBootstrap;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 在共享 Ubuntu Guest 内执行 ZCode 脚本。
 *
 * <p>每次调用都先重写资产脚本再执行：升级后跑的永远是 APK 里的版本，不会留着上一版脚本在 Guest
 * 里继续用旧规则判断进程。所有命令都在 {@code /root/.zcode-cli} 下执行，不碰 DSH 的目录与端口。
 *
 * <p>两类调用严格分开：
 *
 * <ul>
 *   <li>{@link #exec(String, long)} 用于 inspect/install/start/stop/probe 这类短命命令：有超时，超时
 *       就强杀，并把退出码、超时标记和耗时一起交回调用方；
 *   <li>{@link #launchService()} 用于 Node Web 服务：<b>不</b>经过这里的超时逻辑，直接把 proot 进程
 *       交给 {@link ZcodeProcessOwner}。用它执行 {@code waitFor} 加超时强杀等于把服务打死。
 * </ul>
 *
 * <p><b>运行模式统一</b>：所有 ZCode Guest 操作（launchService / inspect / install / start / stop /
 * probe / checkpoint / releaseCheckpoint）都经 {@link #newZcodeBootstrap()} 构造，强制使用 PRoot。
 * ZCode 的进程生命周期依赖 PRoot 的 {@code --kill-on-exit} 语义：启动器退出即收走容器内 tracee，
 * 这样 {@link ZcodeProcessOwner} 持有的前台进程才能成为可靠的所有权凭证。全局 {@code settings.proroot}
 * 与 DSH 的 RuntimeExecution 不受影响，这里只决定"本次 ZCode Guest 调用"用哪种运行时。
 */
public final class ZcodeGuestControl implements ZcodeControl {

  static final String HOME = "/root/.zcode-cli";
  static final String START_SCRIPT = "zcode-start.sh";
  static final String INSTALL_SCRIPT = "zcode-install.sh";

  /**
   * 内置 ZCode 运行时的期望版本，安装与版本判定都以它为准。
   *
   * <p>必须与 {@code app/src/main/assets/zcode-install.sh} 里 {@code ZCODE_VERSION} 的默认值一致：
   * 脚本默认值只服务手工执行，Android 侧始终显式传入这里的值。两边一旦漂移，设备会反复重装同一个
   * 版本或永远不升级，所以 {@code tools/test-zcode-runtime-version.py} 会断言二者相等。
   */
  static final String RUNTIME_VERSION = "3.17.1";

  /**
   * 未选择项目目录时的兜底工作区，必须与 {@code zcode-start.sh} 的默认值一致。
   *
   * <p>实际使用的工作区由 {@link ZcodeLocalHost#workspace(Context)} 决定：用户在选择器里选过就用
   * 那个目录，没选过才回到这里。常量保留给测试做三处一致性断言。
   */
  static final String RUNTIME_WORKSPACE = "/root/Documents";

  /**
   * ZCode 所有 Guest 操作固定强制 PRoot。用常量而非读取全局设置：{@code settings.proroot} 无论开或关，
   * 都不改变 ZCode 的运行方式，也不会把用户偏好写回。单元测试据此断言"Proroot 配置不影响 ZCode"。
   */
  static final boolean ZCODE_FORCE_PROOT = true;

  /** 控制进程被强杀后，等待它真正结束的上限；确认不了就明确报出来，不假装干净。 */
  private static final long TERMINATION_WAIT_MS = TimeUnit.SECONDS.toMillis(5);

  private static final long INSPECT_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(90);
  private static final long INSTALL_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(30);
  private static final long PRECHECK_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(120);
  private static final long STOP_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(90);
  private static final long PROBE_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(60);
  private static final long CHECKPOINT_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(3);

  private final Context context;

  public ZcodeGuestControl(Context context) {
    this.context = context.getApplicationContext();
  }

  /**
   * ZCode 专属运行时入口：强制 PRoot，不改变用户保存的模式，也不改 DSH 的全局设置。
   *
   * <p>第二个参数 {@code true} 只传给本次 ZCode Guest 调用，让它绕过 RuntimeExecution 里
   * "proroot 优先"的选择逻辑。这样 ZCode 的启动、探测与停止始终处在同一套带 {@code
   * --kill-on-exit} 的进程管理机制下，不会一边按 PRoot 语义持有前台进程、一边按 Proroot 语义管理它。
   */
  private ProotBootstrap newZcodeBootstrap() {
    return new ProotBootstrap(context, ZCODE_FORCE_PROOT);
  }

  @Override
  public CommandResult inspect() throws IOException {
    // 带上期望版本：脚本据此区分 ready / outdated。不带的话只凭 .ready 判定，
    // 改版本固定值后设备会一直停在旧运行时。
    // 同时带上工作区，让 inspect 如实报告它是否可写、是否被误指到安装目录。
    return script(START_SCRIPT, "inspect", INSPECT_TIMEOUT_MS, versionEnv() + workspaceEnv());
  }

  @Override
  public CommandResult install() throws IOException {
    // 只有"没装好"或"用户点修复"才会走到这里；强制走完整校验与临时目录切换，
    // 避免半成品被 .ready 当成已安装。
    return script(INSTALL_SCRIPT, "", INSTALL_TIMEOUT_MS, "ZCODE_FORCE=1 " + versionEnv());
  }

  private static String versionEnv() {
    return "ZCODE_VERSION=" + RUNTIME_VERSION + " ";
  }

  /**
   * 本机身份与工作区环境变量。
   *
   * <p>三个变量都由 CLI 在<b>服务启动时</b>读取，所以用户换项目目录后必须重启服务：
   *
   * <ul>
   *   <li>{@code ZCODE_SERVER_ID} —— 稳定的 Android 设备标识，写进 {@code /api/server-info} 的
   *       {@code serverId}。不设时 CLI 退回 {@code hostname()}，在 PRoot 里通常是 {@code
   *       localhost}，多台设备无法区分且随 ROM 变化；
   *   <li>{@code ZCODE_SERVER_NAME} —— 显示名；{@code createServerInfo} 会把它写进 {@code name}；
   *   <li>{@code ZCODE_WORKSPACE} —— 项目目录。绝不回退到 CLI 安装目录。
   * </ul>
   *
   * <p>路径里可能有空格与中文，统一用单引号包裹；设备 ID 由本类生成，只含 {@code [a-z0-9-]}。
   */
  private String workspaceEnv() {
    return "ZCODE_WORKSPACE="
        + shellQuote(ZcodeLocalHost.workspace(context))
        + " ZCODE_SERVER_ID="
        + shellQuote(ZcodeLocalHost.deviceId(context))
        + " ZCODE_SERVER_NAME="
        + shellQuote(ZcodeLocalHost.DISPLAY_NAME)
        + " ";
  }

  /** 单引号转义：把 {@code '} 变成 {@code '\''}，其余字符原样保留。 */
  static String shellQuote(String value) {
    if (value == null || value.isEmpty()) return "''";
    return "'" + value.replace("'", "'\\''") + "'";
  }

  @Override
  public CommandResult start() throws IOException {
    // 只做启动前判定（复用 / 端口冲突 / 可以新起 / 工作区可用），不拉起服务本身。
    return script(START_SCRIPT, "start", PRECHECK_TIMEOUT_MS, workspaceEnv());
  }

  @Override
  public CommandResult stop() throws IOException {
    return script(START_SCRIPT, "stop", STOP_TIMEOUT_MS);
  }

  @Override
  public CommandResult probe() throws IOException {
    return script(START_SCRIPT, "probe", PROBE_TIMEOUT_MS);
  }

  /**
   * 交出前台 Node Web 服务进程。
   *
   * <p>脚本的 {@code serve} 分支用 {@code exec node …} 把容器主进程替换成 Node：退出码就是 Node 的
   * 退出码，信号也能直达。这里只负责把 proot 进程交出去，不等待、不设超时。
   */
  @Override
  public Process launchService() throws IOException {
    ProotBootstrap boot = newZcodeBootstrap();
    return boot.execRootfs(serveCommand(readAsset(START_SCRIPT)), Map.of());
  }

  @Override
  public CommandResult checkpoint() throws IOException {
    // 同文件系统硬链接副本：几乎不占空间，但能在新版本装坏时把旧安装搬回来。
    // 只在没有现成副本时创建，绝不覆盖已有回退目录。
    String command =
        "Z="
            + HOME
            + "; if [ ! -d \"$Z/package\" ]; then echo CHECKPOINT_SKIPPED_NOTHING_INSTALLED;"
            + " elif [ -e \"$Z/package.keep\" ]; then echo CHECKPOINT_KEPT;"
            + " elif cp -al \"$Z/package\" \"$Z/package.keep\" 2>/dev/null; then"
            + " echo CHECKPOINT_OK; else rm -rf \"$Z/package.keep\"; echo CHECKPOINT_FAILED; fi";
    return exec(command, CHECKPOINT_TIMEOUT_MS);
  }

  @Override
  public CommandResult releaseCheckpoint() throws IOException {
    String command = "rm -rf " + HOME + "/package.keep && echo CHECKPOINT_RELEASED";
    return exec(command, TimeUnit.SECONDS.toMillis(60));
  }

  /** 把资产脚本写到 Guest 再执行；脚本内容随 APK 走，不读用户可改的副本。 */
  private CommandResult script(String asset, String argument, long timeoutMs) throws IOException {
    return script(asset, argument, timeoutMs, "");
  }

  private CommandResult script(String asset, String argument, long timeoutMs, String environment)
      throws IOException {
    String command =
        writeCommand(readAsset(asset), HOME + "/" + asset)
            + " && "
            + environment
            + "bash "
            + HOME
            + "/"
            + asset
            + (argument.isEmpty() ? "" : " " + argument);
    return exec(command, timeoutMs);
  }

  /** 同一个写入逻辑：base64 传输避免引号/换行在 proot 参数里被解释。 */
  private String writeCommand(String body, String path) {
    String encoded =
        android.util.Base64.encodeToString(
            body.getBytes(StandardCharsets.UTF_8), android.util.Base64.NO_WRAP);
    return "mkdir -p "
        + HOME
        + " && printf '%s' '"
        + encoded
        + "' | base64 -d > "
        + path
        + " && chmod +x "
        + path;
  }

  private String serveCommand(String body) {
    return writeCommand(body, HOME + "/" + START_SCRIPT)
        + " && "
        + workspaceEnv()
        + "bash "
        + HOME
        + "/"
        + START_SCRIPT
        + " serve";
  }

  /**
   * 执行短命命令并回收全部输出。
   *
   * <p>超时一定强杀并标记 {@code timedOut}；强杀之后还要确认控制进程真的结束，确认不了就在输出里
   * 留下 {@code TERMINATION_UNCONFIRMED}，不把"没杀干净"报成"已完成"。
   */
  private CommandResult exec(String command, long timeoutMs) throws IOException {
    long startedAt = System.nanoTime();
    ProotBootstrap boot = newZcodeBootstrap();
    Process process = boot.execRootfs(command, Map.of());
    StringBuilder output = new StringBuilder();
    Thread reader =
        new Thread(
            () -> {
              try (InputStream in = process.getInputStream();
                  BufferedReader lines =
                      new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = lines.readLine()) != null) {
                  synchronized (output) {
                    output.append(line).append('\n');
                    if (output.length() > 60_000) output.delete(0, 30_000);
                  }
                }
              } catch (IOException ignored) {
                // 进程退出时流关闭属正常。
              }
            },
            "zcode-control-reader");
    reader.setDaemon(true);
    reader.start();
    boolean timedOut = false;
    int exitCode;
    try {
      if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
        timedOut = true;
        process.destroyForcibly();
        if (!process.waitFor(TERMINATION_WAIT_MS, TimeUnit.MILLISECONDS)) {
          append(output, "TERMINATION_UNCONFIRMED");
        }
      }
      reader.join(2_000);
      exitCode = timedOut ? -1 : process.exitValue();
    } catch (InterruptedException interrupted) {
      process.destroyForcibly();
      Thread.currentThread().interrupt();
      throw new IOException("INTERRUPTED", interrupted);
    }
    long elapsedMs = Math.max(0L, (System.nanoTime() - startedAt) / 1_000_000L);
    String text;
    synchronized (output) {
      text = output.toString();
    }
    return timedOut
        ? CommandResult.timedOut(text, elapsedMs)
        : new CommandResult(text, exitCode, false, elapsedMs);
  }

  private static void append(StringBuilder output, String line) {
    synchronized (output) {
      output.append(line).append('\n');
    }
  }

  private String readAsset(String name) throws IOException {
    try (InputStream in = context.getAssets().open(name)) {
      byte[] buffer = new byte[8192];
      StringBuilder text = new StringBuilder();
      int read;
      while ((read = in.read(buffer)) > 0) {
        text.append(new String(buffer, 0, read, StandardCharsets.UTF_8));
      }
      return text.toString();
    }
  }
}
