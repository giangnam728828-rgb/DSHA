package com.deepseekharness.app.ui;

import android.webkit.WebView;

/**
 * ZCode 自己的页面实例看护：屏幕旋转、Activity 重建时把同一个 WebView 交还回来，
 * 避免重复创建页面、重复登录、丢失滚动位置。
 *
 * <p>为什么不复用 DSH 的 {@code BrowserPageKeeper}：那份 keeper 与 DeepSeek 的服务身份、
 * 页面路由和会话恢复绑定，ZCode 借用会把两套工作台的页面生命周期搅在一起。这里只做
 * "一个进程内最多保留一个 ZCode WebView" 这一件事，不读 DSH 的任何状态。
 *
 * <p>进程被系统回收后这里自然为空，页面按新实例重新加载——不假装保留原 WebView。
 */
final class ZcodePageKeeper {

  private static WebView kept;
  private static String ownerIdentity = "";

  private ZcodePageKeeper() {}

  /** 取出保留的页面；没有就返回 null，由调用方新建。 */
  static synchronized WebView take() {
    WebView value = kept;
    kept = null;
    ownerIdentity = "";
    return value;
  }

  /** 交还页面。调用前必须已经从视图树移除，否则会带着旧 Activity 的窗口引用。 */
  static synchronized void keep(WebView web, String identity) {
    if (web == null) return;
    dropLocked();
    kept = web;
    ownerIdentity = identity == null ? "" : identity;
  }

  static synchronized boolean has() {
    return kept != null;
  }

  static synchronized String owner() {
    return ownerIdentity;
  }

  /** 真正销毁：Activity 不是因配置变更而结束时调用。 */
  static synchronized void drop() {
    dropLocked();
    ownerIdentity = "";
  }

  private static void dropLocked() {
    if (kept == null) return;
    try {
      kept.stopLoading();
      kept.setWebChromeClient(null);
      kept.setWebViewClient(null);
      kept.destroy();
    } catch (Throwable ignored) {
      // 销毁失败不影响后续页面创建，WebView 内部已不可用。
    }
    kept = null;
  }
}
