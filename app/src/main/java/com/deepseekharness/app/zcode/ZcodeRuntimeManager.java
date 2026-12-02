package com.deepseekharness.app.zcode;

import android.content.Context;
import android.os.SystemClock;

import com.deepseekharness.app.DshaApp;
import com.deepseekharness.app.util.SensitiveData;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * ZCode 运行时的唯一权威：状态、串行操作、身份核验、健康检查与有界自动恢复。
 *
 * <p>Activity 只订阅状态、触发动作；关掉页面、旋转、切到 DSH、应用退到后台都不会经过这里，所以不会
 * 误停 Node 服务。所有启动/停止/重启/修复都在同一条单线程队列上排队，重复点击只会复用同一个任务，
 * 不会拉起第二个实例。
 *
 * <p>服务进程由 {@link ZcodeProcessOwner} 持有：Node 必须以前台主进程方式运行在 proot 里（proot 带
 * {@code --kill-on-exit}，后台化的 Node 会随启动脚本一起被收走）。因此"就绪"不能只看某一行输出，
 * 必须同时满足：进程仍存活、身份符合 ZCode、Guest 侧端口与页面可达、App 侧 HTTP 页面可达。
 *
 * <p>安全边界：端口被占用不等于 ZCode 在跑；停止前必须重新核对 PID + 内核出生时刻 + 工作目录 +
 * 命令行。任何一项对不上就拒绝对话，不按端口、不按进程名、不按旧 PID 文件杀进程。
 */
public final class ZcodeRuntimeManager {

  public static final int PORT = 3030;
  public static final String HOME = ZcodeGuestControl.HOME;
  static final String BASE_URL = "http://127.0.0.1:3030/";

  /** 连续自动恢复上限；超过就停下来报告，绝不形成重启风暴。 */
  static final int MAX_RECOVERY_ATTEMPTS = 3;

  /** 安装所需的最小可用空间（KiB）：约 1.2 GiB，给解包与临时文件留余量。 */
  static final long INSTALL_DISK_KB = 1_200_000L;

  /** 从拉起服务到页面可用的总预算。超过就是 START_TIMEOUT，不是"再等等"。 */
  static final long READY_TIMEOUT_MS = 120_000L;

  /** 就绪轮询间隔：App 侧页面探测是本地请求，代价低。 */
  static final long READY_POLL_MS = 500L;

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

  /**
   * 一次健康判定的分层事实。
   *
   * <p>Guest 侧、App 侧与进程侧是三层独立证据，任何一层失败都不等于另外两层失败；把它们折叠成一句
   * "HEALTH_FAILED" 会让下一次定位重新回到猜。
   */
  public record Diagnostics(
      int guestPortOpen,
      String guestPage,
      String guestPageReason,
      String guestHttp,
      int guestPid,
      String guestStart,
      int appHttpStatus,
      String appError,
      boolean appMarker,
      String appAsset,
      String processState,
      String identitySource,
      String hostAliasDisk,
      String hostAliasProcess) {

    /** 身份凭证来源：Java 持有的进程句柄，还是 Guest 侧完整进程身份。 */
    public static final String JAVA_OWNED = "JAVA_OWNED";

    public static final String GUEST_VERIFIED = "GUEST_VERIFIED";
    public static final String UNCONFIRMED = "UNCONFIRMED";

    /** 一行诊断；不含页面正文、token 或 cookie。 */
    public String describe() {
      StringBuilder text = new StringBuilder("guest[port=").append(guestPortOpen);
      text.append(" page=").append(guestPage);
      text.append(" http=").append(guestHttp);
      text.append(" pid=").append(guestPid);
      if (!guestStart.isEmpty()) text.append(" start=").append(guestStart);
      if (!guestPageReason.isEmpty()) text.append(" reason=").append(guestPageReason);
      text.append("] app[http=").append(appHttpStatus);
      text.append(" marker=").append(appMarker ? 1 : 0);
      text.append(" asset=").append(appAsset);
      if (!appError.isEmpty()) text.append(" err=").append(appError);
      text.append("] identity=").append(identitySource);
      text.append(" proc[").append(processState).append(']');
      text.append(" alias[disk=").append(HostAlias.normalize(hostAliasDisk));
      text.append(" process=").append(HostAlias.normalize(hostAliasProcess)).append(']');
      return text.toString();
    }
  }

  /**
   * Host 补丁的两条独立事实。
   *
   * <p>{@code disk} 只说明磁盘上的入口文件是否含四项补丁；{@code process} 说明当前运行中的
   * Node 进程是否由<b>同一份字节</b>启动。只有两者同时成立才允许复用旧服务：磁盘 marker 存在
   * 完全不代表已经加载补丁的旧进程也带着新代码。
   */
  public record HostAlias(String disk, String process) {

    static final String PATCHED = "patched";
    static final String MISSING = "missing";
    static final String UNAVAILABLE = "unavailable";
    static final String LOADED = "loaded";
    static final String STALE = "stale";
    static final String UNKNOWN = "unknown";

    static HostAlias parse(String output) {
      return new HostAlias(
          token(output, "ZCODE_HOST_ALIAS_DISK"), token(output, "ZCODE_HOST_ALIAS_PROCESS"));
    }

    boolean diskPatched() {
      return PATCHED.equals(disk);
    }

    boolean processLoaded() {
      return LOADED.equals(process);
    }

    /** 唯一允许复用旧服务的条件。 */
    boolean provenLoaded() {
      return diskPatched() && processLoaded();
    }

    String describe() {
      return "alias_disk=" + normalize(disk) + " alias_process=" + normalize(process);
    }

    static String normalize(String value) {
      return value == null || value.isEmpty() ? UNKNOWN : value;
    }
  }

  private enum StopOutcome {
    STOP_CONFIRMED,
    ALREADY_STOPPED,
    STOP_REFUSED,
    STOP_FAILED,
    STOP_UNCONFIRMED;

    boolean confirmed() {
      return this == STOP_CONFIRMED || this == ALREADY_STOPPED;
    }
  }

  private record StopReport(StopOutcome outcome, String detail) {
    boolean confirmed() {
      return outcome != null && outcome.confirmed();
    }
  }

  private record GuestFacts(
      boolean portOpen, boolean pageOk, String pageReason, String http, int pid, String start) {

    static GuestFacts parse(String output) {
      return new GuestFacts(
          "1".equals(token(output, "ZCODE_PORT_OPEN")),
          "ok".equals(token(output, "ZCODE_PAGE")),
          token(output, "ZCODE_PAGE_REASON"),
          token(output, "ZCODE_HTTP"),
          (int) number(token(output, "ZCODE_PID")),
          token(output, "ZCODE_START"));
    }
  }

  private record AppFacts(
      int status, String error, boolean marker, String asset, boolean healthy) {}

  /** 等待页面期间看到的三种事实；"超时"要单独收集证据，不能直接当成失败结论。 */
  private enum Ready {
    PAGE_READY,
    PROCESS_GONE,
    TIMED_OUT
  }

  private interface Command {
    ZcodeControl.CommandResult run() throws IOException;
  }

  private final ZcodeControl control;
  private final ZcodeHealth.Fetch fetch;
  private final GuestGate gate;
  private final ZcodeLog log;
  private final Clock clock;
  private final long[] backoffMs;
  private final ZcodeProcessOwner owner;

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
  private Diagnostics diagnostics;
  private boolean userStopped;
  private volatile boolean ownsService;
  private int recoveryAttempts;
  private long nextRecoveryAtMs;
  private Future<?> pendingStart;
  private Future<?> pendingStop;

  /** 测试可收紧的就绪预算；生产沿用常量。 */
  long readyTimeoutMs = READY_TIMEOUT_MS;

  long readyPollMs = READY_POLL_MS;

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
    this.owner =
        new ZcodeProcessOwner(
            this.log,
            new ZcodeProcessOwner.Listener() {
              @Override
              public void onServiceOutput(long generation, String line) {
                // 输出已经由 ProcessOwner 有界落盘；这里不再重复处理。
              }

              @Override
              public void onServiceExit(ZcodeProcessOwner.Exit exit) {
                handleServiceExit(exit);
              }
            });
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

  /** 最近一次健康判定的分层事实；没有判定过时为 {@code null}。 */
  public Diagnostics diagnostics() {
    synchronized (lock) {
      return diagnostics;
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
                  fail("STOP_EXCEPTION", describe(failure));
                }
              });
      return pendingStop;
    }
  }

  /** 重启：先安全停止，再用现有安装重新启动；停止无法确认时绝不动安装目录。 */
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
                  StopReport stopped = stopService();
                  if (!stopped.confirmed()) {
                    fail("RESTART_STOP_UNCONFIRMED", stopped.detail());
                    return;
                  }
                  runStart("restart", false);
                } catch (Throwable failure) {
                  fail("RESTART_EXCEPTION", describe(failure));
                }
              });
      return pendingStart;
    }
  }

  /**
   * 修复：先安全停下，再用现有安装重启；只有重启仍失败且原因与安装完整性相关时才重装。
   *
   * <p>用户遇到 HTTP 000 时不应该每次都重新下载与展开 ZCode。停止未确认、端口冲突、Guest 不可用、
   * Node 版本过低、磁盘不足这些情况下重装毫无帮助，只会把一份可用的安装换成一份新的不确定。
   */
  public Future<?> repair() {
    synchronized (lock) {
      userStopped = false;
      recoveryAttempts = 0;
      nextRecoveryAtMs = 0;
      if (pendingStart != null && !pendingStart.isDone()) return pendingStart;
      pendingStart = ops.submit(() -> runRepair());
      return pendingStart;
    }
  }

  /**
   * 只核对现状，不启动任何东西。
   *
   * <p>页面回到前台时调用：后端还健康就保持原状态，页面自己重载；只有后端真的不可用才进入恢复队列。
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
                  log.event("REFRESH_FAILED", describe(failure));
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
              fail("RECOVERY_EXCEPTION", describe(failure));
            }
          },
          delay,
          TimeUnit.MILLISECONDS);
    }
  }

  /** 测试与退出清理用：不再接受新任务。 */
  void shutdown() {
    owner.shutdown();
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
                  fail("START_EXCEPTION", describe(failure));
                }
              });
      return pendingStart;
    }
  }

  private void runStart(String trigger, boolean forceInstall) {
    log.event("START_BEGIN", trigger);

    // 已经在服务的重试先不迁移状态：只有确认要重建服务时才进入 CHECKING_GUEST，
    // 否则"自有进程 + 补丁代际成立"的复核会把 READY 打散。未在服务时仍然先进入
    // CHECKING_GUEST，让闸门/检查失败能落到 FAILED。
    if (!state().isServing()) transition(ZcodeRuntimeState.CHECKING_GUEST, "guest");
    String blocker = gate.blocker();
    if (blocker != null) {
      fail("GUEST_" + blocker, "gate");
      return;
    }

    ZcodeControl.CommandResult inspected = command(control::inspect);
    if (inspected == null) {
      fail("INSPECT_FAILED", "exception");
      return;
    }
    if (inspected.timedOut()) {
      fail("INSPECT_TIMEOUT", inspected.describe());
      return;
    }
    if (inspected.exitCode() != 0) {
      fail("INSPECT_FAILED", inspected.describe() + " " + tail(inspected.output()));
      return;
    }
    String node = token(inspected.output(), "ZCODE_NODE");
    if (node.isEmpty()) {
      fail("INSPECT_FAILED", tail(inspected.output()));
      return;
    }
    if (!nodeAtLeast(node, 24, 14)) {
      fail("NODE_TOO_OLD", node);
      return;
    }
    // 只有 ready 才算已安装：outdated 说明文件完整但版本不是期望值，必须走一次重装，
    // 否则改 RUNTIME_VERSION 对已有 .ready 的设备完全不生效。
    String installState = token(inspected.output(), "ZCODE_INSTALL");
    String installedVersion = token(inspected.output(), "ZCODE_INSTALLED_VERSION");
    String targetVersion = token(inspected.output(), "ZCODE_TARGET_VERSION");
    boolean installed = "ready".equals(installState);
    if ("outdated".equals(installState)) {
      String from = installedVersion.isEmpty() ? "unknown" : installedVersion;
      String to = targetVersion.isEmpty() ? "unknown" : targetVersion;
      log.event("RUNTIME_OUTDATED", from + " -> " + to);
    }
    boolean ownedServing = !forceInstall && state().isServing() && locallyOwned();
    HostAlias alias = HostAlias.parse(inspected.output());
    log.event("HOST_ALIAS_STATE", alias.describe());

    // P0-1：先读磁盘补丁与运行代际，再决定是否复用自有进程。
    // locallyOwned() 只证明"这个进程是 Java 拉起来的"，不证明它是在补丁写入之后启动的；
    // 只有 patched + loaded 才允许直接复核复用，其余一律安全停止后重建。
    if (ownedServing && alias.provenLoaded()) {
      log.event("OWNED_PROCESS_RECHECK", "gen=" + owner.generation() + " " + owner.describe());
      verifyServing("owned-recheck", false);
      return;
    }

    // P0-2：自有进程仍在服务，但磁盘补丁或运行代际对不上 —— 先安全停止，再走完整启动。
    // 停止必须发生在 READY/DEGRADED 下（STOPPING 是合法迁移），不能先跳到 CHECKING_GUEST。
    if (ownedServing) {
      log.event(
          "OWNED_PROCESS_STALE",
          alias.describe() + " gen=" + owner.generation() + " " + owner.describe());
      if (!restartRequiredStop("owned-alias-stale")) return;
    }

    transition(ZcodeRuntimeState.CHECKING_GUEST, "guest");

    if (!installed || forceInstall) {
      long disk = number(token(inspected.output(), "ZCODE_DISK_KB"));
      if (disk > 0 && disk < INSTALL_DISK_KB) {
        fail("DISK_LOW", "kb=" + disk);
        return;
      }
      transition(ZcodeRuntimeState.INSTALLING, forceInstall ? "repair" : "install");
      ZcodeControl.CommandResult installedResult = command(control::install);
      if (installedResult == null) {
        fail("INSTALL_FAILED", "exception");
        return;
      }
      if (installedResult.timedOut()) {
        fail("INSTALL_TIMEOUT", installedResult.describe());
        return;
      }
      if (installedResult.exitCode() != 0
          || (!installedResult.output().contains("INSTALL_OK")
              && !installedResult.output().contains("RUNTIME_READY"))) {
        fail("INSTALL_FAILED", installedResult.describe() + " " + tail(installedResult.output()));
        return;
      }
      String mode = forceInstall ? "repair" : "install";
      log.event(
          "INSTALL_DONE", targetVersion.isEmpty() ? mode : mode + " version=" + targetVersion);
      // 重装换掉了整个 package：必须先重新读磁盘与代际，再决定能否复用旧进程。
      ZcodeControl.CommandResult fresh = command(control::inspect);
      if (fresh == null || fresh.timedOut() || fresh.exitCode() != 0) {
        fail("INSPECT_FAILED", fresh == null ? "exception-after-install" : fresh.describe());
        return;
      }
      inspected = fresh;
    }

    transition(ZcodeRuntimeState.STARTING, "start");
    ZcodeControl.CommandResult pre = null;
    for (int attempt = 0; attempt < 2; attempt++) {
      pre = command(control::start);
      if (pre == null) {
        fail("START_FAILED", "exception");
        return;
      }
      String preOutput = pre.output();
      if (pre.timedOut()) {
        fail("START_TIMEOUT", pre.describe());
        return;
      }
      if (pre.exitCode() == 24 || preOutput.contains("SERVER_PORT_OCCUPIED")) {
        // 端口被别的进程占着：明确失败，绝不清理端口、绝不杀未知进程。
        fail("PORT_CONFLICT", tail(preOutput));
        return;
      }
      if (pre.exitCode() == 21
          || preOutput.contains("NO_PACKAGE")
          || preOutput.contains("NO_ENTRY")) {
        fail("INSTALL_DAMAGED", tail(preOutput));
        return;
      }
      // 工作区缺失/不可写/被误指到安装目录：这不是安装问题，也不是端口问题，
      // 单独报出来，避免用户按"修复安装"反复重装却始终起不来。
      if (pre.exitCode() == 27 || preOutput.contains("WORKSPACE_UNAVAILABLE")) {
        fail("WORKSPACE_UNAVAILABLE", tail(preOutput));
        return;
      }
      if (pre.exitCode() == 28 || preOutput.contains("HOST_ALIAS_UNAVAILABLE")) {
        fail("HOST_ALIAS_UNAVAILABLE", tail(preOutput));
        return;
      }
      // P0-3：补丁未写入、或运行进程代际无法确认时，脚本明确要求重启。
      // 旧协议只回 SERVER_ALREADY_RUNNING 的同样不能当"已在运行"：它没有补丁证据，按重启处理。
      boolean patchedReuse = preOutput.contains("SERVER_ALREADY_RUNNING_PATCHED");
      boolean restartRequired =
          pre.exitCode() == 29
              || preOutput.contains("SERVER_REQUIRES_RESTART")
              || (preOutput.contains("SERVER_ALREADY_RUNNING") && !patchedReuse);
      if (restartRequired && !patchedReuse) {
        log.event("SERVER_RESTART_REQUIRED", "exit=" + pre.exitCode() + " " + tail(preOutput));
        if (attempt == 1) {
          // 停过一次仍然报重启：不再拉起第二个 Node，也不声称成功。
          fail("SERVER_RESTART_UNCONFIRMED", tail(preOutput));
          return;
        }
        if (!restartRequiredStop("alias-stale-external")) return;
        transition(ZcodeRuntimeState.CHECKING_GUEST, "restart-required");
        transition(ZcodeRuntimeState.STARTING, "start-after-restart");
        continue;
      }
      if (pre.exitCode() == 23 || preOutput.contains("SERVER_EXISTING_UNHEALTHY")) {
        // 已确认是自己的进程、补丁已加载，只是页面没起来：不重复拉起，交给健康检查判定。
        transition(ZcodeRuntimeState.VERIFYING, "verify-existing");
        verifyServing(preOutput, false);
        return;
      }
      if (patchedReuse) {
        ownsService = false;
        transition(ZcodeRuntimeState.VERIFYING, "verify-reuse");
        verifyServing(preOutput, false);
        return;
      }
      if (pre.exitCode() != 0) {
        fail("START_FAILED", pre.describe() + " " + tail(preOutput));
        return;
      }
      if (!preOutput.contains("SERVER_IDLE")) {
        fail("START_UNEXPECTED", tail(preOutput));
        return;
      }
      break;
    }
    if (pre == null || !pre.output().contains("SERVER_IDLE")) {
      fail("START_FAILED", "no-server-idle");
      return;
    }

    if (!launchService()) return;
    transition(ZcodeRuntimeState.VERIFYING, "verify");
    Ready ready = awaitServing();
    if (ready == Ready.PROCESS_GONE) {
      ZcodeProcessOwner.Exit exit = owner.lastExit();
      String output = owner.tail();
      // Host 别名补丁不可用（脚本 exit 28）不是安装损坏，也不是端口问题：单独报出来，
      // 避免用户按"修复安装"反复重装却始终起不来。
      if ((exit != null && exit.code() == 28) || output.contains("HOST_ALIAS_UNAVAILABLE")) {
        fail(
            "HOST_ALIAS_UNAVAILABLE",
            (exit == null ? "gen=" + owner.generation() : exit.describe())
                + (output.isEmpty() ? "" : " out=" + output));
        return;
      }
      fail(
          "PROCESS_EXITED",
          (exit == null ? "gen=" + owner.generation() : exit.describe())
              + (output.isEmpty() ? "" : " out=" + output));
      return;
    }
    verifyServing(pre == null ? "" : pre.output(), ready == Ready.TIMED_OUT);
  }

  /** 由 {@link ZcodeProcessOwner} 拉起前台 Node；失败时已经写好明确原因码。 */
  private boolean launchService() {
    ZcodeProcessOwner.Start started;
    try {
      started = owner.start(control::launchService);
    } catch (RuntimeException failed) {
      fail("PROCESS_START_FAILED", describe(failed));
      return false;
    }
    if (started == ZcodeProcessOwner.Start.FAILED) {
      fail("PROCESS_START_FAILED", "proc " + owner.failure());
      return false;
    }
    ownsService = true;
    log.event(
        "SERVICE_LAUNCH",
        "state=" + started + " gen=" + owner.generation() + " " + owner.describe());
    return true;
  }

  /**
   * 等 App 侧页面可用，同时盯着进程是否先退出。
   *
   * <p>"脚本打印过 SERVER_READY"不是证据：打印完立刻退出同样能通过文本匹配。这里以进程存活为前
   * 提、页面可用为条件；进程先退出就立刻返回，由调用方带真实退出码报错。超时不在本方法里下结论，
   * 而是交回上层继续采集 Guest 侧与进程侧的证据 —— 否则"App 侧连不上"会被误判成"服务没起来"。
   */
  private Ready awaitServing() {
    long generation = owner.generation();
    long deadline = nowMs() + readyTimeoutMs;
    while (true) {
      ZcodeProcessOwner.Exit exit = owner.lastExit();
      if (exit != null && exit.generation() == generation && !exit.expected()) {
        log.event("SERVICE_EXIT_DURING_START", exit.describe());
        return Ready.PROCESS_GONE;
      }
      if (pageReachable()) return Ready.PAGE_READY;
      if (nowMs() >= deadline) return Ready.TIMED_OUT;
      try {
        Thread.sleep(readyPollMs);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return Ready.TIMED_OUT;
      }
    }
  }

  /**
   * 判断"当前服务是否由本 App 启动并持续持有"。
   *
   * <p>这是自有进程的可信身份凭证：Java 确实 launch 过、ProcessOwner 仍持有确切 Process、当前代次没有
   * 非预期退出。它是独立于 Guest PID 的第二条证据来源，仅凭端口、HTTP 200 或 PID 文件都不能得出。
   */
  private boolean locallyOwned() {
    return ownsService && owner.holdsValidProcess();
  }

  /** 身份与页面必须同时成立才 READY；只有一边成立是 DEGRADED，两边都不成立是 FAILED。 */
  private void verifyServing(String contextOutput, boolean timedOut) {
    ZcodeControl.CommandResult probed = command(control::probe);
    String probeOutput = probed == null ? "" : probed.output();
    GuestFacts guest = GuestFacts.parse(probeOutput);
    ZcodeProcessIdentity current = ZcodeProcessIdentity.parse(probeOutput);
    // P0-4：磁盘补丁与运行进程代际来自 probe 的两条独立事实，任何一条不成立都不能给 READY。
    HostAlias alias = HostAlias.parse(probeOutput);

    // P0-1：两种服务所有权状态，凭证来源不同，绝不共用同一个身份判断条件。
    //  OWNED_PROCESS   —— 本 App 通过 ProcessOwner 启动并持有：以 Java 的确切进程句柄为身份凭证，
    //                     即使 Guest PID 解析失败（pid=0）也不判为身份不明。
    //  EXTERNAL_PROCESS —— 本 App 没有持有句柄：必须要求 Guest 侧 PID + 出生时刻 + 工作目录 + 命令行
    //                     完整核验，不能因为 HTTP 200 就认领未知进程。
    boolean owned = locallyOwned();
    boolean guestIdentityOk = current != null && current.isZcode(PORT, HOME);
    boolean identityOk = owned || guestIdentityOk;
    String identitySource =
        owned
            ? Diagnostics.JAVA_OWNED
            : (guestIdentityOk ? Diagnostics.GUEST_VERIFIED : Diagnostics.UNCONFIRMED);

    AppFacts app = appFacts();
    Diagnostics snapshot =
        new Diagnostics(
            guest.portOpen() ? 1 : 0,
            guest.pageOk() ? "ok" : "fail",
            guest.pageReason(),
            guest.http(),
            guest.pid(),
            guest.start(),
            app.status(),
            app.healthy() ? "" : app.error(),
            app.marker(),
            app.asset(),
            processState(owned),
            identitySource,
            alias.disk(),
            alias.process());
    synchronized (lock) {
      diagnostics = snapshot;
      // 身份快照只记录 Guest 侧核验通过的进程；自有进程即使 pid=0，identity 也为 null，
      // 但 identitySource=JAVA_OWNED 明确此时所有权来自 Java 句柄。
      identity = guestIdentityOk ? current : null;
    }
    boolean processOk = !ownsService || owner.alive();
    boolean aliasOk = alias.provenLoaded();

    // READY：自有进程和 Guest 完整身份都是合法凭证，但双侧健康检查与补丁代际一律不能省。
    if (aliasOk && identityOk && guest.portOpen() && guest.pageOk() && app.healthy() && processOk) {
      synchronized (lock) {
        recoveryAttempts = 0;
        nextRecoveryAtMs = 0;
      }
      transition(ZcodeRuntimeState.READY, "ready");
      log.event(
          "READY",
          "identity="
              + identitySource
              + " guest_pid="
              + (guest.pid() > 0 ? guest.pid() : "unavailable")
              + " "
              + (owned
                  ? owner.describe()
                  : (current == null ? "no-guest-identity" : current.describe()))
              + " "
              + alias.describe());
      return;
    }
    if (guestIdentityOk && guest.pageOk() && app.healthy() && !processOk) {
      fail("PROCESS_EXITED", "page-ok-but-process-gone " + snapshot.describe());
      return;
    }
    String budget = timedOut ? " timeout=" + readyTimeoutMs + "ms" : "";
    // 页面与身份都成立、唯独补丁代际证明不了：这不是"轻微不健康"，而是明确不能算就绪。
    if (identityOk && guest.pageOk() && app.healthy() && processOk && !aliasOk) {
      fail("HOST_ALIAS_NOT_LOADED", alias.describe() + budget + " " + snapshot.describe());
      return;
    }
    // "有响应证据"用 Guest 侧事实判断，不受 owned 凭证影响：自有进程身份有效不等于页面健康。
    // 否则任何失败都会被 owned 折叠成 DEGRADED，丢失 HEALTH_TIMEOUT / HEALTH_FAILED 的区分。
    if (guestIdentityOk || guest.portOpen() || app.marker() || app.status() > 0) {
      String reason;
      if (!identityOk) {
        reason = "IDENTITY_UNCONFIRMED";
      } else if (!processOk) {
        reason = "PROCESS_EXITED";
      } else if (!guest.pageOk()) {
        reason = "HEALTH_FAILED guest";
      } else {
        reason = "HEALTH_FAILED app";
      }
      String text = reason + budget + " " + snapshot.describe();
      transition(ZcodeRuntimeState.DEGRADED, text);
      log.event("DEGRADED", text);
      return;
    }
    // 没有任何响应（连接被拒/无页面）与"有响应但不对"是不同故障：前者是超时，后者是页面错误。
    String code = timedOut && app.status() == 0 ? "HEALTH_TIMEOUT" : "HEALTH_FAILED";
    fail(
        code,
        budget.trim()
            + " "
            + snapshot.describe()
            + (probeOutput.isEmpty() && contextOutput != null && !contextOutput.isEmpty()
                ? " " + tail(contextOutput)
                : ""));
  }

  private void runStop() {
    log.event("STOP_BEGIN", String.valueOf(state()));
    if (state() == ZcodeRuntimeState.STOPPED) {
      transition(ZcodeRuntimeState.STOPPED, "stopped");
      return;
    }
    transition(ZcodeRuntimeState.STOPPING, "stop");
    StopReport report = stopService();
    switch (report.outcome()) {
      case STOP_CONFIRMED, ALREADY_STOPPED -> {
        synchronized (lock) {
          identity = null;
        }
        transition(ZcodeRuntimeState.STOPPED, "stopped");
        log.event("STOPPED", report.detail());
      }
      case STOP_REFUSED -> fail("STOP_REFUSED", report.detail());
      case STOP_UNCONFIRMED -> fail("STOP_UNCONFIRMED", report.detail());
      case STOP_FAILED -> fail("STOP_FAILED", report.detail());
    }
  }

  /** 停止自己持有的进程时，给正常终止与强制终止各自的有界等待。 */
  static final long OWNED_STOP_TIMEOUT_MS = 5_000L;

  /**
   * P0-2：补丁代际不成立时，安全停止旧服务再回到可重新启动的状态。
   *
   * <p>复用既有 {@link #stopService()}：自有进程只对 Java 持有的确切句柄做有界停止，外部进程必须
   * 通过 Guest 侧 PID + 出生时刻 + 工作目录 + 命令行的完整核验。这里不新增任何按端口、按进程名
   * 或按名字批量结束进程的强杀逻辑；停止无法确认时直接终止本轮启动，绝不接着拉起第二个 Node。
   */
  private boolean restartRequiredStop(String reason) {
    transition(ZcodeRuntimeState.STOPPING, reason);
    StopReport stopped = stopService();
    if (!stopped.confirmed()) {
      fail("RESTART_STOP_UNCONFIRMED", stopped.outcome() + " " + stopped.detail());
      return false;
    }
    log.event("RESTART_STOP_CONFIRMED", reason + " " + stopped.outcome() + " " + stopped.detail());
    transition(ZcodeRuntimeState.STOPPED, reason);
    return true;
  }

  /** 停止服务并复核，但不改变对外状态。
   *
   * <p>"脚本说停了"不算数：还要端口关闭、页面不可达。停止未确认时调用方不得继续替换安装目录。
   * 按所有权分两条互斥路径：
   *
   * <ul>
   *   <li>OWNED_PROCESS —— 本 App 持有确切 Process：只对这个句柄做有界停止，不依赖 Guest 身份；
   *   <li>EXTERNAL_PROCESS —— 没有句柄：仍走 Guest 侧完整身份核验后再发信号，身份不明就拒绝。
   * </ul>
   */
  private StopReport stopService() {
    if (state() == ZcodeRuntimeState.STOPPED && !owner.alive()) {
      return new StopReport(StopOutcome.ALREADY_STOPPED, "stopped");
    }
    return locallyOwned() ? stopOwnedService() : stopExternalService();
  }

  /**
   * OWNED_PROCESS 停止：对 Java 已持有的确切 Process 做有界停止，再复核 Guest 端口与 HTTP。
   *
   * <p>ProcessOwner 的强制终止只针对它自己持有的那个 proot 进程，不会扩展成按 PID 或端口杀别的进程。
   * 如果 proot 退出后端口仍开放或页面仍可达，说明有别的进程接管，进入 STOP_UNCONFIRMED：既不杀未知
   * 进程，也不清理安装目录。
   */
  private StopReport stopOwnedService() {
    ZcodeProcessOwner.StopResult stopped = owner.stopOwned(OWNED_STOP_TIMEOUT_MS);
    if (!stopped.confirmed()) {
      return new StopReport(StopOutcome.STOP_UNCONFIRMED, "owned-stop " + stopped.describe());
    }
    ZcodeControl.CommandResult probed = command(control::probe);
    if (probed == null)
      return new StopReport(StopOutcome.STOP_UNCONFIRMED, "owned-probe-exception");
    boolean portOpen = "1".equals(token(probed.output(), "ZCODE_PORT_OPEN"));
    ZcodeHealth.Result health = ZcodeHealth.check(fetch, BASE_URL);
    if (portOpen || health.healthy()) {
      return new StopReport(
          StopOutcome.STOP_UNCONFIRMED,
          "owned-exit-but-busy port_open=" + (portOpen ? 1 : 0) + " " + health.summary());
    }
    owner.release();
    ownsService = false;
    return new StopReport(StopOutcome.STOP_CONFIRMED, "owned-stop " + stopped.describe());
  }

  /**
   * EXTERNAL_PROCESS 停止：没有 Java 句柄时，仍由 Guest 脚本按 PID + 出生时刻 + 工作目录 + 命令行
   * 核验身份后再发信号；身份不明一律拒绝，不放宽外部进程的安全保护。
   */
  private StopReport stopExternalService() {
    owner.expectExit();
    ZcodeControl.CommandResult stopped = command(control::stop);
    if (stopped == null) return new StopReport(StopOutcome.STOP_FAILED, "exception");
    String output = stopped.output();
    if (stopped.timedOut()) {
      return new StopReport(StopOutcome.STOP_FAILED, "STOP_TIMEOUT " + stopped.describe());
    }
    if (output.contains("REFUSED") || stopped.exitCode() == 25) {
      return new StopReport(StopOutcome.STOP_REFUSED, tail(output));
    }
    if (stopped.exitCode() == 26 || output.contains("STILL_RUNNING")) {
      return new StopReport(StopOutcome.STOP_UNCONFIRMED, tail(output));
    }
    if (stopped.exitCode() != 0 || !output.contains("STOPPED")) {
      return new StopReport(StopOutcome.STOP_UNCONFIRMED, tail(output));
    }
    ZcodeControl.CommandResult probed = command(control::probe);
    if (probed == null) return new StopReport(StopOutcome.STOP_UNCONFIRMED, "probe-exception");
    boolean portOpen = "1".equals(token(probed.output(), "ZCODE_PORT_OPEN"));
    ZcodeHealth.Result health = ZcodeHealth.check(fetch, BASE_URL);
    if (portOpen || health.healthy()) {
      // 脚本说停了，但端口/页面还在：可能是别的进程接手了端口。不宣称成功，也不去杀它。
      return new StopReport(
          StopOutcome.STOP_UNCONFIRMED, "port_open=" + (portOpen ? 1 : 0) + " " + health.summary());
    }
    owner.release();
    ownsService = false;
    return new StopReport(StopOutcome.STOP_CONFIRMED, "port=" + PORT);
  }

  private void runRepair() {
    try {
      log.event("REPAIR_BEGIN", String.valueOf(state()));
      StopReport stopped = stopService();
      if (!stopped.confirmed()) {
        // 停止未确认时绝不动安装目录：移动/删除 package 会把仍在运行的版本拆掉。
        fail("REPAIR_STOP_UNCONFIRMED", stopped.outcome() + " " + stopped.detail());
        return;
      }
      runStart("repair", false);
      if (state() == ZcodeRuntimeState.READY) {
        releaseCheckpoint();
        return;
      }
      String reason = detail();
      if (!reinstallHelps(reason)) {
        log.event("REPAIR_REINSTALL_SKIPPED", reason);
        return;
      }
      log.event("REPAIR_REINSTALL", reason);
      checkpoint();
      runStart("repair-install", true);
      if (state() == ZcodeRuntimeState.READY) {
        releaseCheckpoint();
      } else {
        // 验收没通过就保留 package.keep：回退能力不能在服务健康之前被清掉。
        log.event("REPAIR_KEEP_BACKUP", detail());
      }
    } catch (Throwable failure) {
      fail("REPAIR_EXCEPTION", describe(failure));
    }
  }

  /** 这些原因重装帮不上忙：装得再干净也解决不了端口被别人占、Guest 不可用或磁盘不足。 */
  private static boolean reinstallHelps(String reason) {
    String code = safe(reason);
    if (code.startsWith("GUEST_")
        || code.startsWith("PORT_CONFLICT")
        || code.startsWith("NODE_TOO_OLD")
        || code.startsWith("DISK_LOW")
        || code.startsWith("REPAIR_STOP_UNCONFIRMED")) {
      return false;
    }
    return true;
  }

  private void checkpoint() {
    ZcodeControl.CommandResult kept = command(control::checkpoint);
    if (kept == null || !kept.completed()) {
      log.event("CHECKPOINT_FAILED", kept == null ? "exception" : kept.describe());
      return;
    }
    log.event("CHECKPOINT", tail(kept.output()));
  }

  private void releaseCheckpoint() {
    ZcodeControl.CommandResult released = command(control::releaseCheckpoint);
    if (released == null || !released.completed()) {
      log.event("CHECKPOINT_RELEASE_FAILED", released == null ? "exception" : released.describe());
      return;
    }
    log.event("CHECKPOINT_RELEASED", tail(released.output()));
  }

  private void runRefresh() {
    ZcodeHealth.Result health = ZcodeHealth.check(fetch, BASE_URL);
    // 页面健康不等于补丁代际成立：磁盘换过字节而进程还是旧的时，refresh 不能把状态拉回 READY。
    HostAlias alias = aliasFacts();
    if (health.healthy() && alias.provenLoaded()) {
      if (state != ZcodeRuntimeState.READY) transition(ZcodeRuntimeState.READY, "refresh");
      return;
    }
    if (health.healthy()) {
      log.event("REFRESH_HOST_ALIAS_NOT_LOADED", alias.describe());
    }
    if (state.canTransitionTo(ZcodeRuntimeState.DEGRADED)) {
      transition(
          ZcodeRuntimeState.DEGRADED,
          health.healthy()
              ? "refresh HOST_ALIAS_NOT_LOADED " + alias.describe()
              : "refresh " + health.summary());
    }
    log.event("REFRESH_UNHEALTHY", health.summary() + " " + alias.describe());
  }

  /** 只读读取当前补丁代际；probe 失败时按 unknown 处理，绝不猜成已加载。 */
  private HostAlias aliasFacts() {
    ZcodeControl.CommandResult probed = command(control::probe);
    return HostAlias.parse(probed == null ? "" : probed.output());
  }

  private void runRecover(String reason) {
    if (userStopped) return;
    ZcodeHealth.Result health = ZcodeHealth.check(fetch, BASE_URL);
    if (health.healthy() && (!ownsService || owner.alive())) {
      HostAlias alias = aliasFacts();
      if (!alias.provenLoaded()) {
        // 只有页面层可用、补丁代际证明不了：保留服务但绝不宣称 READY，保存证据等下次启动重建。
        if (state.canTransitionTo(ZcodeRuntimeState.DEGRADED)) {
          transition(ZcodeRuntimeState.DEGRADED, "HOST_ALIAS_NOT_LOADED " + alias.describe());
        }
        log.event("RECOVER_ALIAS_NOT_LOADED", safe(reason) + " " + alias.describe());
        return;
      }
      // 只有页面层坏了：保留 Runtime，交给 Activity 重新加载页面。
      if (state != ZcodeRuntimeState.READY) transition(ZcodeRuntimeState.READY, "recover-page");
      log.event("RECOVER_PAGE_ONLY", safe(reason));
      return;
    }
    if (state.canTransitionTo(ZcodeRuntimeState.DEGRADED)) {
      transition(ZcodeRuntimeState.DEGRADED, "recover " + safe(reason));
    }
    StopReport stopped = stopService();
    if (!stopped.confirmed()) {
      fail("RECOVERY_STOP_UNCONFIRMED", stopped.outcome() + " " + stopped.detail());
      return;
    }
    runStart("recovery", false);
  }

  /** 包级测试入口：注入一次退出事件，用于验证代次隔离与迟到事件不会误伤新实例。 */
  void handleServiceExitForTest(ZcodeProcessOwner.Exit exit) {
    handleServiceExit(exit);
  }

  /** 进程退出事件：只负责把事实搬回状态机，真正的恢复走有界恢复预算。 */
  private void handleServiceExit(ZcodeProcessOwner.Exit exit) {
    if (exit == null) return;
    if (exit.generation() != owner.generation()) return;
    if (exit.expected()) {
      log.event("SERVICE_EXIT_EXPECTED", exit.describe());
      return;
    }
    try {
      ops.execute(
          () -> {
            if (!state().isServing()) return;
            if (isUserStopped()) return;
            if (exit.generation() != owner.generation()) return;
            if (owner.alive()) return;
            log.event("PROCESS_EXIT", exit.describe());
            transition(ZcodeRuntimeState.DEGRADED, "PROCESS_EXITED " + exit.describe());
            recover("process-exit");
          });
    } catch (RejectedExecutionException stopping) {
      // 已经在退出：不再调度恢复。
    }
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
    transition(ZcodeRuntimeState.FAILED, SensitiveData.redact(text));
  }

  /** 执行一条短命控制命令；异常折成 {@code null}，由调用方给出这一层的专用失败码。 */
  private ZcodeControl.CommandResult command(Command call) {
    try {
      return call.run();
    } catch (IOException | RuntimeException failed) {
      log.event("COMMAND_FAILED", describe(failed));
      return null;
    }
  }

  private boolean pageReachable() {
    try {
      ZcodeHealth.Response response = fetch.get(BASE_URL);
      return response != null
          && response.status() == 200
          && ZcodeHealth.looksLikeZcode(response.body());
    } catch (Exception unreachable) {
      return false;
    }
  }

  /** App 侧完整检查：一次页面 + 首页引用的第一个本地脚本。 */
  private AppFacts appFacts() {
    int[] status = {0};
    int[] assetStatus = {0};
    boolean[] marker = {false};
    ZcodeHealth.Fetch recorder =
        url -> {
          ZcodeHealth.Response response = fetch.get(url);
          if (response != null) {
            if (BASE_URL.equals(url)) {
              status[0] = response.status();
              marker[0] = ZcodeHealth.looksLikeZcode(response.body());
            } else if (assetStatus[0] == 0) {
              assetStatus[0] = response.status();
            }
          }
          return response;
        };
    ZcodeHealth.Result result = ZcodeHealth.check(recorder, BASE_URL);
    String asset =
        result.assetReady() ? "ok" : (assetStatus[0] > 0 ? "http" + assetStatus[0] : "fail");
    String error = result.reason() == null ? "" : result.reason();
    return new AppFacts(status[0], error, marker[0], asset, result.healthy());
  }

  private String processState() {
    return processState(locallyOwned());
  }

  private String processState(boolean owned) {
    return owned ? owner.describe() : "external " + owner.describe();
  }

  private static long nowMs() {
    return System.nanoTime() / 1_000_000L;
  }

  private static String describe(Throwable failure) {
    String text = failure.getMessage();
    String name = failure.getClass().getSimpleName();
    return SensitiveData.redact(text == null || text.isEmpty() ? name : name + ": " + text);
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
