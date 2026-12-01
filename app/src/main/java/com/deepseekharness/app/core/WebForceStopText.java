package com.deepseekharness.app.core;

import com.deepseekharness.app.util.UiText;
import com.deepseekharness.app.util.WebStopDiagnostic;

/**
 * 强制结束入口的显示适配器。
 *
 * <p>和 {@link WebStopText} 一样只做"事实 → 文案"，不改判定、不发送信号。两条入口分开是因为
 * 强制结束多了一步"先准备候选"：用户需要知道是证据还没确认、还是根本不需要强停、以及什么时候
 * 可以再试。
 */
public final class WebForceStopText {
  private WebForceStopText() {}

  /** 刚核验过候选：只提示等待，不重复核验，也不放宽条件。 */
  public static String waitBeforeRetry() {
    return UiText.text("已请求停止，Web 尚未退出；稍后可重试，未强杀容器启动器");
  }

  /** 证据不可用：原样给出停止事实，明确"没有终止任何进程"。 */
  public static String unavailable(WebStopDiagnostic diagnostic) {
    return WebStopText.render(diagnostic);
  }

  /** 已经没有任何需要强制结束的本次进程：环境保持原样，重新检查即可。 */
  public static String noCandidate() {
    return UiText.text("状态已变化，请稍后重试");
  }

  /** 与普通"重试"区分：这里是等待窗口过后的重新核验。 */
  public static String retryButton() {
    return UiText.text("重试");
  }
}
