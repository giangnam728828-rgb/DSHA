package com.deepseekharness.app.util;

/**
 * 停止与强制结束的重试预算。
 *
 * <p>只约束界面准备候选的节奏，不参与任何进程判定：真实证据仍由
 * {@code WebStopCoordinator} 与 {@code WebProcessManager} 决定，这里不提供放宽条件。
 */
public final class WebStopBudget {
  /**
   * 两次强制结束候选之间的最小间隔。
   *
   * <p>一次候选准备会重新核对 PID、出生身份与命令行；刚核验过就再点一次既拿不到新证据，
   * 也会在日志里连发多条诊断。间隔内只提示等待，不重复起线程。
   */
  public static final long FORCE_RETRY_MILLIS = 15_000L;

  private WebStopBudget() {}
}
