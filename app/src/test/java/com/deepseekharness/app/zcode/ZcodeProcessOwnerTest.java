package com.deepseekharness.app.zcode;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Test;

/**
 * 进程所有者：持有、读流、识别退出、单实例与回收。
 *
 * <p>这些用例补的是状态机测试证明不了的部分：服务进程是不是被真正持有，退出是不是在几秒内被看到，
 * 而不是等下一次 HTTP 轮询。真机上的 proot/Node 由 `zcode-start.sh serve` 以前台方式提供。
 */
public final class ZcodeProcessOwnerTest {

  private ZcodeProcessOwner owner;

  private static final class Recorder implements ZcodeProcessOwner.Listener {
    final List<String> output = new CopyOnWriteArrayList<>();
    final AtomicReference<ZcodeProcessOwner.Exit> exit = new AtomicReference<>();
    final AtomicInteger exits = new AtomicInteger();
    final CountDownLatch finished = new CountDownLatch(1);

    @Override
    public void onServiceOutput(long generation, String line) {
      output.add(line);
    }

    @Override
    public void onServiceExit(ZcodeProcessOwner.Exit event) {
      exit.set(event);
      exits.incrementAndGet();
      finished.countDown();
    }

    boolean awaitExit() throws InterruptedException {
      return finished.await(5, TimeUnit.SECONDS);
    }
  }

  private ZcodeProcessOwner build(Recorder recorder) {
    owner = new ZcodeProcessOwner(ZcodeLog.NONE, recorder);
    return owner;
  }

  @After
  public void tearDown() {
    if (owner != null) owner.shutdown();
  }

  @Test
  public void startHoldsProcessAndKeepsReadingOutput() throws Exception {
    Recorder recorder = new Recorder();
    build(recorder);
    ZcodeFakeProcess process = new ZcodeFakeProcess();
    assertEquals(ZcodeProcessOwner.Start.STARTED, owner.start(() -> process));

    process.print("SERVER_READY 3030");
    process.print("listening");
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
    while (recorder.output.size() < 2 && System.nanoTime() < deadline) Thread.sleep(10);

    assertTrue(owner.alive());
    assertEquals(2, recorder.output.size());
    assertEquals("SERVER_READY 3030", recorder.output.get(0));
    assertTrue(owner.describe().contains("alive=1"));
    // 启动命令"返回"之后进程仍在运行：这正是旧实现缺失的性质。
    assertTrue(process.isAlive());
  }

  @Test
  public void normalExitIsReportedWithRealCode() throws Exception {
    Recorder recorder = new Recorder();
    build(recorder);
    ZcodeFakeProcess process = new ZcodeFakeProcess();
    owner.start(() -> process);
    process.print("bye");
    process.exit(0);

    assertTrue(recorder.awaitExit());
    ZcodeProcessOwner.Exit exit = recorder.exit.get();
    assertNotNull(exit);
    assertEquals(0, exit.code());
    assertFalse(exit.expected());
    assertTrue(exit.launched());
    assertFalse(owner.alive());
  }

  @Test
  public void crashIsReportedWithExitCode() throws Exception {
    Recorder recorder = new Recorder();
    build(recorder);
    ZcodeFakeProcess process = new ZcodeFakeProcess();
    owner.start(() -> process);
    process.exit(1);

    assertTrue(recorder.awaitExit());
    assertEquals(1, recorder.exit.get().code());
    assertFalse(recorder.exit.get().expected());
    assertTrue(owner.describe().contains("exit=1"));
  }

  @Test
  public void launchFailureIsReportedWithoutProcess() {
    Recorder recorder = new Recorder();
    build(recorder);
    assertEquals(
        ZcodeProcessOwner.Start.FAILED,
        owner.start(
            () -> {
              throw new IOException("proot not executable");
            }));

    assertFalse(owner.alive());
    assertTrue(owner.failure().contains("proot"));
    ZcodeProcessOwner.Exit exit = recorder.exit.get();
    assertNotNull(exit);
    assertEquals(-1, exit.code());
    assertFalse(exit.launched());
  }

  @Test
  public void secondStartWhileRunningIsRefused() {
    Recorder recorder = new Recorder();
    build(recorder);
    ZcodeFakeProcess first = new ZcodeFakeProcess();
    assertEquals(ZcodeProcessOwner.Start.STARTED, owner.start(() -> first));
    ZcodeFakeProcess second = new ZcodeFakeProcess();
    assertEquals(ZcodeProcessOwner.Start.ALREADY_RUNNING, owner.start(() -> second));
    // 第二个进程没有被接管：它既不会进入监控，也不会被当成当前实例。
    assertTrue(first.isAlive());
    assertFalse(owner.lastExit() != null);
    assertTrue(owner.describe().contains("alive=1"));
  }

  @Test
  public void releaseDestroysOnlyTheOwnedLauncherAndMarksExpected() throws Exception {
    Recorder recorder = new Recorder();
    build(recorder);
    ZcodeFakeProcess process = new ZcodeFakeProcess();
    owner.start(() -> process);
    owner.expectExit();
    owner.release();

    assertTrue(recorder.awaitExit());
    assertTrue(process.destroyed());
    assertTrue(recorder.exit.get().expected());
    assertFalse(owner.alive());
  }

  @Test
  public void stopOwnedTerminatesOnlyTheHeldProcess() throws Exception {
    Recorder recorder = new Recorder();
    build(recorder);
    ZcodeFakeProcess process = new ZcodeFakeProcess().print("SERVER_READY 3030");
    assertEquals(ZcodeProcessOwner.Start.STARTED, owner.start(() -> process));

    ZcodeProcessOwner.StopResult result = owner.stopOwned(2_000L);
    assertTrue(result.confirmed());
    assertEquals(ZcodeProcessOwner.StopStatus.STOPPED, result.status());
    assertTrue(process.destroyed());
    assertFalse(process.isAlive());
    assertFalse(owner.alive());
    // 退出被标记为预期，缓冲线程不会把它当成崩溃上报。
    assertTrue(recorder.awaitExit());
    assertTrue(recorder.exit.get().expected());
  }

  @Test
  public void stopOwnedWithNoProcessIsAlreadyGone() {
    Recorder recorder = new Recorder();
    build(recorder);
    ZcodeProcessOwner.StopResult result = owner.stopOwned(1_000L);
    assertTrue(result.confirmed());
    assertEquals(ZcodeProcessOwner.StopStatus.ALREADY_GONE, result.status());
  }

  @Test
  public void holdsValidProcessReflectsOwnershipOnly() {
    Recorder recorder = new Recorder();
    build(recorder);
    assertFalse(owner.holdsValidProcess());
    ZcodeFakeProcess process = new ZcodeFakeProcess();
    owner.start(() -> process);
    assertTrue(owner.holdsValidProcess());
    process.exit(1);
    assertFalse(owner.holdsValidProcess());
  }

  @Test
  public void outputStaysBoundedAndRedacted() throws Exception {
    Recorder recorder = new Recorder();
    build(recorder);
    ZcodeFakeProcess process = new ZcodeFakeProcess();
    owner.start(() -> process);
    for (int index = 0; index < 200; index++) process.print("line " + index);
    process.print("password: hunter2");

    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
    while (recorder.output.size() < 201 && System.nanoTime() < deadline) Thread.sleep(10);

    String tail = owner.tail();
    assertTrue("tail=" + tail.length(), tail.length() <= ZcodeProcessOwner.MAX_TAIL_CHARS);
    assertTrue(tail.contains("password"));
    assertFalse(tail.contains("hunter2"));
    assertTrue(recorder.output.size() <= ZcodeProcessOwner.MAX_LINES + 121);
  }
}
