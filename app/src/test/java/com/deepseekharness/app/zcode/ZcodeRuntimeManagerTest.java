package com.deepseekharness.app.zcode;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.deepseekharness.app.zcode.ZcodeControl.CommandResult;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.junit.After;
import org.junit.Test;

/**
 * 运行时管理器：单飞、身份、端口冲突、健康检查、恢复预算、停止安全，以及进程生命周期的回归。
 *
 * <p>这里的关键回归是"打印过 SERVER_READY 不等于服务活着"，以及"READY 之后进程被杀"：两者都必须
 * 作为进程事实被识别，而不是被 HTTP 轮询掩盖。
 */
public final class ZcodeRuntimeManagerTest {

  private static final String PROBE =
      "ZCODE_PORT 3030\n"
          + "ZCODE_PORT_OPEN 1\n"
          + "ZCODE_PAGE ok\n"
          + "ZCODE_HTTP 200\n"
          + "ZCODE_PID 4242\n"
          + "ZCODE_START 998877\n"
          + "ZCODE_CWD /root/.zcode-cli/package\n"
          + "ZCODE_ARG node\n"
          + "ZCODE_ARG bin/zcode.mjs\n"
          + "ZCODE_ARG --web\n"
          + "ZCODE_ARG --port\n"
          + "ZCODE_ARG 3030\n"
          + "ZCODE_HOST_ALIAS_DISK patched\n"
          + "ZCODE_HOST_ALIAS_PROCESS loaded\n";

  private static final String IDLE = "SERVER_IDLE 3030";

  // ------------------------------------------------------------------ 夹具

  private static final class Control implements ZcodeControl {
    final List<String> calls = new CopyOnWriteArrayList<>();
    volatile String inspect =
        "ZCODE_NODE 24.14.0\nZCODE_INSTALL ready\nZCODE_DISK_KB 9999999\n"
            + "ZCODE_HOST_ALIAS_DISK patched\nZCODE_HOST_ALIAS_PROCESS loaded";
    volatile CommandResult installResult = CommandResult.ok("INSTALL_OK 3.17.1", 10);
    volatile CommandResult startResult = CommandResult.ok(IDLE, 10);
    volatile CommandResult stopResult = CommandResult.ok("STOPPED", 10);
    volatile CommandResult probeResult = CommandResult.ok(PROBE, 10);

    /** 依次取用的预检结果；用完后回落到 {@link #startResult}。 */
    final java.util.Deque<CommandResult> startResults =
        new java.util.concurrent.ConcurrentLinkedDeque<>();

    /** 预检返回后执行的一次性钩子：测试用它在中途翻转页面可达性。 */
    volatile Runnable onStart;

    volatile ZcodeFakeProcess process;
    volatile Supplier<ZcodeFakeProcess> factory;
    volatile IOException launchFailure;
    volatile long delayMs;

    @Override
    public CommandResult inspect() {
      calls.add("inspect");
      pause();
      return CommandResult.ok(inspect, 5);
    }

    @Override
    public CommandResult install() {
      calls.add("install");
      pause();
      return installResult;
    }

    @Override
    public CommandResult start() {
      calls.add("start");
      pause();
      Runnable hook = onStart;
      if (hook != null) hook.run();
      CommandResult queued = startResults.poll();
      return queued == null ? startResult : queued;
    }

    @Override
    public CommandResult stop() {
      calls.add("stop");
      pause();
      return stopResult;
    }

    @Override
    public CommandResult probe() {
      calls.add("probe");
      return probeResult;
    }

    @Override
    public Process launchService() throws IOException {
      calls.add("launch");
      if (launchFailure != null) throw launchFailure;
      Supplier<ZcodeFakeProcess> source = factory;
      if (source != null) return source.get();
      ZcodeFakeProcess created = process;
      if (created == null) throw new IOException("NO_FAKE_PROCESS");
      return created;
    }

    @Override
    public CommandResult checkpoint() {
      calls.add("checkpoint");
      return CommandResult.ok("CHECKPOINT_OK", 5);
    }

    @Override
    public CommandResult releaseCheckpoint() {
      calls.add("release-checkpoint");
      return CommandResult.ok("CHECKPOINT_RELEASED", 5);
    }

    private void pause() {
      if (delayMs <= 0) return;
      try {
        Thread.sleep(delayMs);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  private static final class Http implements ZcodeHealth.Fetch {
    volatile int status = 200;
    volatile int assetStatus = 200;
    volatile boolean down;

    @Override
    public ZcodeHealth.Response get(String url) throws IOException {
      if (down) throw new IOException("connection refused");
      if (url.endsWith("/a.js"))
        return new ZcodeHealth.Response(assetStatus, assetStatus == 200 ? "js" : "");
      if (status != 200) return new ZcodeHealth.Response(status, "error");
      return new ZcodeHealth.Response(200, "<title>ZCode</title><script src=\"/a.js\"></script>");
    }
  }

  private static final class Gate implements ZcodeRuntimeManager.GuestGate {
    volatile String blocker;

    @Override
    public String blocker() {
      return blocker;
    }
  }

  private ZcodeRuntimeManager manager;

  private ZcodeRuntimeManager build(Control control, Http http, Gate gate, long[] backoff) {
    manager =
        new ZcodeRuntimeManager(
            control,
            http,
            gate,
            ZcodeLog.NONE,
            () -> 0L,
            backoff == null ? new long[] {0} : backoff);
    // 真机默认预算按分钟计；测试里收紧，避免失败路径把单测拖成分钟级。
    manager.readyTimeoutMs = 2_000L;
    manager.readyPollMs = 10L;
    return manager;
  }

  private static int count(List<String> calls, String name) {
    int total = 0;
    for (String call : calls) if (call.equals(name)) total++;
    return total;
  }

  private static ZcodeFakeProcess dead() {
    ZcodeFakeProcess gone = new ZcodeFakeProcess().print("SERVER_READY 3030");
    gone.exit(1);
    return gone;
  }

  private static void await(String what, BooleanSupplier condition) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (System.nanoTime() < deadline) {
      if (condition.getAsBoolean()) return;
      try {
        Thread.sleep(10);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return;
      }
    }
    throw new AssertionError("timeout waiting for " + what);
  }

  @After
  public void tearDown() {
    if (manager != null) manager.shutdown();
  }

  // ------------------------------------------------------------------ 启动路径

  @Test
  public void startWalksFromInspectToReady() throws Exception {
    Control control = new Control();
    control.process = new ZcodeFakeProcess().print("SERVER_READY 3030");
    build(control, new Http(), new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.READY, manager.state());
    assertEquals(List.of("inspect", "start", "launch", "probe"), control.calls);
    assertEquals(4242, manager.identity().pid());
    assertEquals(1, manager.diagnostics().guestPortOpen());
    assertEquals(200, manager.diagnostics().appHttpStatus());
    assertEquals("998877", manager.diagnostics().guestStart());
    String described = manager.diagnostics().describe();
    assertTrue(described.contains("start=998877"));
    assertTrue(described.contains("proc["));
  }

  @Test
  public void repeatedStartDuringADeadlineRunsOnce() throws Exception {
    Control control = new Control();
    control.process = new ZcodeFakeProcess().print("SERVER_READY 3030");
    control.delayMs = 200;
    build(control, new Http(), new Gate(), null);
    Future<?> first = manager.start();
    Future<?> second = manager.start();
    assertSame(first, second);
    first.get(10, TimeUnit.SECONDS);
    assertEquals(1, count(control.calls, "start"));
    assertEquals(1, count(control.calls, "launch"));
  }

  @Test
  public void concurrentStopClicksShareOneStop() throws Exception {
    Control control = new Control();
    ZcodeFakeProcess process = new ZcodeFakeProcess();
    control.process = process;
    Http http = new Http();
    build(control, http, new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    control.delayMs = 200;
    control.probeResult = CommandResult.ok("ZCODE_PORT_OPEN 0", 10);
    http.down = true;
    Future<?> first = manager.stop();
    Future<?> second = manager.stop();
    assertSame(first, second);
    first.get(10, TimeUnit.SECONDS);
    // V2：自有进程走 stopOwned，只销毁 Java 持有的确切句柄，不再依赖 Guest stop 命令。
    assertTrue(process.destroyed());
    assertEquals(0, count(control.calls, "stop"));
    assertEquals(ZcodeRuntimeState.STOPPED, manager.state());
  }

  @Test
  public void portOccupiedByAnotherProcessFailsWithoutKilling() throws Exception {
    Control control = new Control();
    control.startResult = CommandResult.failed("SERVER_PORT_OCCUPIED 3030 (HTTP 200)", 24, 10);
    build(control, new Http(), new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("PORT_CONFLICT"));
    assertEquals(0, count(control.calls, "stop"));
    assertEquals(0, count(control.calls, "launch"));
  }

  @Test
  public void existingZcodeInstanceIsReused() throws Exception {
    Control control = new Control();
    control.startResult =
        CommandResult.ok("SERVER_ALREADY_RUNNING_PATCHED 3030\nZCODE_PID 4242", 10);
    build(control, new Http(), new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.READY, manager.state());
    assertEquals(1, count(control.calls, "start"));
    assertEquals(0, count(control.calls, "launch"));
  }

  @Test
  public void unhealthyExistingInstanceDoesNotSpawnASecondOne() throws Exception {
    Control control = new Control();
    control.startResult = CommandResult.failed("SERVER_EXISTING_UNHEALTHY 3030 (HTTP 000)", 23, 10);
    Http http = new Http();
    http.status = 500;
    build(control, http, new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.DEGRADED, manager.state());
    assertEquals(0, count(control.calls, "launch"));
  }

  @Test
  public void installDamagedIsReportedSeparately() throws Exception {
    Control control = new Control();
    control.startResult = CommandResult.failed("NO_ENTRY", 21, 10);
    build(control, new Http(), new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("INSTALL_DAMAGED"));
  }

  @Test
  public void identityMismatchIsDegradedNotReady() throws Exception {
    Control control = new Control();
    // 外部进程必须过完整的 Guest 身份核验；身份不匹配时不能认领，即使页面 HTTP 200。
    control.startResult =
        CommandResult.ok("SERVER_ALREADY_RUNNING_PATCHED 3030\nZCODE_PID 4242", 10);
    control.probeResult =
        CommandResult.ok(PROBE.replace("/root/.zcode-cli/package", "/root/dsh"), 5);
    build(control, new Http(), new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.DEGRADED, manager.state());
    assertTrue(manager.detail().contains("IDENTITY_UNCONFIRMED"));
    assertEquals(0, count(control.calls, "launch"));
  }

  @Test
  public void httpFailureWithLiveProcessIsDegraded() throws Exception {
    Control control = new Control();
    control.process = new ZcodeFakeProcess();
    Http http = new Http();
    http.status = 500;
    build(control, http, new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.DEGRADED, manager.state());
    assertTrue(manager.detail().contains("HEALTH_FAILED"));
    assertTrue(manager.detail().contains("app[http=500"));
  }

  @Test
  public void httpFailureWithoutAnyProcessFails() throws Exception {
    Control control = new Control();
    // V2 用例 C：自有进程身份可信（Guest PID 无法解析），但 Guest 端口未开、App 502 时，
    // 不认成外部端口冲突，而是给出独立的 Guest 健康检查失败原因并进入 DEGRADED。
    control.process = new ZcodeFakeProcess();
    control.probeResult =
        CommandResult.ok("ZCODE_PORT_OPEN 0\nZCODE_PAGE fail\nZCODE_PAGE_REASON HTTP 000", 5);
    Http http = new Http();
    http.status = 502;
    build(control, http, new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.DEGRADED, manager.state());
    assertTrue(manager.detail().contains("HEALTH_FAILED guest"));
    assertTrue(manager.detail().contains("guest[port=0"));
    assertTrue(manager.detail().contains("identity=JAVA_OWNED"));
    assertFalse(manager.detail().contains("PORT_CONFLICT"));
  }

  @Test
  public void guestMaintenanceBlocksBeforeAnyCommand() throws Exception {
    Control control = new Control();
    Gate gate = new Gate();
    gate.blocker = "MAINTENANCE";
    build(control, new Http(), gate, null);
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("GUEST_MAINTENANCE"));
    assertTrue(control.calls.isEmpty());
  }

  @Test
  public void guestCheckFailureBlocksInsteadOfProceeding() throws Exception {
    Control control = new Control();
    Gate gate = new Gate();
    gate.blocker = "CHECK_FAILED";
    build(control, new Http(), gate, null);
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("GUEST_CHECK_FAILED"));
    assertTrue(control.calls.isEmpty());
  }

  @Test
  public void interruptedInstallNeverStartsTheService() throws Exception {
    Control control = new Control();
    control.inspect = "ZCODE_NODE 24.14.0\nZCODE_INSTALL missing\nZCODE_DISK_KB 9000000";
    control.installResult = CommandResult.failed("DOWNLOAD_FAILED", 15, 10);
    build(control, new Http(), new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("INSTALL_FAILED"));
    assertEquals(0, count(control.calls, "start"));
  }

  @Test
  public void installTimeoutIsNotSuccess() throws Exception {
    Control control = new Control();
    control.inspect = "ZCODE_NODE 24.14.0\nZCODE_INSTALL missing\nZCODE_DISK_KB 9000000";
    control.installResult = CommandResult.timedOut("INSTALL_OK", 30_000);
    build(control, new Http(), new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("INSTALL_TIMEOUT"));
    assertEquals(0, count(control.calls, "start"));
  }

  @Test
  public void precheckTimeoutIsNotSuccess() throws Exception {
    Control control = new Control();
    control.startResult = CommandResult.timedOut("SERVER_READY 3030", 120_000);
    build(control, new Http(), new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("START_TIMEOUT"));
    assertEquals(0, count(control.calls, "launch"));
  }

  @Test
  public void oldNodeIsRejected() throws Exception {
    Control control = new Control();
    control.inspect = "ZCODE_NODE 22.11.0\nZCODE_INSTALL ready\nZCODE_DISK_KB 9000000";
    build(control, new Http(), new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("NODE_TOO_OLD"));
    assertEquals(0, count(control.calls, "start"));
  }

  @Test
  public void lowDiskStopsBeforeDownloading() throws Exception {
    Control control = new Control();
    control.inspect = "ZCODE_NODE 24.14.0\nZCODE_INSTALL missing\nZCODE_DISK_KB 1000";
    build(control, new Http(), new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("DISK_LOW"));
    assertEquals(0, count(control.calls, "install"));
  }

  // ------------------------------------------------------------------ 停止路径

  @Test
  public void stopRefusedIsNotReportedAsStopped() throws Exception {
    Control control = new Control();
    // 外部进程：复用一个已确认的 ZCode 实例，本 App 不持有句柄，停止必须走 Guest 身份核验。
    control.startResult =
        CommandResult.ok("SERVER_ALREADY_RUNNING_PATCHED 3030\nZCODE_PID 4242", 10);
    build(control, new Http(), new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    control.stopResult = CommandResult.failed("STOP_REFUSED IDENTITY_CHANGED", 25, 10);
    manager.stop().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("STOP_REFUSED"));
    assertEquals(1, count(control.calls, "stop"));
    assertEquals(0, count(control.calls, "launch"));
  }

  @Test
  public void stopWithPortStillOpenStaysUnconfirmed() throws Exception {
    Control control = new Control();
    control.process = new ZcodeFakeProcess();
    build(control, new Http(), new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    control.stopResult = CommandResult.ok("STOPPED", 10);
    control.probeResult = CommandResult.ok("ZCODE_PORT_OPEN 1", 10);
    manager.stop().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("STOP_UNCONFIRMED"));
  }

  /** 用例 E：自有进程停止后端口仍被别的进程接手，不谎报已完全停止。 */
  @Test
  public void foreignProcessOnPortIsNeverReportedAsStopped() throws Exception {
    Control control = new Control();
    ZcodeFakeProcess process = new ZcodeFakeProcess();
    control.process = process;
    build(control, new Http(), new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    control.probeResult = CommandResult.ok("ZCODE_PORT_OPEN 1", 10);
    manager.stop().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("STOP_UNCONFIRMED"));
    // 自有句柄已销毁，但端口仍开：明确报未确认，且不调用 Guest stop 去杀接手者。
    assertTrue(process.destroyed());
    assertEquals(0, count(control.calls, "stop"));
  }

  @Test
  public void stopKillsNothingWhenIdentityCannotBeConfirmed() throws Exception {
    Control control = new Control();
    // 外部进程身份不明：不持有句柄，Guest stop 拒绝，绝不按端口杀进程。
    control.startResult =
        CommandResult.ok("SERVER_ALREADY_RUNNING_PATCHED 3030\nZCODE_PID 4242", 10);
    build(control, new Http(), new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    control.stopResult = CommandResult.failed("STOP_REFUSED PORT_OCCUPIED_BY_OTHER", 25, 10);
    manager.stop().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("STOP_REFUSED"));
    assertEquals(1, count(control.calls, "stop"));
    assertEquals(0, count(control.calls, "launch"));
  }

  // ------------------------------------------------------------------ 进程生命周期回归

  /** 用例 A：打印过 SERVER_READY 但进程已经退出 —— 绝不能进入 READY。 */
  @Test
  public void readyLineFollowedByImmediateExitIsNotReady() throws Exception {
    Control control = new Control();
    control.factory = ZcodeRuntimeManagerTest::dead;
    List<ZcodeRuntimeState> seen = new CopyOnWriteArrayList<>();
    build(control, new Http(), new Gate(), null);
    manager.addListener((previous, state, detail) -> seen.add(state));
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("PROCESS_EXITED"));
    assertFalse(seen.contains(ZcodeRuntimeState.READY));
  }

  /** 用例 B：输出就绪标记后继续运行 —— 进程存活、身份正确、两侧都通才算 READY。 */
  @Test
  public void serverThatKeepsRunningBecomesReady() throws Exception {
    Control control = new Control();
    ZcodeFakeProcess running =
        new ZcodeFakeProcess().print("SERVER_READY 3030").print("listening on 3030");
    control.process = running;
    build(control, new Http(), new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.READY, manager.state());
    assertTrue(running.isAlive());
    assertNotNull(manager.diagnostics());
  }

  /** 用例 C：Guest 侧通过但 App 侧失败 —— 必须同时报告两层，不得误报 READY。 */
  @Test
  public void guestHealthyButAppFailingIsDegradedWithBothSides() throws Exception {
    Control control = new Control();
    control.process = new ZcodeFakeProcess();
    Http http = new Http();
    http.status = 500;
    build(control, http, new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.DEGRADED, manager.state());
    String detail = manager.detail();
    assertTrue(detail.contains("guest[port=1"));
    assertTrue(detail.contains("app[http=500"));
    assertEquals(1, manager.diagnostics().guestPortOpen());
    assertEquals(500, manager.diagnostics().appHttpStatus());
  }

  /** 用例 D：READY 之后 Node 被杀 —— 收到退出事件、进入恢复、重启次数有上界。 */
  @Test
  public void processExitAfterReadyTriggersBoundedRecovery() throws Exception {
    Control control = new Control();
    ZcodeFakeProcess first = new ZcodeFakeProcess().print("SERVER_READY 3030");
    control.process = first;
    Http http = new Http();
    build(control, http, new Gate(), new long[] {0, 0, 0});
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.READY, manager.state());

    control.probeResult = CommandResult.ok("ZCODE_PORT_OPEN 0", 10);
    control.factory = ZcodeRuntimeManagerTest::dead;
    http.down = true;
    first.exit(1);
    await("exit handled", () -> manager.state() == ZcodeRuntimeState.FAILED);
    for (int attempt = 0; attempt < ZcodeRuntimeManager.MAX_RECOVERY_ATTEMPTS + 1; attempt++) {
      if (manager.detail().contains("AUTO_RECOVERY_EXHAUSTED")) break;
      manager.recover("page").get(10, TimeUnit.SECONDS);
      await("recovery settles", () -> !manager.state().isBusy());
    }
    assertTrue(manager.detail().contains("AUTO_RECOVERY_EXHAUSTED"));
    int launches = count(control.calls, "launch");
    assertTrue("launches=" + launches, launches <= ZcodeRuntimeManager.MAX_RECOVERY_ATTEMPTS + 2);
  }

  /** 进程启动失败（proot 起不来）必须给出独立失败码，而不是"健康检查失败"。 */
  @Test
  public void launchFailureIsReportedAsProcessStartFailure() throws Exception {
    Control control = new Control();
    control.launchFailure = new IOException("proot exited before exec");
    build(control, new Http(), new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("PROCESS_START_FAILED"));
  }

  /** 进程活着、身份正确，但页面在预算内没有任何响应：DEGRADED 且写明超时预算。 */
  @Test
  public void pageThatNeverComesUpIsDegradedWithTimeout() throws Exception {
    Control control = new Control();
    control.process = new ZcodeFakeProcess().print("starting");
    Http http = new Http();
    http.down = true;
    build(control, http, new Gate(), null);
    manager.readyTimeoutMs = 200L;
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.DEGRADED, manager.state());
    assertTrue(manager.detail().contains("HEALTH_FAILED app"));
    assertTrue(manager.detail().contains("timeout=200ms"));
  }

  /** 进程活着但 Guest 侧连端口都没开：明确 HEALTH_TIMEOUT，而不是泛化的健康失败。 */
  @Test
  public void noResponseAtAllIsReportedAsHealthTimeout() throws Exception {
    Control control = new Control();
    control.process = new ZcodeFakeProcess().print("starting");
    control.probeResult = CommandResult.ok("ZCODE_PORT_OPEN 0", 5);
    Http http = new Http();
    http.down = true;
    build(control, http, new Gate(), null);
    manager.readyTimeoutMs = 150L;
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("HEALTH_TIMEOUT"));
  }

  // ------------------------------------------------------------------ 恢复与修复

  @Test
  public void recoveryStopsAfterTheBudget() throws Exception {
    Control control = new Control();
    control.process = new ZcodeFakeProcess();
    Http http = new Http();
    http.status = 500;
    build(control, http, new Gate(), new long[] {0, 0, 0});
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.DEGRADED, manager.state());

    control.probeResult = CommandResult.ok("ZCODE_PORT_OPEN 0", 10);
    control.factory = ZcodeRuntimeManagerTest::dead;
    http.down = true;
    for (int attempt = 0; attempt < ZcodeRuntimeManager.MAX_RECOVERY_ATTEMPTS; attempt++) {
      manager.recover("page").get(10, TimeUnit.SECONDS);
      await("recovery settles " + attempt, () -> !manager.state().isBusy());
    }
    int startsAfterRecovery = count(control.calls, "start");
    assertTrue(startsAfterRecovery >= 2);
    for (int attempt = 0;
        attempt < ZcodeRuntimeManager.MAX_RECOVERY_ATTEMPTS + 1
            && !manager.detail().contains("AUTO_RECOVERY_EXHAUSTED");
        attempt++) {
      manager.recover("page").get(10, TimeUnit.SECONDS);
      await("recovery settles", () -> !manager.state().isBusy());
    }
    assertTrue(manager.detail().contains("AUTO_RECOVERY_EXHAUSTED"));
    assertEquals(startsAfterRecovery, count(control.calls, "start"));
  }

  @Test
  public void userStopDisablesAutomaticRecovery() throws Exception {
    Control control = new Control();
    control.process = new ZcodeFakeProcess();
    Http http = new Http();
    build(control, http, new Gate(), new long[] {0});
    manager.start().get(10, TimeUnit.SECONDS);
    control.stopResult = CommandResult.ok("STOPPED", 10);
    control.probeResult = CommandResult.ok("ZCODE_PORT_OPEN 0", 10);
    http.down = true;
    manager.stop().get(10, TimeUnit.SECONDS);
    int starts = count(control.calls, "start");
    manager.recover("page").get(10, TimeUnit.SECONDS);
    assertEquals(starts, count(control.calls, "start"));
    assertTrue(manager.isUserStopped());
  }

  @Test
  public void pageOnlyFailureDoesNotRestartTheBackend() throws Exception {
    Control control = new Control();
    control.process = new ZcodeFakeProcess();
    build(control, new Http(), new Gate(), new long[] {0});
    manager.start().get(10, TimeUnit.SECONDS);
    int starts = count(control.calls, "start");
    int stops = count(control.calls, "stop");
    manager.recover("renderer").get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.READY, manager.state());
    assertEquals(starts, count(control.calls, "start"));
    assertEquals(stops, count(control.calls, "stop"));
  }

  @Test
  public void refreshMarksDegradedWhenBackendDisappears() throws Exception {
    Control control = new Control();
    control.process = new ZcodeFakeProcess();
    Http http = new Http();
    build(control, http, new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    http.down = true;
    manager.refresh().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.DEGRADED, manager.state());
    assertEquals(1, count(control.calls, "start"));
  }

  /** 修复：停止无法确认时绝不重装，也不动现有安装。 */
  @Test
  public void repairRefusesToReinstallWhenStopIsUnconfirmed() throws Exception {
    Control control = new Control();
    control.process = new ZcodeFakeProcess();
    build(control, new Http(), new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    control.stopResult = CommandResult.failed("STOP_REFUSED PORT_OCCUPIED_BY_OTHER", 25, 10);
    manager.repair().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("REPAIR_STOP_UNCONFIRMED"));
    assertEquals(0, count(control.calls, "install"));
    assertEquals(0, count(control.calls, "checkpoint"));
  }

  /** 修复：停止已确认后先重启；重启不成就保留回退副本重装，验收通过前不释放。 */
  @Test
  public void repairRestartsBeforeReinstalling() throws Exception {
    Control control = new Control();
    control.process = new ZcodeFakeProcess();
    Http http = new Http();
    build(control, http, new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    control.stopResult = CommandResult.ok("STOPPED", 10);
    control.probeResult = CommandResult.ok("ZCODE_PORT_OPEN 0", 10);
    http.down = true;
    // 之后每次拉起的进程都会立刻退出：重启不可能成功，必然走到重装。
    control.factory = ZcodeRuntimeManagerTest::dead;
    manager.repair().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(count(control.calls, "checkpoint") >= 1);
    assertTrue(count(control.calls, "install") >= 1);
    assertEquals(0, count(control.calls, "release-checkpoint"));
    int checkpointAt = control.calls.indexOf("checkpoint");
    int installAt = control.calls.indexOf("install");
    assertTrue("checkpoint before install", checkpointAt >= 0 && checkpointAt < installAt);
  }

  @Test
  public void repairSkipsReinstallForPortConflict() throws Exception {
    Control control = new Control();
    control.process = new ZcodeFakeProcess();
    Http http = new Http();
    build(control, http, new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    control.stopResult = CommandResult.ok("STOPPED", 10);
    control.probeResult = CommandResult.ok("ZCODE_PORT_OPEN 0", 10);
    http.down = true;
    control.startResult = CommandResult.failed("SERVER_PORT_OCCUPIED 3030", 24, 10);
    manager.repair().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("PORT_CONFLICT"));
    assertEquals(0, count(control.calls, "install"));
  }

  // ------------------------------------------------------------------ V2：进程身份识别与重试

  /** Guest 侧页面全健康，但 PID 无法解析（probe 没有身份行）。 */
  private static final String PROBE_NO_PID =
      "ZCODE_PORT_OPEN 1\n"
          + "ZCODE_PAGE ok\n"
          + "ZCODE_HTTP 200\n"
          + "ZCODE_RECORD_PRESENT 0\n"
          + "ZCODE_IDENTITY_STATUS NO_PROCESS_MATCH\n"
          + "ZCODE_HOST_ALIAS_DISK patched\n"
          + "ZCODE_HOST_ALIAS_PROCESS loaded\n";

  /** 用例 A：自有进程存活、Guest PID 不可用、页面全部健康 → READY，且身份标记为 Java 管理。 */
  @Test
  public void ownedProcessWithNoGuestPidBecomesReady() throws Exception {
    Control control = new Control();
    ZcodeFakeProcess process = new ZcodeFakeProcess().print("SERVER_READY 3030");
    control.process = process;
    control.probeResult = CommandResult.ok(PROBE_NO_PID, 5);
    build(control, new Http(), new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);

    assertEquals(ZcodeRuntimeState.READY, manager.state());
    assertEquals(1, count(control.calls, "launch"));
    assertTrue(process.isAlive());
    // 不报身份不明，保留 Guest PID 无法确认的诊断事实，标记所有权来自 Java 句柄。
    assertFalse(manager.detail().contains("IDENTITY_UNCONFIRMED"));
    String described = manager.diagnostics().describe();
    assertTrue(described.contains("identity=JAVA_OWNED"));
    assertTrue(described.contains("pid=0"));
    assertEquals(
        ZcodeRuntimeManager.Diagnostics.JAVA_OWNED, manager.diagnostics().identitySource());
    // 身份快照只记录 Guest 核验通过的进程；自有凭证下 identity 为 null 但状态仍 READY。
    assertEquals(null, manager.identity());
  }

  /** 用例 B：自有进程存活时用户点重试 → 只复核当前实例，不启动第二个 Node。 */
  @Test
  public void retryWithOwnedProcessOnlyRechecks() throws Exception {
    Control control = new Control();
    control.process = new ZcodeFakeProcess().print("SERVER_READY 3030");
    control.probeResult = CommandResult.ok(PROBE_NO_PID, 5);
    build(control, new Http(), new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.READY, manager.state());

    int startsBefore = count(control.calls, "start");
    int launchesBefore = count(control.calls, "launch");
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.READY, manager.state());

    assertEquals(startsBefore, count(control.calls, "start"));
    assertEquals(launchesBefore, count(control.calls, "launch"));
    assertEquals(1, count(control.calls, "launch"));
    assertTrue(manager.diagnostics().describe().contains("identity=JAVA_OWNED"));
  }

  /** 用例 C：自有进程存活但 Guest 端口暂时不可访问 → 不判外部冲突、不重复启动、给出独立的 Guest 失败原因。 */
  @Test
  public void ownedProcessWithGuestPortDownIsNotPortConflict() throws Exception {
    Control control = new Control();
    control.process = new ZcodeFakeProcess().print("SERVER_READY 3030");
    control.probeResult =
        CommandResult.ok(
            "ZCODE_PORT_OPEN 0\nZCODE_PAGE fail\nZCODE_PAGE_REASON HTTP 000\n"
                + "ZCODE_RECORD_PRESENT 0\nZCODE_IDENTITY_STATUS NO_PROCESS_MATCH",
            5);
    Http http = new Http(); // App 侧仍健康（status 200）
    build(control, http, new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);

    assertEquals(ZcodeRuntimeState.DEGRADED, manager.state());
    assertFalse(manager.detail().contains("PORT_CONFLICT"));
    assertTrue(manager.detail().contains("HEALTH_FAILED guest"));
    assertEquals(1, count(control.calls, "launch"));
    assertEquals(0, count(control.calls, "stop"));
  }

  /** 用例 D：外部进程占用 3030 → PORT_CONFLICT，不复用、不启动、不杀外部进程。 */
  @Test
  public void externalProcessOnPortIsPortConflict() throws Exception {
    Control control = new Control();
    control.startResult =
        CommandResult.failed(
            "SERVER_PORT_OCCUPIED 3030 (unknown)\n端口已监听但不属于可确认的 ZCode 进程，拒绝重复启动", 24, 10);
    build(control, new Http(), new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);

    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("PORT_CONFLICT"));
    assertEquals(0, count(control.calls, "launch"));
    assertEquals(0, count(control.calls, "stop"));
    assertEquals(null, manager.identity());
  }

  /** 用例 E：自有服务停止 → 只销毁自有 Process 句柄，确认退出，端口关闭后 STOPPED。 */
  @Test
  public void ownedProcessStopTerminatesOnlyOwnedHandle() throws Exception {
    Control control = new Control();
    ZcodeFakeProcess process = new ZcodeFakeProcess().print("SERVER_READY 3030");
    control.process = process;
    Http http = new Http();
    build(control, http, new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.READY, manager.state());

    // 进程被销毁后端口关闭、页面不可达。
    control.probeResult = CommandResult.ok("ZCODE_PORT_OPEN 0", 10);
    http.down = true;
    manager.stop().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.STOPPED, manager.state());
    assertTrue(process.destroyed());
    assertFalse(process.isAlive());
    // 自有停止不调用 Guest stop 脚本，不按端口/PID 杀别的进程。
    assertEquals(0, count(control.calls, "stop"));
  }

  /** 用例 F：Proroot 配置不影响 ZCode —— ZCode 固定强制 PRoot，与全局设置无关。 */
  @Test
  public void zcodeUsesForcedProotRegardlessOfGlobalSetting() {
    assertTrue(ZcodeGuestControl.ZCODE_FORCE_PROOT);
    // forceProot 是常量，不读取也不写回任何全局运行模式。
    // 若改为跟随 settings.proroot，这里会失败。
  }

  /** 用例 G：自有进程退出后迟到事件 —— 旧代次退出不能让新代次进入 FAILED，也不触发第二次恢复。 */
  @Test
  public void lateExitFromOldGenerationDoesNotFailNewGeneration() throws Exception {
    Control control = new Control();
    ZcodeFakeProcess first = new ZcodeFakeProcess().print("SERVER_READY 3030");
    control.process = first;
    build(control, new Http(), new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.READY, manager.state());

    // 第一代已起（代次 1），此时送达一个更早代次（gen=0）的"迟到"非预期退出事件。
    // 代次守卫必须丢弃它：不把当前 READY 实例判死，也不触发任何额外启动/恢复。
    ZcodeProcessOwner.Exit staleExit = new ZcodeProcessOwner.Exit(0, 9, 100L, false, null);
    int startsBefore = count(control.calls, "start");
    manager.handleServiceExitForTest(staleExit);
    assertEquals(ZcodeRuntimeState.READY, manager.state());
    assertEquals(startsBefore, count(control.calls, "start"));
    assertTrue(first.isAlive());

    // 同代次的预期退出同样不影响：停止流程标记 expected 后，回调应被当作正常退出忽略。
    ZcodeProcessOwner.Exit expected = new ZcodeProcessOwner.Exit(1, 143, 50L, true, null);
    manager.handleServiceExitForTest(expected);
    assertEquals(ZcodeRuntimeState.READY, manager.state());
    assertEquals(startsBefore, count(control.calls, "start"));
  }

  // ------------------------------------------------------------------ 补丁代际（P0-1~P0-4）

  /**
   * 用例 F-1：磁盘补丁缺失时，身份与页面都健康的自有进程也不能进入 READY。
   *
   * <p>旧实现只看 PROCESS_OK + HTTP 200 就复用，于是 APK 更新后继续跑没加载补丁的旧 Node。
   */
  @Test
  public void missingHostAliasNeverBecomesReady() throws Exception {
    Control control = new Control();
    control.process = new ZcodeFakeProcess().print("SERVER_READY 3030");
    control.inspect =
        "ZCODE_NODE 24.14.0\nZCODE_INSTALL ready\nZCODE_DISK_KB 9999999\n"
            + "ZCODE_HOST_ALIAS_DISK missing\nZCODE_HOST_ALIAS_PROCESS unknown";
    control.probeResult =
        CommandResult.ok(
            PROBE
                .replace("ZCODE_HOST_ALIAS_DISK patched", "ZCODE_HOST_ALIAS_DISK missing")
                .replace("ZCODE_HOST_ALIAS_PROCESS loaded", "ZCODE_HOST_ALIAS_PROCESS unknown"),
            10);
    build(control, new Http(), new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("HOST_ALIAS_NOT_LOADED"));
    assertTrue(manager.detail().contains("alias_disk=missing"));
  }

  /**
   * 用例 F-2：locallyOwned() 不能绕过补丁检查。
   *
   * <p>自有进程仍然活着、页面也正常，但磁盘补丁代际与运行进程对不上（stale）：必须安全停止旧
   * 进程后重建，而不是 verifyServing 直接复用。
   */
  @Test
  public void staleAliasOnOwnedProcessForcesRestart() throws Exception {
    Control control = new Control();
    control.process = new ZcodeFakeProcess().print("SERVER_READY 3030");
    Http http = new Http();
    build(control, http, new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.READY, manager.state());
    int launchesBefore = count(control.calls, "launch");

    // 磁盘已打补丁，但当前进程的启动代次早于补丁：进程侧只能是 stale。
    control.inspect =
        "ZCODE_NODE 24.14.0\nZCODE_INSTALL ready\nZCODE_DISK_KB 9999999\n"
            + "ZCODE_HOST_ALIAS_DISK patched\nZCODE_HOST_ALIAS_PROCESS stale";
    control.probeResult = CommandResult.ok("ZCODE_PORT_OPEN 0", 10);
    http.down = true; // 停止复核：端口已关、页面不可达
    // 旧进程被安全停止后，重启必须拉起一个全新的进程句柄。
    control.process = new ZcodeFakeProcess().print("SERVER_READY 3030");
    control.onStart =
        () -> {
          http.down = false;
          control.probeResult = CommandResult.ok(PROBE, 10);
        };
    manager.start().get(10, TimeUnit.SECONDS);

    assertEquals(launchesBefore + 1, count(control.calls, "launch"));
    assertEquals(ZcodeRuntimeState.READY, manager.state());
  }

  /** 用例 F-3：旧协议只回 SERVER_ALREADY_RUNNING，同样不能当成"已复用"。 */
  @Test
  public void legacyAlreadyRunningTokenCannotBypassPatchCheck() throws Exception {
    Control control = new Control();
    control.startResult = CommandResult.ok("SERVER_ALREADY_RUNNING 3030\nZCODE_PID 4242", 10);
    control.stopResult = CommandResult.ok("STOPPED", 10);
    control.probeResult = CommandResult.ok("ZCODE_PORT_OPEN 0", 10);
    Http http = new Http();
    http.down = true;
    build(control, http, new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("SERVER_RESTART_UNCONFIRMED"));
    assertEquals(0, count(control.calls, "launch"));
  }

  /** 用例 A/B：脚本明确要求重启时，Java 必须先停再走新进程路径，不能直接复用。 */
  @Test
  public void scriptRestartRequestRestartsThenLaunchesOneNewService() throws Exception {
    Control control = new Control();
    control.startResults.add(
        CommandResult.failed(
            "SERVER_REQUIRES_RESTART 3030 alias_disk=missing alias_process=unknown\n"
                + "HOST_ALIAS_MISSING",
            29,
            10));
    control.startResults.add(CommandResult.ok(IDLE, 10));
    control.stopResult = CommandResult.ok("STOPPED", 10);
    control.probeResult = CommandResult.ok("ZCODE_PORT_OPEN 0", 10);
    ZcodeFakeProcess fresh = new ZcodeFakeProcess().print("SERVER_READY 3030");
    control.process = fresh;
    Http http = new Http();
    http.down = true;
    int[] seen = {0};
    control.onStart =
        () -> {
          seen[0]++;
          if (seen[0] >= 2) {
            http.down = false;
            control.probeResult = CommandResult.ok(PROBE, 10);
          }
        };
    build(control, http, new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);

    assertEquals(1, count(control.calls, "stop"));
    assertEquals(1, count(control.calls, "launch"));
    assertEquals(ZcodeRuntimeState.READY, manager.state());
    assertTrue(fresh.isAlive());
  }

  /** 用例 E：停止无法确认时，绝不拉起第二个 Node，也不伪造成功。 */
  @Test
  public void restartRequiredStopFailureNeverLaunchesSecondService() throws Exception {
    Control control = new Control();
    control.startResults.add(CommandResult.failed("SERVER_REQUIRES_RESTART 3030", 29, 10));
    control.stopResult = CommandResult.failed("STOP_REFUSED IDENTITY_CHANGED", 25, 10);
    control.probeResult = CommandResult.ok("ZCODE_PORT_OPEN 1", 10);
    Http http = new Http();
    build(control, http, new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);

    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("RESTART_STOP_UNCONFIRMED"));
    assertEquals(0, count(control.calls, "launch"));
  }

  /** 用例 C：补丁已加载且代次有效 —— 正常复用，不产生无意义重启。 */
  @Test
  public void patchedInstanceWithLoadedGenerationIsReusedWithoutRestart() throws Exception {
    Control control = new Control();
    control.startResult = CommandResult.ok("SERVER_ALREADY_RUNNING_PATCHED 3030", 10);
    build(control, new Http(), new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.READY, manager.state());
    assertEquals(0, count(control.calls, "launch"));
    assertEquals(0, count(control.calls, "stop"));
    assertEquals("patched", manager.diagnostics().hostAliasDisk());
    assertEquals("loaded", manager.diagnostics().hostAliasProcess());
  }

  /** 刷新不能把"补丁代次未知"的服务拉回 READY。 */
  @Test
  public void refreshKeepsDegradedWhenAliasGenerationIsUnknown() throws Exception {
    Control control = new Control();
    control.process = new ZcodeFakeProcess();
    Http http = new Http();
    build(control, http, new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.READY, manager.state());

    control.probeResult = CommandResult.ok("ZCODE_PORT_OPEN 1\nZCODE_PAGE ok", 10);
    manager.refresh().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.DEGRADED, manager.state());
    assertTrue(manager.detail().contains("HOST_ALIAS_NOT_LOADED"));
  }

  // ------------------------------------------------------------------ 工具

  @Test
  public void helperParsersBoundTheirInput() {
    assertTrue(ZcodeRuntimeManager.nodeAtLeast("24.14.0", 24, 14));
    assertTrue(ZcodeRuntimeManager.nodeAtLeast("v25.0.0", 24, 14));
    assertFalse(ZcodeRuntimeManager.nodeAtLeast("24.13.9", 24, 14));
    assertFalse(ZcodeRuntimeManager.nodeAtLeast("22.99.0", 24, 14));
    assertFalse(ZcodeRuntimeManager.nodeAtLeast("", 24, 14));
    assertEquals(
        "3020",
        ZcodeRuntimeManager.token("ZCODE_PORT_OPEN 1\nZCODE_DISK_KB 3020", "ZCODE_DISK_KB"));
    assertEquals("", ZcodeRuntimeManager.token("ZCODE_DISK_KB_EXTRA 1", "ZCODE_DISK_KB"));
    assertTrue(ZcodeRuntimeManager.tail("a\nb\nc\nd\ne").contains("e"));
  }

  @Test
  public void timedOutResultIsNeverSuccess() {
    assertFalse(ZcodeControl.CommandResult.timedOut("INSTALL_OK", 10).completed());
    assertFalse(ZcodeControl.CommandResult.failed("x", 3, 10).completed());
    assertTrue(ZcodeControl.CommandResult.ok("x", 10).completed());
  }
}
