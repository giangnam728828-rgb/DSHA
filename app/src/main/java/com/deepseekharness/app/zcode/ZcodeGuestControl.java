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
 * <p>每次调用都先重写资产脚本再执行：升级后跑的永远是 APK 里的版本，不会留着上一版脚本
 * 在 Guest 里继续用旧规则判断进程。所有命令都在 {@code /root/.zcode-cli} 下执行，不碰 DSH
 * 的目录与端口。
 */
public final class ZcodeGuestControl implements ZcodeControl {

  static final String HOME = "/root/.zcode-cli";
  static final String START_SCRIPT = "zcode-start.sh";
  static final String INSTALL_SCRIPT = "zcode-install.sh";

  private static final long INSPECT_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(90);
  private static final long INSTALL_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(30);
  private static final long START_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(4);
  private static final long STOP_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(90);
  private static final long PROBE_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(60);

  private final Context context;

  public ZcodeGuestControl(Context context) {
    this.context = context.getApplicationContext();
  }

  @Override
  public String inspect() throws IOException {
    return script(START_SCRIPT, "inspect", INSPECT_TIMEOUT_MS);
  }

  @Override
  public String install() throws IOException {
    // 只有"没装好"或"用户点修复"才会走到这里；强制走完整校验与临时目录切换，
    // 避免半成品被 .ready 当成已安装。
    return script(INSTALL_SCRIPT, "", INSTALL_TIMEOUT_MS, "ZCODE_FORCE=1 ");
  }

  @Override
  public String start() throws IOException {
    return script(START_SCRIPT, "start", START_TIMEOUT_MS);
  }

  @Override
  public String stop() throws IOException {
    return script(START_SCRIPT, "stop", STOP_TIMEOUT_MS);
  }

  @Override
  public String probe() throws IOException {
    return script(START_SCRIPT, "probe", PROBE_TIMEOUT_MS);
  }

  /** 把资产脚本写到 Guest 再执行；脚本内容随 APK 走，不读用户可改的副本。 */
  private String script(String asset, String argument, long timeoutMs) throws IOException {
    return script(asset, argument, timeoutMs, "");
  }

  private String script(String asset, String argument, long timeoutMs, String environment)
      throws IOException {
    String body = readAsset(asset);
    String encoded =
        android.util.Base64.encodeToString(
            body.getBytes(StandardCharsets.UTF_8), android.util.Base64.NO_WRAP);
    String path = HOME + "/" + asset;
    String command =
        "mkdir -p "
            + HOME
            + " && printf '%s' '"
            + encoded
            + "' | base64 -d > "
            + path
            + " && chmod +x "
            + path
            + " && "
            + environment
            + "bash "
            + path
            + (argument.isEmpty() ? "" : " " + argument);
    return exec(command, timeoutMs);
  }

  /** 执行并回收全部输出；超时就杀，绝不无限等。输出有界，避免异常进程刷爆内存。 */
  private String exec(String command, long timeoutMs) throws IOException {
    ProotBootstrap boot = new ProotBootstrap(context, false);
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
    try {
      if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) process.destroyForcibly();
      reader.join(2_000);
    } catch (InterruptedException interrupted) {
      process.destroyForcibly();
      Thread.currentThread().interrupt();
      throw new IOException("INTERRUPTED", interrupted);
    }
    synchronized (output) {
      return output.toString();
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
