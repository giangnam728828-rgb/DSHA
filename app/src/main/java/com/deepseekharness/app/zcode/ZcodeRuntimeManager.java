package com.deepseekharness.app.zcode;

import android.content.Context;
import android.os.SystemClock;

import com.deepseekharness.app.DshaApp;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * ZCode 运行时的唯一权威：状态、串行操作、身份核验、健康检查与有界自动恢复。
 *
 * <p>Activity 只订阅状态、触发动作；关掉页面、旋转、切到 DSH、应用退到后台都不会经过这里，
 * 所以不会误停 Node 服务。所有启动/停止/重启/修复都在同一条单线程队列上排队，重复点击只会
 * 复用同一个任务，不会拉起第二个实例。
 *
 * <p>安全边界：端口被占用不等于 ZCode 在跑；停止前必须重新核对 PID + 内核出生时刻 + 工作目录
 * + 命令行。任何一项对不上就拒绝对话，不按端口、不按进程名、不按旧 PID 文件杀进程。
 */
public final class ZcodeRuntimeManager {

  public static final int PORT = 3030;
  public static final String HOME = ZcodeGuestControl.HOME;
  static final String BASE_URL = "http://127.0.0.1:3030/";

  /** 连续自动恢复上限；超过就停下来报告，绝不形成重启风暴。 */
  static final int MAX_RECOVERY_ATTEMPTS = 3;

  /** 安装所需的最小可用空间（KiB）：约 1.2 GiB，给解包与临时文件留余量。 */
  static final long INSTALL_DISK_KB = 1_200_000L;

  private static final long[] DEFAULT_BACKOFF_MS = {5_000L, 15_000L, 45_000L};

  public interface Listener {
    void onRuntimeState(ZcodeRuntimeState previous, ZcodeRuntimeState state, String detail);
  }

  /** Guest 侧的前置条件；返回 null 表示可以继续，否则返回稳定的原因代码。 */
  public interface GuestGate {
    String blocker();
  }

  public interface Clock {
    long elapsedMs();
  }

  private final ZcodeControl control;
  private final ZcodeHealth.Fetch fetch;
  private final GuestGate gate;
  private final ZcodeLog log;
  private final Clock clock;
  private final long[] backoffMs;

  private final Object lock = new Object();
  private final ScheduledExecutorService ops =
      Executors.newSingleThreadScheduledExecutor(
          runnable -> {
            Thread thread = new Thread(runnable, "zcode-runtime");
            thread.setDaemon(true);
            return thread;
          });
  private final List<Listener> listeners = new CopyOnWriteArrayList<>();

  private ZcodeRuntimeState state = ZcodeRuntimeState.STOPPED;
  private String detail = "";
  private ZcodeProcessIdentity identity;
  private boolean userStopped;
  private int recoveryAttempts;
  private long nextRecoveryAtMs;
  private Future<?> pendingStart;
  private Future<?> pendingStop;

  public ZcodeRuntimeManager(Context context) {
    this(
        new ZcodeGuestControl(context),
        new ZcodeHttpFetch(),
        new ZcodeGuestGate(context),
        new ZcodeFileLog(context),
        SystemClock::elapsedRealtime,
        DEFAULT_BACKOFF_MS);
  }

  /** 测试与诊断注入用：不依赖 Android，也不改任何全局设置。 */
  ZcodeRuntimeManager(
      ZcodeControl control,
      ZcodeHealth.Fetch fetch,
      GuestGate gate,
      ZcodeLog log,
      Clock clock,
      long[] backoffMs) {
    this.control = control;
    this.fetch = fetch;
    this.gate = gate;
    this.log = log == null ? ZcodeLog.NONE : log;
    this.clock = clock;
    this.backoffMs = backoffMs == null || backoffMs.length == 0 ? DEFAULT_BACKOFF_MS : backoffMs;
  }

  /** 进程级单例由 Application 持有，Activity 重建不会重置运行状态。 */
  public static ZcodeRuntimeManager from(Context context) {
    return DshaApp.from(context).zcodeRuntime();
  }

  public ZcodeRuntimeState state() {
    synchronized (lock) {
      return state;
    }
  }

  public String detail() {
    synchronized (lock) {
      return detail;
    }
  }

  public ZcodeProcessIdentity identity() {
    synchronized (lock) {
      return identity;
    }
  }

  public boolean isUserStopped() {
    synchronized (lock) {
      return userStopped;
    }
  }

  public void addListener(Listener listener) {
    if (listener == null) return;
    for (Listener existing : listeners) {
      if (existing == listener) return;
    }
    listeners.add(listener);
    Listener[] snapshot = listeners.toArray(new Listener[0]);
    ZcodeRuntimeState current;
    String currentDetail;
    synchronized (lock) {
      current = state;
      currentDetail = detail;
    }
    for (Listener item : snapshot) item.onRuntimeState(current, current, currentDetail);
  }

  public void removeListener(Listener listener) {
    listeners.remove(listener);
  }

  // ------------------------------------------------------------------ 外部动作

  /** 手动启动：重置恢复预算与"用户已停止"标记。 */
  public Future<?> start() {
    return start("manual", false);
  }

  public Future<?> stop() {
    synchronized (lock) {
      userStopped = true;
      boolean startInFlight = pendingStart != null && !pendingStart.isDone();
      if (state == ZcodeRuntimeState.STOPPED && !startInFlight) {
        return CompletableFuture.completedFuture(null);
      }
      if (pendingStop != null && !pendingStop.isDone()) return pendingStop;
      pendingStop =
          ops.submit(
              () -> {
                try {
                  runStop();
                } catch (Throwable failure) {
                  fail("STOP_EXCEPTION", String.valueOf(failure));
                }
              });
      return pendingStop;
    }
  }

  public Future<?> restart() {
    synchronized (lock) {
      userStopped = false;
      recoveryAttempts = 0;
      nextRecoveryAtMs = 0;
      if (pendingStart != null && !pendingStart.isDone()) return pendingStart;
      pendingStart =
          ops.submit(
              () -> {
                try {
                  runStopQuiet();
                  runStart("restart", false);
                } catch (Throwable failure) {
                  fail("RESTART_EXCEPTION", String.valueOf(failure));
                }
              });
      return pendingStart;
    }
  }

  /** 修复：先安全停下，再强制重装，最后重新启动；任一步失败都保留原有安装。 */
  public Future<?> repair() {
    synchronized (lock) {
      userStopped = false;
      recoveryAttempts = 0;
      nextRecoveryAtMs = 0;
      if (pendingStart != null && !pendingStart.isDone()) return pendingStart;
      pendingStart =
          ops.submit(
              () -> {
                try {
                  runStopQuiet();
                  runStart("repair", true);
                } catch (Throwable failure) {
                  fail("REPAIR_EXCEPTION", String.valueOf(failure));
                }
              });
      return pendingStart;
    }
  }

  /**
   * 只核对现状，不启动任何东西。
   *
   * <p>页面回到前台时调用：后端还健康就保持原状态，页面自己重载；只有后端真的不可用才进入
   * 恢复队列。
   */
  public Future<?> refresh() {
    synchronized (lock) {
      if (state == ZcodeRuntimeState.STOPPED || state == ZcodeRuntimeState.FAILED) {
        return CompletableFuture.completedFuture(null);
      }
      if (state.isBusy()) {
        return pendingStart != null ? pendingStart : CompletableFuture.completedFuture(null);
      }
      Future<?> task =
          ops.submit(
              () -> {
                try {
                  runRefresh();
                } catch (Throwable failure) {
                  log.event("REFRESH_FAILED", String.valueOf(failure));
                }
              });
      return task;
    }
  }

  /**
   * 页面报错后的恢复入口：先判断是不是只有 WebView 层坏了。
   *
   * @return 本次调度对应的任务；被预算或退避挡住时返回已完成任务
   */
  public Future<?> recover(String reason) {
    long delay;
    synchronized (lock) {
      if (userStopped) return CompletableFuture.completedFuture(null);
      if (state.isBusy())
        return pendingStart != null ? pendingStart : CompletableFuture.completedFuture(null);
      if (recoveryAttempts >= MAX_RECOVERY_ATTEMPTS) {
        fail("AUTO_RECOVERY_EXHAUSTED", "attempts=" + recoveryAttempts + " reason=" + safe(reason));
        return CompletableFuture.completedFuture(null);
      }
      long now = clock.elapsedMs();
      if (now < nextRecoveryAtMs) return CompletableFuture.completedFuture(null);
      delay = backoffMs[Math.min(recoveryAttempts, backoffMs.length - 1)];
      recoveryAttempts++;
      nextRecoveryAtMs = now + delay;
      log.event(
          "RECOVERY_SCHEDULED",
          "attempt=" + recoveryAttempts + " delay=" + delay + " " + safe(reason));
      final int attempt = recoveryAttempts;
      return ops.schedule(
          () -> {
            try {
              log.event("RECOVERY_START", "attempt=" + attempt);
              runRecover(reason);
            } catch (Throwable failure) {
              fail("RECOVERY_EXCEPTION", String.valueOf(failure));
            }
          },
          delay,
          TimeUnit.MILLISECONDS);
    }
  }

  /** 测试与退出清理用：不再接受新任务。 */
  void shutdown() {
    ops.shutdownNow();
  }

  // ------------------------------------------------------------------ 流程

  private Future<?> start(String trigger, boolean forceInstall) {
    synchronized (lock) {
      if (pendingStart != null && !pendingStart.isDone()) return pendingStart;
      if (trigger.equals("manual")) {
        userStopped = false;
        recoveryAttempts = 0;
        nextRecoveryAtMs = 0;
      }
      pendingStart =
          ops.submit(
              () -> {
                try {
                  runStart(trigger, forceInstall);
                } catch (Throwable failure) {
                  fail("START_EXCEPTION", String.valueOf(failure));
                }
              });
      return pendingStart;
    }
  }

  private void runStart(String trigger, boolean forceInstall) {
    log.event("START_BEGIN", trigger);
    transition(ZcodeRuntimeState.CHECKING_GUEST, "guest");
    String blocker = gate.blocker();
    if (blocker != null) {
      fail("GUEST_" + blocker, "guest");
      return;
    }

    String inspected;
    try {
      inspected = control.inspect();
    } catch (Exception failed) {
      fail("INSPECT_FAILED", String.valueOf(failed));
      return;
    }
    String node = token(inspected, "ZCODE_NODE");
    if (node.isEmpty()) {
      fail("INSPECT_FAILED", tail(inspected));
      return;
    }
    if (!nodeAtLeast(node, 24, 14)) {
      fail("NODE_TOO_OLD", node);
      return;
    }
    boolean installed = "ready".equals(token(inspected, "ZCODE_INSTALL"));
    if (!installed || forceInstall) {
      long disk = number(token(inspected, "ZCODE_DISK_KB"));
      if (disk > 0 && disk < INSTALL_DISK_KB) {
        fail("DISK_LOW", "kb=" + disk);
        return;
      }
      transition(ZcodeRuntimeState.INSTALLING, forceInstall ? "repair" : "install");
      String output;
      try {
        output = control.install();
      } catch (Exception failed) {
        fail("INSTALL_FAILED", String.valueOf(failed));
        return;
      }
      if (!output.contains("INSTALL_OK") && !output.contains("RUNTIME_READY")) {
        fail("INSTALL_FAILED", tail(output));
        return;
      }
      log.event("INSTALL_DONE", forceInstall ? "repair" : "install");
    }

    transition(ZcodeRuntimeState.STARTING, "start");
    String started;
    try {
      started = control.start();
    } catch (Exception failed) {
      fail("START_FAILED", String.valueOf(failed));
      return;
    }
    if (started.contains("SERVER_PORT_OCCUPIED")) {
      // 端口被别的进程占着：明确失败，绝不清理端口、绝不杀未知进程。
      fail("PORT_CONFLICT", tail(started));
      return;
    }
    if (started.contains("SERVER_EXISTING_UNHEALTHY")) {
      // 已确认是自己的进程，只是页面没起来：不重复拉起，交给健康检查判定。
      transition(ZcodeRuntimeState.VERIFYING, "verify-existing");
      verifyServing(started);
      return;
    }
    if (!started.contains("SERVER_READY") && !started.contains("SERVER_ALREADY_RUNNING")) {
      fail("START_FAILED", tail(started));
      return;
    }

    transition(ZcodeRuntimeState.VERIFYING, "verify");
    verifyServing(started);
  }

  /** 身份与页面必须同时成立才 READY；只有一边成立是 DEGRADED，两边都不成立是 FAILED。 */
  private void verifyServing(String contextOutput) {
    ZcodeHealth.Result health = ZcodeHealth.check(fetch, BASE_URL);
    String probed = "";
    try {
      probed = control.probe();
    } catch (Exception failed) {
      log.event("PROBE_FAILED", String.valueOf(failed));
    }
    ZcodeProcessIdentity current = ZcodeProcessIdentity.parse(probed);
    boolean identityOk = current != null && current.isZcode(PORT, HOME);
    synchronized (lock) {
      identity = identityOk ? current : null;
    }
    if (identityOk && health.healthy()) {
      synchronized (lock) {
        recoveryAttempts = 0;
        nextRecoveryAtMs = 0;
      }
      transition(ZcodeRuntimeState.READY, "ready");
      log.event("READY", current.describe());
      return;
    }
    if (identityOk || health.healthy()) {
      String reason = identityOk ? "HEALTH_FAILED " + health.summary() : "IDENTITY_UNCONFIRMED";
      transition(ZcodeRuntimeState.DEGRADED, reason);
      log.event("DEGRADED", reason);
      return;
    }
    fail("HEALTH_FAILED", health.summary() + " " + tail(probed.isEmpty() ? contextOutput : probed));
  }

  private void runStop() {
    log.event("STOP_BEGIN", String.valueOf(state));
    if (state == ZcodeRuntimeState.STOPPED) {
      transition(ZcodeRuntimeState.STOPPED, "stopped");
      return;
    }
    transition(ZcodeRuntimeState.STOPPING, "stop");
    String output;
    try {
      output = control.stop();
    } catch (Exception failed) {
      fail("STOP_FAILED", String.valueOf(failed));
      return;
    }
    if (output.contains("REFUSED")) {
      fail("STOP_REFUSED", tail(output));
      return;
    }
    if (!output.contains("STOPPED")) {
      fail("STOP_UNCONFIRMED", tail(output));
      return;
    }
    String probed;
    try {
      probed = control.probe();
    } catch (Exception failed) {
      fail("STOP_UNCONFIRMED", String.valueOf(failed));
      return;
    }
    boolean portOpen = "1".equals(token(probed, "ZCODE_PORT_OPEN"));
    ZcodeHealth.Result health = ZcodeHealth.check(fetch, BASE_URL);
    if (portOpen || health.healthy()) {
      // 脚本说停了，但端口/页面还在：可能是别的进程接手了端口。不宣称成功。
      fail("STOP_UNCONFIRMED", "port_open=" + (portOpen ? 1 : 0) + " " + health.summary());
      return;
    }
    synchronized (lock) {
      identity = null;
    }
    transition(ZcodeRuntimeState.STOPPED, "stopped");
    log.event("STOPPED", "port=" + PORT);
  }

  /** 恢复前的静默停止：不改变对外状态，失败只记日志。 */
  private void runStopQuiet() {
    if (state == ZcodeRuntimeState.STOPPED) return;
    try {
      String output = control.stop();
      log.event("RECOVERY_STOP", tail(output));
    } catch (Exception failed) {
      log.event("RECOVERY_STOP_FAILED", String.valueOf(failed));
    }
  }

  private void runRefresh() {
    ZcodeHealth.Result health = ZcodeHealth.check(fetch, BASE_URL);
    if (health.healthy()) {
      if (state != ZcodeRuntimeState.READY) transition(ZcodeRuntimeState.READY, "refresh");
      return;
    }
    if (state.canTransitionTo(ZcodeRuntimeState.DEGRADED)) {
      transition(ZcodeRuntimeState.DEGRADED, "refresh " + health.summary());
    }
    log.event("REFRESH_UNHEALTHY", health.summary());
  }

  private void runRecover(String reason) {
    if (userStopped) return;
    ZcodeHealth.Result health = ZcodeHealth.check(fetch, BASE_URL);
    if (health.healthy()) {
      // 只有页面层坏了：保留 Runtime，交给 Activity 重新加载页面。
      if (state != ZcodeRuntimeState.READY) transition(ZcodeRuntimeState.READY, "recover-page");
      log.event("RECOVER_PAGE_ONLY", safe(reason));
      return;
    }
    if (state.canTransitionTo(ZcodeRuntimeState.DEGRADED)) {
      transition(ZcodeRuntimeState.DEGRADED, "recover " + safe(reason));
    }
    runStopQuiet();
    runStart("recovery", false);
  }

  // ------------------------------------------------------------------ 状态与工具

  private void transition(ZcodeRuntimeState next, String nextDetail) {
    ZcodeRuntimeState previous;
    String text = nextDetail == null ? "" : nextDetail;
    synchronized (lock) {
      previous = state;
      if (!state.canTransitionTo(next)) {
        log.event("STATE_REJECTED", previous + "->" + next + " " + text);
        return;
      }
      state = next;
      detail = text;
    }
    log.event("STATE", previous + "->" + next + (text.isEmpty() ? "" : " " + text));
    for (Listener listener : listeners) listener.onRuntimeState(previous, next, text);
  }

  private void fail(String code, String extra) {
    String text = code + (extra == null || extra.isEmpty() ? "" : " " + extra);
    log.event("FAIL", text);
    transition(ZcodeRuntimeState.FAILED, text);
  }

  private static String safe(String value) {
    return value == null ? "" : value;
  }

  static String token(String output, String key) {
    if (output == null || key == null) return "";
    for (String raw : output.split("\n")) {
      String line = raw.trim();
      if (!line.startsWith(key)) continue;
      if (line.length() > key.length() && line.charAt(key.length()) != ' ') continue;
      return line.substring(key.length()).trim();
    }
    return "";
  }

  /** 只取最后几行用于诊断，避免把整段安装日志塞进状态栏。 */
  static String tail(String output) {
    if (output == null) return "";
    String[] lines = output.trim().split("\n");
    int from = Math.max(0, lines.length - 4);
    StringBuilder text = new StringBuilder();
    for (int index = from; index < lines.length; index++) {
      if (text.length() > 0) text.append(" | ");
      text.append(lines[index].trim());
    }
    return text.length() > 400 ? text.substring(0, 400) : text.toString();
  }

  static boolean nodeAtLeast(String version, int major, int minor) {
    if (version == null) return false;
    String cleaned = version.trim();
    if (cleaned.startsWith("v")) cleaned = cleaned.substring(1);
    String[] parts = cleaned.split("\\.");
    if (parts.length < 2) return false;
    try {
      int actualMajor = Integer.parseInt(parts[0].replaceAll("[^0-9].*$", ""));
      int actualMinor = Integer.parseInt(parts[1].replaceAll("[^0-9].*$", ""));
      return actualMajor > major || actualMajor == major && actualMinor >= minor;
    } catch (NumberFormatException invalid) {
      return false;
    }
  }

  static long number(String value) {
    try {
      return Long.parseLong(value.trim());
    } catch (NumberFormatException invalid) {
      return 0;
    }
  }
}
