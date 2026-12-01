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
          + "ZCODE_ARG 3030\n";

  private static final String IDLE = "SERVER_IDLE 3030";

  // ------------------------------------------------------------------ 夹具

  private static final class Control implements ZcodeControl {
    final List<String> calls = new CopyOnWriteArrayList<>();
    volatile String inspect = "ZCODE_NODE 24.14.0\nZCODE_INSTALL ready\nZCODE_DISK_KB 9999999";
    volatile CommandResult installResult = CommandResult.ok("INSTALL_OK 3.17.1", 10);
    volatile CommandResult startResult = CommandResult.ok(IDLE, 10);
    volatile CommandResult stopResult = CommandResult.ok("STOPPED", 10);
    volatile CommandResult probeResult = CommandResult.ok(PROBE, 10);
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
      return startResult;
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
    control.process = new ZcodeFakeProcess();
    Http http = new Http();
    build(control, http, new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    control.delayMs = 200;
    control.stopResult = CommandResult.ok("STOPPED", 10);
    control.probeResult = CommandResult.ok("ZCODE_PORT_OPEN 0", 10);
    http.down = true;
    Future<?> first = manager.stop();
    Future<?> second = manager.stop();
    assertSame(first, second);
    first.get(10, TimeUnit.SECONDS);
    assertEquals(1, count(control.calls, "stop"));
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
    control.startResult = CommandResult.ok("SERVER_ALREADY_RUNNING 3030\nZCODE_PID 4242", 10);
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
    control.process = new ZcodeFakeProcess();
    control.probeResult =
        CommandResult.ok(PROBE.replace("/root/.zcode-cli/package", "/root/dsh"), 5);
    build(control, new Http(), new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.DEGRADED, manager.state());
    assertTrue(manager.detail().contains("IDENTITY_UNCONFIRMED"));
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
    control.process = new ZcodeFakeProcess();
    control.probeResult =
        CommandResult.ok("ZCODE_PORT_OPEN 0\nZCODE_PAGE fail\nZCODE_PAGE_REASON HTTP 000", 5);
    Http http = new Http();
    http.status = 502;
    build(control, http, new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("HEALTH_FAILED"));
    assertTrue(manager.detail().contains("guest[port=0"));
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
    control.process = new ZcodeFakeProcess();
    build(control, new Http(), new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    control.stopResult = CommandResult.failed("STOP_REFUSED IDENTITY_CHANGED", 25, 10);
    manager.stop().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("STOP_REFUSED"));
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

  /** 用例 E：停止时端口已被别的进程接手，不谎报已完全停止。 */
  @Test
  public void foreignProcessOnPortIsNeverReportedAsStopped() throws Exception {
    Control control = new Control();
    control.process = new ZcodeFakeProcess();
    build(control, new Http(), new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    control.stopResult = CommandResult.ok("STOPPED", 10);
    control.probeResult = CommandResult.ok("ZCODE_PORT_OPEN 1", 10);
    manager.stop().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("STOP_UNCONFIRMED"));
    assertEquals(1, count(control.calls, "stop"));
  }

  @Test
  public void stopKillsNothingWhenIdentityCannotBeConfirmed() throws Exception {
    Control control = new Control();
    control.process = new ZcodeFakeProcess();
    build(control, new Http(), new Gate(), null);
    manager.start().get(10, TimeUnit.SECONDS);
    control.stopResult = CommandResult.failed("STOP_REFUSED PORT_OCCUPIED_BY_OTHER", 25, 10);
    manager.stop().get(10, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("STOP_REFUSED"));
    assertEquals(1, count(control.calls, "launch"));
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
