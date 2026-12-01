package com.deepseekharness.app.zcode;

import com.deepseekharness.app.util.SensitiveData;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.TimeUnit;

/**
 * ZCode Node 服务的长期进程所有者。
 *
 * <p>ZCode 的 Web 服务不能在启动脚本里用 {@code setsid nohup node … &} 后台化：项目内置的 proot 以
 * {@code --kill-on-exit} 运行（见 {@code ContainerRuntime.Proot}），启动脚本一返回，proot 就会把
 * 容器里的全部 tracee 一起收走 —— 后台化只是把"服务随启动脚本一起消失"藏了起来。这里改为：由
 * Java 持有一条<b>前台</b> Node 命令的 {@link Process}，只要服务在跑，这条 proot 进程就在跑。
 *
 * <p>职责边界：
 *
 * <ul>
 *   <li>只管理本对象启动的那一个进程，不按端口、不按进程名找别人的进程；
 *   <li>持续读取合并后的 stdout/stderr，保证管道不被写满，输出有上限并做脱敏；
 *   <li>用独立线程等待退出，记录真实退出码与存活时长，退出后立刻通知 {@link ZcodeRuntimeManager}，
 *       不靠定时 HTTP 轮询去猜；
 *   <li>保存运行代次：迟到的旧代次事件一律丢弃，避免上一代进程的退出把新一代判死。
 * </ul>
 */
public final class ZcodeProcessOwner {

  /** 创建一个 ZCode 服务进程；由 {@link ZcodeControl#launchService()} 实现。 */
  public interface Launcher {
    Process start() throws IOException;
  }

  /** 进程事件只报告事实，不改变运行时状态；状态机在 {@link ZcodeRuntimeManager} 里。 */
  public interface Listener {
    /** 服务输出的一行（已脱敏、已截断）。 */
    void onServiceOutput(long generation, String line);

    /** 服务进程结束、启动失败或无法继续监控。 */
    void onServiceExit(Exit exit);
  }

  /**
   * 一次服务进程的终止事实。
   *
   * @param generation 运行代次
   * @param code 真实退出码；启动失败时为 -1
   * @param elapsedMs 从创建到退出的毫秒数
   * @param expected 是否为调用方主动停止产生的退出
   * @param startError 启动失败原因；正常启动时为 {@code null}
   */
  public record Exit(
      long generation, int code, long elapsedMs, boolean expected, String startError) {

    public boolean launched() {
      return startError == null;
    }

    /** 诊断用：只给结论，不含命令原文或环境变量。 */
    public String describe() {
      String head = "gen=" + generation + " exit=" + code + " after=" + elapsedMs + "ms";
      if (startError != null) return head + " start=" + SensitiveData.redact(startError);
      return head + (expected ? " expected=1" : " expected=0");
    }
  }

  /** {@link #start(Launcher)} 的结果；三种情况由调用方分别处理，不能合并成布尔。 */
  public enum Start {
    STARTED,
    ALREADY_RUNNING,
    FAILED
  }

  /**
   * 有界停止自有进程的结果。
   *
   * <p>只描述"Java 持有的确切 Process"是否退出；Guest 端口与 HTTP 是否随之关闭由
   * {@link ZcodeRuntimeManager} 另行复核。绝不通过 PID 或端口去杀别的进程。
   */
  public enum StopStatus {
    STOPPED,
    ALREADY_GONE,
    TIMEOUT
  }

  public record StopResult(StopStatus status, long waitedMs, int exitCode) {
    public boolean confirmed() {
      return status == StopStatus.STOPPED || status == StopStatus.ALREADY_GONE;
    }

    public String describe() {
      return "status=" + status + " waited=" + waitedMs + "ms exit=" + exitCode;
    }
  }

  /** 保留的最后若干行输出；够定位启动错误，又不会把整段运行日志留在内存里。 */
  static final int MAX_LINES = 80;

  static final int MAX_LINE_CHARS = 2_000;
  static final int MAX_LINE_BYTES = 8_192;
  static final int MAX_TAIL_CHARS = 600;

  private final Object lock = new Object();
  private final Deque<String> lines = new ArrayDeque<>();
  private final ZcodeLog log;
  private final Listener listener;

  private Process process;
  private long generation;
  private long expectedGeneration = -1L;
  private long startedAtMs;
  private Exit lastExit;
  private String failure = "";
  private int loggedLines;
  private Thread drainThread;

  public ZcodeProcessOwner(ZcodeLog log, Listener listener) {
    this.log = log == null ? ZcodeLog.NONE : log;
    this.listener = listener;
  }

  // ------------------------------------------------------------------ 启停

  /**
   * 启动服务并持有进程。
   *
   * <p>同一时刻只允许一个实例：已有存活进程时返回 {@link Start#ALREADY_RUNNING}，不会拉起第二个
   * Node。启动异常不抛出，而是折成 {@link Start#FAILED} 并保留原因，便于上层给出明确的失败码。
   */
  public Start start(Launcher launcher) {
    if (launcher == null) return Start.FAILED;
    Exit failedExit = null;
    Process started;
    long current;
    boolean reading;
    synchronized (lock) {
      if (process != null && process.isAlive()) return Start.ALREADY_RUNNING;
      generation++;
      current = generation;
      startedAtMs = nowMs();
      failure = "";
      loggedLines = 0;
      lines.clear();
      try {
        started = launcher.start();
        if (started == null) throw new IOException("LAUNCHER_RETURNED_NULL");
      } catch (IOException | RuntimeException failed) {
        started = null;
        failure = message(failed);
        failedExit = new Exit(current, -1, 0L, false, failure);
        lastExit = failedExit;
      }
      process = started;
      if (started != null) {
        final Process launched = started;
        final long running = current;
        drainThread = new Thread(() -> drain(launched, running), "zcode-service-out");
        drainThread.setDaemon(true);
        Thread watcher = new Thread(() -> watch(launched, running), "zcode-service-wait");
        watcher.setDaemon(true);
        reading = true;
        watcher.start();
        drainThread.start();
      } else {
        reading = false;
      }
    }
    if (!reading) {
      log.event("SERVICE_LAUNCH_FAILED", "gen=" + current + " " + SensitiveData.redact(failure));
      notifyExit(failedExit);
      return Start.FAILED;
    }
    log.event("SERVICE_LAUNCHED", "gen=" + current);
    return Start.STARTED;
  }

  /** 标记"下一次退出是预期内的"，停止流程在发信号前调用，避免把自己的停止当成崩溃。 */
  public void expectExit() {
    synchronized (lock) {
      if (process != null) expectedGeneration = generation;
    }
  }

  /**
   * 放弃对进程的监控（不负责杀 Node）。
   *
   * <p>停止 Node 只有一条合法路径：Guest 脚本按 PID + 出生时刻 + 工作目录 + 命令行核验后发信号。
   * 这里只在停止已确认后回收自己持有的启动器，避免留下无人读取的管道。
   */
  public void release() {
    Process current;
    synchronized (lock) {
      current = process;
      expectedGeneration = generation;
      process = null;
    }
    if (current != null && current.isAlive()) current.destroy();
  }

  /** 退出清理：不再持有启动器。已确认的停止由 {@link #release()} 收尾。 */
  public void shutdown() {
    release();
  }

  /**
   * 有界停止"当前持有的确切 Process"：先请求正常终止，超时才对同一个对象强制终止。
   *
   * <p>停止前把当前代次标记为 expected，避免监控线程把自己的停止当成崩溃事件上报。整个过程中只操作
   * {@link #process} 指向的这一个 Process，绝不按 PID、进程名或端口查找/杀死别的进程。方法返回时进程
   * 句柄已确认退出（或明确报 TIMEOUT）；端口与页面是否随之关闭由调用方在 Guest 侧复核。
   *
   * @param timeoutMs 正常终止与强制终止各自等待的上限（至少 1ms）
   */
  public StopResult stopOwned(long timeoutMs) {
    Process target;
    long current;
    synchronized (lock) {
      target = process;
      current = generation;
      if (target == null || !target.isAlive()) {
        return new StopResult(StopStatus.ALREADY_GONE, 0L, -1);
      }
      expectedGeneration = current;
    }
    long startedAt = nowMs();
    target.destroy();
    long wait = Math.max(1L, timeoutMs);
    if (!awaitExit(target, wait)) {
      // 只对同一个已持有的 Process 强制终止，不扩大到任何第三方进程。
      target.destroyForcibly();
      if (!awaitExit(target, wait)) {
        return new StopResult(StopStatus.TIMEOUT, Math.max(0L, nowMs() - startedAt), -1);
      }
    }
    long waited = Math.max(0L, nowMs() - startedAt);
    Exit exit = lastExit();
    int code = exit != null && exit.generation() == current ? exit.code() : -1;
    return new StopResult(StopStatus.STOPPED, waited, code);
  }

  private static boolean awaitExit(Process target, long timeoutMs) {
    try {
      return target.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return !target.isAlive();
    }
  }

  // ------------------------------------------------------------------ 观测

  public boolean alive() {
    synchronized (lock) {
      return process != null && process.isAlive();
    }
  }

  /**
   * 当前代次是否被本对象有效持有：进程存活，且没有收到这一代的非预期退出事件。
   *
   * <p>这是"自有进程身份凭证"的判定依据。仅看端口、HTTP 200 或 PID 文件都不足以认定服务属于本 App；
   * 只有这条由 Java 直接持有的句柄链才算数。
   */
  public boolean holdsValidProcess() {
    synchronized (lock) {
      if (process == null || !process.isAlive()) return false;
      return lastExit == null || lastExit.generation() != generation || lastExit.expected();
    }
  }

  public long generation() {
    synchronized (lock) {
      return generation;
    }
  }

  /** 最近一次退出事实；从未退出时返回 {@code null}。 */
  public Exit lastExit() {
    synchronized (lock) {
      return lastExit;
    }
  }

  /** 启动失败原因；成功启动后为空。 */
  public String failure() {
    synchronized (lock) {
      return failure;
    }
  }

  /** 最近若干行输出的摘要，供失败详情使用；已脱敏。 */
  public String tail() {
    String joined;
    synchronized (lock) {
      if (lines.isEmpty()) return "";
      joined = String.join(" | ", lines);
    }
    return joined.length() > MAX_TAIL_CHARS
        ? joined.substring(joined.length() - MAX_TAIL_CHARS)
        : joined;
  }

  /** 诊断摘要：只给进程层面的事实。 */
  public String describe() {
    synchronized (lock) {
      Exit exit = lastExit;
      boolean running = process != null && process.isAlive();
      return "alive="
          + (running ? 1 : 0)
          + " gen="
          + generation
          + (exit == null
              ? " exit=-"
              : " exit=" + exit.code() + " after=" + exit.elapsedMs() + "ms");
    }
  }

  // ------------------------------------------------------------------ 线程

  private void drain(Process target, long current) {
    byte[] buffer = new byte[4096];
    ByteArrayOutputStream line = new ByteArrayOutputStream();
    boolean truncated = false;
    try (InputStream in = target.getInputStream()) {
      int read;
      while ((read = in.read(buffer)) > 0) {
        for (int index = 0; index < read; index++) {
          int value = buffer[index] & 0xff;
          if (value == '\n' || value == '\r') {
            if (line.size() > 0 || truncated) emit(current, line, truncated);
            line.reset();
            truncated = false;
            continue;
          }
          if (value == 0) continue;
          if (line.size() >= MAX_LINE_BYTES) {
            truncated = true;
            continue;
          }
          line.write(value);
        }
      }
    } catch (IOException closed) {
      // 进程结束时流关闭属正常；不是错误。
    } catch (RuntimeException broken) {
      log.event("SERVICE_STREAM_BROKEN", "gen=" + current);
    }
    if (line.size() > 0 || truncated) emit(current, line, truncated);
  }

  private void emit(long current, ByteArrayOutputStream line, boolean truncated) {
    String safe = SensitiveData.redact(new String(line.toByteArray(), StandardCharsets.UTF_8));
    if (safe.length() > MAX_LINE_CHARS) safe = safe.substring(0, MAX_LINE_CHARS) + "…";
    if (truncated) safe = safe + "…(truncated)";
    boolean logThis;
    synchronized (lock) {
      if (current != generation) return;
      lines.addLast(safe);
      while (lines.size() > MAX_LINES) lines.removeFirst();
      logThis = loggedLines < MAX_LINES;
      if (logThis) loggedLines++;
    }
    if (logThis) {
      log.event("SERVICE_OUT", safe.length() > 200 ? safe.substring(0, 200) + "…" : safe);
      if (loggedLines == MAX_LINES) log.event("SERVICE_OUT_LIMIT", "gen=" + current);
    }
    listener.onServiceOutput(current, safe);
  }

  private void watch(Process target, long current) {
    int code;
    try {
      code = target.waitFor();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return;
    }
    Thread reader;
    boolean expected;
    long elapsed;
    synchronized (lock) {
      elapsed = Math.max(0L, nowMs() - startedAtMs);
      reader = drainThread;
      expected = expectedGeneration == current;
      if (process == target) process = null;
    }
    if (reader != null && reader != Thread.currentThread()) {
      try {
        reader.join(1_000L);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      }
    }
    Exit exit = new Exit(current, code, elapsed, expected, null);
    synchronized (lock) {
      if (current == generation) lastExit = exit;
    }
    log.event("SERVICE_EXITED", exit.describe());
    notifyExit(exit);
  }

  private void notifyExit(Exit exit) {
    if (exit == null) return;
    try {
      listener.onServiceExit(exit);
    } catch (RuntimeException ignored) {
      // 监听者自己的异常不能破坏进程监控线程。
    }
  }

  private static String message(Throwable failed) {
    String text = failed.getMessage();
    return text == null || text.isEmpty() ? failed.getClass().getSimpleName() : text;
  }

  private static long nowMs() {
    return System.nanoTime() / 1_000_000L;
  }
}
