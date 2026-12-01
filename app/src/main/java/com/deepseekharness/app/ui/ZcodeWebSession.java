package com.deepseekharness.app.ui;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * ZCode 页面的独立状态：实例身份、当前 URL、加载阶段、导航代次与最近一次有效状态。
 *
 * <p>刻意与 DSH 的 {@code BrowserPageKeeper} 分开：DSH 那份状态和 DeepSeek 的服务身份、
 * 页面路由绑在一起，ZCode 借用会导致两套工作台互相覆盖。这里不引用任何 DSH 类，
 * 也不做页面内容判断，只记录"这个 ZCode 页面现在处于什么阶段"。
 */
final class ZcodeWebSession {

  /** 加载阶段。SERVICE_LOST 表示页面本身没了本地服务，而不是网络抖动。 */
  enum Phase {
    IDLE,
    LOADING,
    READY,
    FAILED,
    SERVICE_LOST
  }

  static final String HOST = "127.0.0.1";
  static final int PORT = 3030;

  /** 备用主机名：多 Profile 不可用时用它把 Cookie 域与 DSH 的 127.0.0.1 分开。 */
  static final String FALLBACK_HOST = "localhost";

  private static final AtomicInteger SEQUENCE = new AtomicInteger();

  private final String identity;
  private int generation;
  private String currentUrl = "";
  private String lastGoodUrl = "";
  private Phase phase = Phase.IDLE;
  private String lastError = "";
  private boolean restored;

  ZcodeWebSession() {
    this(buildIdentity(), 1);
  }

  ZcodeWebSession(String identity, int generation) {
    this.identity = identity == null || identity.isEmpty() ? buildIdentity() : identity;
    this.generation = Math.max(1, generation);
  }

  private static String buildIdentity() {
    // 进程内递增 + 启动时刻，足以区分"同一次进程里的第几个页面实例"，不含设备信息。
    return "zcode-"
        + Long.toString(System.currentTimeMillis(), 36)
        + "-"
        + SEQUENCE.incrementAndGet();
  }

  static String pageUrl(String host, int port) {
    String safeHost = host == null || host.isEmpty() ? HOST : host;
    int safePort = port > 0 ? port : PORT;
    return "http://" + safeHost + ":" + safePort + "/";
  }

  static String defaultPageUrl() {
    return pageUrl(HOST, PORT);
  }

  /** 只认 ZCode 自己的来源；DSH 的端口、外部站点一律不算。 */
  static boolean isZcodeUrl(String url) {
    if (url == null) return false;
    String lower = url.toLowerCase(Locale.ROOT);
    if (lower.startsWith("blob:") || lower.startsWith("data:")) return true;
    if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false;
    String rest = lower.substring(lower.indexOf("://") + 3);
    int slash = rest.indexOf('/');
    String authority = slash < 0 ? rest : rest.substring(0, slash);
    int query = authority.indexOf('?');
    if (query >= 0) authority = authority.substring(0, query);
    String expected = HOST + ":" + PORT;
    String fallback = FALLBACK_HOST + ":" + PORT;
    return authority.equals(expected) || authority.equals(fallback);
  }

  /** 登录流程必须留在 WebView 内的官方域名；其余外部链接交给系统浏览器。 */
  static boolean isAuthHost(String url) {
    if (url == null) return false;
    String lower = url.toLowerCase(Locale.ROOT);
    if (lower.startsWith("zcode://")) return true;
    if (!lower.startsWith("https://")) return false;
    String rest = lower.substring("https://".length());
    int slash = rest.indexOf('/');
    String host = slash < 0 ? rest : rest.substring(0, slash);
    int colon = host.indexOf(':');
    if (colon >= 0) host = host.substring(0, colon);
    return host.equals("z.ai") || host.endsWith(".z.ai");
  }

  /** 页面重新加载或跳转时推进代次，避免旧回调覆盖新状态。 */
  synchronized int advanceGeneration() {
    generation += 1;
    return generation;
  }

  synchronized void beginLoad(String url, int forGeneration) {
    if (forGeneration != generation) return;
    currentUrl = url == null ? "" : url;
    phase = Phase.LOADING;
    lastError = "";
  }

  synchronized void markReady(String url, int forGeneration) {
    if (forGeneration != generation) return;
    String value = url == null ? "" : url;
    if (!value.isEmpty()) {
      currentUrl = value;
      lastGoodUrl = value;
    }
    phase = Phase.READY;
    lastError = "";
  }

  synchronized void markFailed(String reason, int forGeneration) {
    if (forGeneration != generation) return;
    phase = Phase.FAILED;
    lastError = reason == null ? "" : reason;
  }

  synchronized void markServiceLost(String reason, int forGeneration) {
    if (forGeneration != generation) return;
    phase = Phase.SERVICE_LOST;
    lastError = reason == null ? "" : reason;
  }

  /** 从后台回前台：只有真的丢了页面才需要重载，普通前后台切换不动页面。 */
  synchronized boolean needsReload() {
    return phase == Phase.IDLE || phase == Phase.SERVICE_LOST;
  }

  synchronized String getIdentity() {
    return identity;
  }

  synchronized int getGeneration() {
    return generation;
  }

  synchronized String getCurrentUrl() {
    return currentUrl;
  }

  synchronized String getLastGoodUrl() {
    return lastGoodUrl.isEmpty() ? defaultPageUrl() : lastGoodUrl;
  }

  synchronized Phase getPhase() {
    return phase;
  }

  synchronized String getLastError() {
    return lastError;
  }

  synchronized boolean isRestored() {
    return restored;
  }

  synchronized void markRestored() {
    restored = true;
  }

  synchronized String describe() {
    return "ZCodeSession("
        + identity
        + ", gen="
        + generation
        + ", phase="
        + phase
        + ", url="
        + currentUrl
        + ")";
  }
}
