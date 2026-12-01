package com.deepseekharness.app.zcode;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Test;

/** 运行时管理器：单飞、身份、端口冲突、健康检查、恢复预算与停止安全。 */
public final class ZcodeRuntimeManagerTest {

  private static final String PROBE =
      "ZCODE_PORT 3030\n"
          + "ZCODE_PORT_OPEN 1\n"
          + "ZCODE_PID 4242\n"
          + "ZCODE_START 998877\n"
          + "ZCODE_CWD /root/.zcode-cli/package\n"
          + "ZCODE_ARG node\n"
          + "ZCODE_ARG bin/zcode.mjs\n"
          + "ZCODE_ARG --web\n"
          + "ZCODE_ARG --port\n"
          + "ZCODE_ARG 3030\n";

  private static final class Control implements ZcodeControl {
    final List<String> calls = new CopyOnWriteArrayList<>();
    volatile String inspect = "ZCODE_NODE 24.14.0\nZCODE_INSTALL ready\nZCODE_DISK_KB 9999999";
    volatile String install = "INSTALL_OK 3.17.1";
    volatile String start = "SERVER_READY 3030\nZCODE_PID 4242";
    volatile String stop = "STOPPED";
    volatile String probe = PROBE;
    volatile long delayMs;

    @Override
    public String inspect() {
      calls.add("inspect");
      pause();
      return inspect;
    }

    @Override
    public String install() {
      calls.add("install");
      pause();
      return install;
    }

    @Override
    public String start() {
      calls.add("start");
      pause();
      return start;
    }

    @Override
    public String stop() {
      calls.add("stop");
      pause();
      return stop;
    }

    @Override
    public String probe() {
      calls.add("probe");
      return probe;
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
    return manager;
  }

  private static int count(List<String> calls, String name) {
    int total = 0;
    for (String call : calls) if (call.equals(name)) total++;
    return total;
  }

  @After
  public void tearDown() {
    if (manager != null) manager.shutdown();
  }

  @Test
  public void startWalksFromInspectToReady() throws Exception {
    Control control = new Control();
    build(control, new Http(), new Gate(), null);
    manager.start().get(5, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.READY, manager.state());
    assertEquals(List.of("inspect", "start", "probe"), control.calls);
    assertEquals(4242, manager.identity().pid());
  }

  @Test
  public void repeatedStartDuringADeadlineRunsOnce() throws Exception {
    Control control = new Control();
    control.delayMs = 200;
    build(control, new Http(), new Gate(), null);
    Future<?> first = manager.start();
    Future<?> second = manager.start();
    assertSame(first, second);
    first.get(5, TimeUnit.SECONDS);
    assertEquals(1, count(control.calls, "start"));
  }

  @Test
  public void concurrentStopClicksShareOneStop() throws Exception {
    Control control = new Control();
    Http http = new Http();
    build(control, http, new Gate(), null);
    manager.start().get(5, TimeUnit.SECONDS);
    control.delayMs = 200;
    control.stop = "STOPPED";
    control.probe = "ZCODE_PORT_OPEN 0";
    http.down = true;
    Future<?> first = manager.stop();
    Future<?> second = manager.stop();
    assertSame(first, second);
    first.get(5, TimeUnit.SECONDS);
    assertEquals(1, count(control.calls, "stop"));
    assertEquals(ZcodeRuntimeState.STOPPED, manager.state());
  }

  @Test
  public void portOccupiedByAnotherProcessFailsWithoutKilling() throws Exception {
    Control control = new Control();
    control.start = "SERVER_PORT_OCCUPIED 3030 (HTTP 200)";
    build(control, new Http(), new Gate(), null);
    manager.start().get(5, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("PORT_CONFLICT"));
    assertEquals(0, count(control.calls, "stop"));
  }

  @Test
  public void existingZcodeInstanceIsReused() throws Exception {
    Control control = new Control();
    control.start = "SERVER_ALREADY_RUNNING 3030\nZCODE_PID 4242";
    build(control, new Http(), new Gate(), null);
    manager.start().get(5, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.READY, manager.state());
    assertEquals(1, count(control.calls, "start"));
  }

  @Test
  public void unhealthyExistingInstanceDoesNotSpawnASecondOne() throws Exception {
    Control control = new Control();
    control.start = "SERVER_EXISTING_UNHEALTHY 3030 (HTTP 000)";
    Http http = new Http();
    http.status = 500;
    build(control, http, new Gate(), null);
    manager.start().get(5, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.DEGRADED, manager.state());
  }

  @Test
  public void identityMismatchIsDegradedNotReady() throws Exception {
    Control control = new Control();
    control.probe = PROBE.replace("/root/.zcode-cli/package", "/root/dsh/workspace");
    build(control, new Http(), new Gate(), null);
    manager.start().get(5, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.DEGRADED, manager.state());
    assertTrue(manager.detail().contains("IDENTITY_UNCONFIRMED"));
  }

  @Test
  public void httpFailureWithLiveProcessIsDegraded() throws Exception {
    Control control = new Control();
    Http http = new Http();
    http.status = 500;
    build(control, http, new Gate(), null);
    manager.start().get(5, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.DEGRADED, manager.state());
    assertTrue(manager.detail().contains("HEALTH_FAILED"));
  }

  @Test
  public void httpFailureWithoutAnyProcessFails() throws Exception {
    Control control = new Control();
    control.probe = "ZCODE_PORT_OPEN 0";
    Http http = new Http();
    http.status = 502;
    build(control, http, new Gate(), null);
    manager.start().get(5, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("HEALTH_FAILED"));
  }

  @Test
  public void guestMaintenanceBlocksBeforeAnyCommand() throws Exception {
    Control control = new Control();
    Gate gate = new Gate();
    gate.blocker = "MAINTENANCE";
    build(control, new Http(), gate, null);
    manager.start().get(5, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("GUEST_MAINTENANCE"));
    assertTrue(control.calls.isEmpty());
  }

  @Test
  public void interruptedInstallNeverStartsTheService() throws Exception {
    Control control = new Control();
    control.inspect = "ZCODE_NODE 24.14.0\nZCODE_INSTALL missing\nZCODE_DISK_KB 9000000";
    control.install = "DOWNLOAD_FAILED";
    build(control, new Http(), new Gate(), null);
    manager.start().get(5, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("INSTALL_FAILED"));
    assertEquals(0, count(control.calls, "start"));
  }

  @Test
  public void oldNodeIsRejected() throws Exception {
    Control control = new Control();
    control.inspect = "ZCODE_NODE 22.11.0\nZCODE_INSTALL ready\nZCODE_DISK_KB 9000000";
    build(control, new Http(), new Gate(), null);
    manager.start().get(5, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("NODE_TOO_OLD"));
    assertEquals(0, count(control.calls, "start"));
  }

  @Test
  public void lowDiskStopsBeforeDownloading() throws Exception {
    Control control = new Control();
    control.inspect = "ZCODE_NODE 24.14.0\nZCODE_INSTALL missing\nZCODE_DISK_KB 1000";
    build(control, new Http(), new Gate(), null);
    manager.start().get(5, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("DISK_LOW"));
    assertEquals(0, count(control.calls, "install"));
  }

  @Test
  public void stopRefusedIsNotReportedAsStopped() throws Exception {
    Control control = new Control();
    build(control, new Http(), new Gate(), null);
    manager.start().get(5, TimeUnit.SECONDS);
    control.stop = "STOP_REFUSED IDENTITY_CHANGED";
    manager.stop().get(5, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("STOP_REFUSED"));
  }

  @Test
  public void stopWithPortStillOpenStaysUnconfirmed() throws Exception {
    Control control = new Control();
    build(control, new Http(), new Gate(), null);
    manager.start().get(5, TimeUnit.SECONDS);
    control.stop = "STOPPED";
    control.probe = "ZCODE_PORT_OPEN 1";
    manager.stop().get(5, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    assertTrue(manager.detail().contains("STOP_UNCONFIRMED"));
  }

  @Test
  public void recoveryStopsAfterTheBudget() throws Exception {
    Control control = new Control();
    control.start = "SERVER_PORT_OCCUPIED 3030";
    Http http = new Http();
    http.status = 500;
    build(control, http, new Gate(), new long[] {0, 0, 0});
    manager.start().get(5, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.FAILED, manager.state());
    for (int attempt = 0; attempt < ZcodeRuntimeManager.MAX_RECOVERY_ATTEMPTS; attempt++) {
      manager.recover("page").get(5, TimeUnit.SECONDS);
    }
    int startsAfterRecovery = count(control.calls, "start");
    assertTrue(startsAfterRecovery >= 2);
    manager.recover("page").get(5, TimeUnit.SECONDS);
    assertTrue(manager.detail().contains("AUTO_RECOVERY_EXHAUSTED"));
    assertEquals(startsAfterRecovery, count(control.calls, "start"));
  }

  @Test
  public void userStopDisablesAutomaticRecovery() throws Exception {
    Control control = new Control();
    build(control, new Http(), new Gate(), new long[] {0});
    manager.start().get(5, TimeUnit.SECONDS);
    manager.stop().get(5, TimeUnit.SECONDS);
    int starts = count(control.calls, "start");
    manager.recover("page").get(5, TimeUnit.SECONDS);
    assertEquals(starts, count(control.calls, "start"));
    assertTrue(manager.isUserStopped());
  }

  @Test
  public void pageOnlyFailureDoesNotRestartTheBackend() throws Exception {
    Control control = new Control();
    build(control, new Http(), new Gate(), new long[] {0});
    manager.start().get(5, TimeUnit.SECONDS);
    int starts = count(control.calls, "start");
    int stops = count(control.calls, "stop");
    manager.recover("renderer").get(5, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.READY, manager.state());
    assertEquals(starts, count(control.calls, "start"));
    assertEquals(stops, count(control.calls, "stop"));
  }

  @Test
  public void refreshMarksDegradedWhenBackendDisappears() throws Exception {
    Control control = new Control();
    Http http = new Http();
    build(control, http, new Gate(), null);
    manager.start().get(5, TimeUnit.SECONDS);
    http.down = true;
    manager.refresh().get(5, TimeUnit.SECONDS);
    assertEquals(ZcodeRuntimeState.DEGRADED, manager.state());
    assertEquals(1, count(control.calls, "start"));
  }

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
}
