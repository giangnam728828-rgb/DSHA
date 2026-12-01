package com.deepseekharness.app.zcode;

import java.util.Locale;

/**
 * ZCode 的 URL 导航策略：哪些留在 WebView、哪些交给系统浏览器、哪些直接拒绝。
 *
 * <p>只认 ZCode 自己的本地来源与官方登录域名。未知 scheme、{@code file://}、明文 HTTP 外站
 * 一律拒绝——不把"打不开"变成"随便执行一个 Intent"。
 */
public final class ZcodeNavPolicy {

  /** 与 {@link ZcodeRuntimeManager#PORT} 保持一致；单测会核对两者相等。 */
  static final int PORT = 3030;

  public enum Target {
    /** 留在当前 WebView。 */
    WEBVIEW,
    /** 交给系统浏览器/对应应用。 */
    EXTERNAL,
    /** 拒绝，不做任何跳转。 */
    BLOCK
  }

  private ZcodeNavPolicy() {}

  public static Target decide(String url) {
    if (url == null || url.isEmpty()) return Target.BLOCK;
    String lower = url.trim().toLowerCase(Locale.ROOT);
    if (lower.startsWith("http://")) {
      return isLocalOrigin(lower) ? Target.WEBVIEW : Target.BLOCK;
    }
    if (lower.startsWith("https://")) {
      return isAuthHost(lower) ? Target.WEBVIEW : Target.EXTERNAL;
    }
    // zcode:// 只是桌面端的"打开应用"便利链接，授权结果由服务端轮询取得；不交给系统。
    // file://、content://、javascript:、data:、intent: 与任何未知 scheme 同样拒绝。
    return Target.BLOCK;
  }

  static boolean isLocalOrigin(String lowerUrl) {
    String rest = lowerUrl.substring("http://".length());
    int slash = rest.indexOf('/');
    String authority = slash < 0 ? rest : rest.substring(0, slash);
    return authority.equals("127.0.0.1:" + PORT) || authority.equals("localhost:" + PORT);
  }

  static boolean isAuthHost(String lowerUrl) {
    if (lowerUrl.startsWith("zcode://")) return true;
    if (!lowerUrl.startsWith("https://")) return false;
    String rest = lowerUrl.substring("https://".length());
    int slash = rest.indexOf('/');
    String host = slash < 0 ? rest : rest.substring(0, slash);
    int colon = host.indexOf(':');
    if (colon >= 0) host = host.substring(0, colon);
    int at = host.lastIndexOf('@');
    if (at >= 0) host = host.substring(at + 1);
    return host.equals("z.ai") || host.endsWith(".z.ai");
  }
}
