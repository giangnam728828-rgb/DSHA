package com.deepseekharness.app.ui;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.util.Base64;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.webkit.JavaScriptReplyProxy;
import androidx.webkit.Profile;
import androidx.webkit.ProfileStore;
import androidx.webkit.WebMessageCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import com.deepseekharness.app.util.UiText;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * ZCode 独立工作台：自己的 WebView、自己的 Profile、自己的页面状态。
 *
 * <p>刻意不复用 DSH 的 {@code WebPreviewActivity}：那条路径绑定 PreviewAuth、
 * HarnessController 的 Web 页面身份和 BrowserConversationRoute，ZCode 一旦借用就会和
 * DeepSeek 共享 Cookie、互相覆盖页面。这里只访问 127.0.0.1:3030，不读任何 DSH 的 Web 地址、
 * 不交换 DSH 的鉴权 Cookie、也不要求 DSH 的聊天服务在跑。
 */
public final class ZcodeWebActivity extends Activity {

  private static final String STATE_URL = "zcode.state.url";
  private static final String STATE_PHASE = "zcode.state.phase";

  private static final int REQ_FILE = 9101;
  private static final int REQ_SAVE = 9102;

  private final Handler main = new Handler(Looper.getMainLooper());

  private FrameLayout shell;
  private WebView web;
  private ProgressBar progress;
  private LinearLayout errorPane;
  private TextView errorText;
  private Button errorAction;

  private ZcodeWebSession session;
  private boolean profileIsolated;
  private CookieManager cookies;
  private boolean drawerOpen;
  private int lastIme;
  private boolean rendererLost;

  private ValueCallback<Uri[]> fileCallback;
  private String pendingUrl;
  private String pendingMime;
  private String pendingName;
  private File pendingBlob;
  private boolean saveInFlight;

  public static Intent intent(Context ctx) {
    return new Intent(ctx, ZcodeWebActivity.class);
  }

  @Override
  protected void onCreate(Bundle saved) {
    super.onCreate(saved);
    session = new ZcodeWebSession();
    if (saved != null) {
      String url = saved.getString(STATE_URL);
      String phase = saved.getString(STATE_PHASE);
      if (url != null) session.beginLoad(url, session.getGeneration());
      if (ZcodeWebSession.Phase.READY.name().equals(phase)) {
        session.markReady(url, session.getGeneration());
      }
      session.markRestored();
    }
    buildUi();
    attachWebView(saved != null);
  }

  @Override
  protected void onSaveInstanceState(Bundle out) {
    super.onSaveInstanceState(out);
    out.putString(STATE_URL, web != null ? web.getUrl() : session.getCurrentUrl());
    out.putString(STATE_PHASE, session.getPhase().name());
  }

  @Override
  protected void onPause() {
    if (web != null) web.onPause();
    super.onPause();
  }

  @Override
  protected void onResume() {
    super.onResume();
    if (web != null) web.onResume();
    // 前后台切换不主动重载；只有页面真的丢了服务才需要重连。
    if (rendererLost || session.getPhase() == ZcodeWebSession.Phase.SERVICE_LOST) {
      showError(
          UiText.choose(
              "ZCode 页面已断开，需要重新连接。", "The ZCode page was disconnected. Reconnect to continue."));
    }
  }

  @Override
  protected void onDestroy() {
    if (web != null) {
      ViewGroup parent = (ViewGroup) web.getParent();
      if (parent != null) parent.removeView(web);
      if (isChangingConfigurations() && !rendererLost) {
        // 旋转只是换 Activity 壳，页面留给新实例继续用。
        ZcodePageKeeper.keep(web, session.getIdentity());
      } else {
        ZcodePageKeeper.drop();
        destroyWeb(web);
      }
      web = null;
    }
    cancelFileCallback();
    super.onDestroy();
  }

  @Override
  public void onBackPressed() {
    if (drawerOpen) {
      closeDrawer();
      return;
    }
    if (web != null && web.canGoBack()) {
      web.goBack();
      return;
    }
    super.onBackPressed();
  }

  // ---------------------------------------------------------------- 视图与页面

  private void buildUi() {
    shell = new FrameLayout(this);
    shell.setBackgroundColor(Color.parseColor("#161616"));

    FrameLayout root = new FrameLayout(this);
    root.setBackgroundColor(Color.parseColor("#161616"));
    root.addView(shell, match());
    setContentView(root);

    WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
    var controller = WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
    controller.setAppearanceLightStatusBars(false);
    controller.setAppearanceLightNavigationBars(false);
    getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
    ViewCompat.setOnApplyWindowInsetsListener(
        root,
        (view, insets) -> {
          var safe =
              insets.getInsets(
                  WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
          int keyboard = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom;
          // 键盘只收缩一次：这里缩 WebView，网页不再叠加同样的高度。
          root.setPadding(safe.left, safe.top, safe.right, Math.max(safe.bottom, keyboard));
          applyIme(keyboard);
          return WindowInsetsCompat.CONSUMED;
        });

    progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
    progress.setIndeterminate(true);
    progress.setVisibility(View.GONE);
    FrameLayout.LayoutParams progressLp =
        new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(2), Gravity.TOP);
    root.addView(progress, progressLp);

    buildErrorPane(root);
  }

  private void buildErrorPane(FrameLayout root) {
    errorPane = new LinearLayout(this);
    errorPane.setOrientation(LinearLayout.VERTICAL);
    errorPane.setGravity(Gravity.CENTER);
    errorPane.setBackgroundColor(Color.parseColor("#161616"));
    errorPane.setPadding(dp(24), dp(24), dp(24), dp(24));
    errorPane.setVisibility(View.GONE);

    TextView title = new TextView(this);
    title.setText(UiText.choose("ZCode 连接中断", "ZCode connection lost"));
    title.setTextColor(Color.parseColor("#E9ECF1"));
    title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
    title.setTypeface(Typeface.DEFAULT_BOLD);
    title.setGravity(Gravity.CENTER);
    errorPane.addView(title, matchWrap());

    errorText = new TextView(this);
    errorText.setTextColor(Color.parseColor("#8A93A0"));
    errorText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
    errorText.setGravity(Gravity.CENTER);
    errorText.setPadding(0, dp(8), 0, dp(4));
    errorPane.addView(errorText, matchWrap());

    errorAction = new Button(this);
    errorAction.setText(UiText.choose("重新连接", "Reconnect"));
    errorAction.setOnClickListener(v -> reconnect());
    LinearLayout.LayoutParams actionLp =
        new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    actionLp.topMargin = dp(8);
    errorPane.addView(errorAction, actionLp);

    Button close = new Button(this);
    close.setText(UiText.choose("返回", "Back"));
    close.setOnClickListener(v -> finish());
    LinearLayout.LayoutParams closeLp =
        new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    closeLp.topMargin = dp(4);
    errorPane.addView(close, closeLp);

    root.addView(errorPane, match());
  }

  private void attachWebView(boolean recreated) {
    WebView kept = recreated ? ZcodePageKeeper.take() : null;
    if (kept != null) {
      web = kept;
      // 复用的页面已经在用 ZCode 的 Profile，这里要把判定恢复回来，
      // 否则后续重连会按"没有 Profile"退回 localhost，和已加载的页面不一致。
      profileIsolated = profileInUse();
      bindWeb(web);
      shell.addView(web, 0, match());
      session.markRestored();
      if (web.getUrl() != null) session.markReady(web.getUrl(), session.getGeneration());
      hideError();
      return;
    }
    ZcodePageKeeper.drop();
    web = createWebView();
    shell.addView(web, 0, match());
    loadPage(session.getLastGoodUrl());
  }

  /** 只判断"ZCode 的 Profile 是否已经建立"，不重新创建，也不碰默认 Profile。 */
  private boolean profileInUse() {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return false;
    try {
      return ProfileStore.getInstance().getProfile(ZcodeWebScripts.PROFILE) != null;
    } catch (Throwable unsupported) {
      return false;
    }
  }

  private void bindWeb(WebView view) {
    WebSettings settings = view.getSettings();
    settings.setJavaScriptEnabled(true);
    settings.setDomStorageEnabled(true);
    settings.setUseWideViewPort(true);
    // 手机视口：不要桌面宽度概览缩放，交给页面自己的响应式断点。
    settings.setLoadWithOverviewMode(false);
    settings.setSupportZoom(false);
    settings.setBuiltInZoomControls(false);
    settings.setDisplayZoomControls(false);
    settings.setTextZoom(100);
    // 本地文件一律不开放；附件只能通过系统 SAF 选择后由 WebView 读那一个 content URI。
    settings.setAllowFileAccess(false);
    settings.setAllowContentAccess(true);
    settings.setAllowFileAccessFromFileURLs(false);
    settings.setAllowUniversalAccessFromFileURLs(false);
    settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
    settings.setMediaPlaybackRequiresUserGesture(true);
    settings.setJavaScriptCanOpenWindowsAutomatically(true);
    settings.setSupportMultipleWindows(true);
    settings.setSaveFormData(false);
    settings.setGeolocationEnabled(false);
    settings.setSafeBrowsingEnabled(true);

    view.setBackgroundColor(Color.parseColor("#161616"));
    view.setOverScrollMode(View.OVER_SCROLL_NEVER);
    // 回调每次重建都重新绑定到当前 Activity，避免复用时指向上一个已销毁的实例。
    view.setWebViewClient(new Client());
    view.setWebChromeClient(new Chrome());
    view.setDownloadListener(this::onDownloadRequested);
  }

  private WebView createWebView() {
    // 用 Activity Context 创建：输入法、文件选择与 JS 弹窗都需要窗口 token。
    // 页面只在配置变更时交给 keeper，普通销毁直接 drop，不会长期持有 Activity。
    WebView view = new WebView(this);
    profileIsolated = applyProfile(view);
    installPageScripts(view);
    bindWeb(view);
    return view;
  }

  /**
   * ZCode 用独立 Profile；失败时退回独立主机名（localhost），两条路都不会和 DSH 共用
   * Cookie 容器。绝不为了登录去清全局 Cookie，也不把 DSH 的 Token 注入 ZCode。
   */
  private boolean applyProfile(WebView view) {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return false;
    try {
      ProfileStore store = ProfileStore.getInstance();
      Profile profile = store.getOrCreateProfile(ZcodeWebScripts.PROFILE);
      if (profile == null) return false;
      WebViewCompat.setProfile(view, profile.getName());
      // Cookie 也从这个 Profile 取，证明读的是 ZCode 自己的会话而不是 DSH 的。
      cookies = profile.getCookieManager();
      return true;
    } catch (Throwable unsupported) {
      return false;
    }
  }

  private void installPageScripts(WebView view) {
    try {
      String css = ZcodeWebScripts.read(this, ZcodeWebScripts.ASSET_CSS);
      String js = ZcodeWebScripts.read(this, ZcodeWebScripts.ASSET_JS);
      ZcodeWebScripts.install(view, css, js);
    } catch (Exception missing) {
      // 资产缺失时页面照常可用，只是退回 ZCode 自己的桌面布局；不静默改别的页面。
      android.util.Log.w("ZcodeWeb", "mobile assets unavailable: " + missing);
    }
    ZcodeWebScripts.installBridge(view, ZcodeWebScripts.BRIDGE_NAME, this::onPageMessage);
  }

  private String pageUrl() {
    return ZcodeWebSession.pageUrl(
        profileIsolated ? ZcodeWebSession.HOST : ZcodeWebSession.FALLBACK_HOST,
        ZcodeWebSession.PORT);
  }

  private void loadPage(String url) {
    if (web == null) return;
    String target = url == null || url.isEmpty() ? pageUrl() : url;
    if (!ZcodeWebSession.isZcodeUrl(target)) target = pageUrl();
    session.beginLoad(target, session.getGeneration());
    showProgress(true);
    hideError();
    web.loadUrl(target);
  }

  private void reconnect() {
    rendererLost = false;
    hideError();
    if (web == null) {
      attachWebView(false);
      return;
    }
    loadPage(pageUrl());
  }

  // ---------------------------------------------------------------- 页面回调

  private final class Client extends WebViewClient {

    @Override
    public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
      return route(request.getUrl().toString());
    }

    @Override
    public void onPageStarted(WebView view, String url, android.graphics.Bitmap icon) {
      session.advanceGeneration();
      session.beginLoad(url, session.getGeneration());
      if (ZcodeWebScripts.isAllowedOrigin(url)) {
        showProgress(true);
        hideError();
      }
    }

    @Override
    public void onPageFinished(WebView view, String url) {
      showProgress(false);
      if (ZcodeWebScripts.isAllowedOrigin(url)) {
        session.markReady(url, session.getGeneration());
        hideError();
        pushIme();
      } else if (ZcodeWebSession.isAuthHost(url)) {
        // 登录页仍在进行，不改页面状态，等回到 ZCode 自己的来源再判定。
        session.beginLoad(url, session.getGeneration());
      }
    }

    @Override
    public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
      if (!request.isForMainFrame()) return;
      int code = error == null ? -1 : error.getErrorCode();
      String reason = error == null ? "" : String.valueOf(error.getDescription());
      if (code == ERROR_CONNECT || code == ERROR_HOST_LOOKUP || code == ERROR_TIMEOUT) {
        session.markServiceLost(reason, session.getGeneration());
        showError(
            UiText.choose(
                "ZCode 本地服务没有响应，可能已经退出。",
                "The local ZCode service is not responding. It may have stopped."));
      } else {
        session.markFailed(reason, session.getGeneration());
        showError(UiText.choose("页面加载失败。", "The page failed to load."));
      }
      showProgress(false);
    }

    @Override
    public void onReceivedHttpError(
        WebView view, WebResourceRequest request, WebResourceResponse response) {
      if (!request.isForMainFrame()) return;
      int status = response == null ? 0 : response.getStatusCode();
      if (status >= 500) {
        session.markServiceLost("HTTP " + status, session.getGeneration());
        showError(
            UiText.choose(
                "ZCode 服务返回错误，页面不可用。",
                "The ZCode service returned an error and the page is unavailable."));
      }
    }

    @Override
    public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
      rendererLost = true;
      session.markServiceLost("renderer", session.getGeneration());
      if (view != null) {
        ViewGroup parent = (ViewGroup) view.getParent();
        if (parent != null) parent.removeView(view);
        destroyWeb(view);
      }
      if (web == view) web = null;
      showProgress(false);
      showError(
          UiText.choose(
              "渲染进程被系统回收，需要重新打开页面。", "The renderer was reclaimed by the system. Reopen the page."));
      return true;
    }

    @Override
    public void doUpdateVisitedHistory(WebView view, String url, boolean reload) {
      if (ZcodeWebScripts.isAllowedOrigin(url)) {
        session.markReady(url, session.getGeneration());
      }
    }
  }

  /** 只允许 ZCode 自己的来源和登录域名留在 WebView；其余交给系统浏览器。 */
  private boolean route(String url) {
    if (url == null) return true;
    if (ZcodeWebScripts.isAllowedOrigin(url)) return false;
    if (ZcodeWebSession.isAuthHost(url)) {
      // OAuth 登录页必须在 WebView 内完成；zcode:// 只是"打开桌面 App"的便利链接，
      // 授权结果由 ZCode 服务端轮询取得，这里拦截掉即可，不让系统报协议错误。
      return url.toLowerCase(java.util.Locale.ROOT).startsWith("zcode://");
    }
    try {
      startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
    } catch (ActivityNotFoundException ignored) {
      // 没有浏览器可接管时留在当前页面，不弹崩溃。
    }
    return true;
  }

  private final class Chrome extends WebChromeClient {

    @Override
    public void onProgressChanged(WebView view, int newProgress) {
      if (newProgress >= 100) {
        showProgress(false);
      } else if (progress.getVisibility() != View.VISIBLE) {
        showProgress(true);
      }
    }

    @Override
    public boolean onCreateWindow(
        WebView view, boolean isDialog, boolean isUserGesture, Message resultMsg) {
      // 登录页用 window.open 打开；放进同一个 WebView，返回键可以回到 ZCode。
      WebView.WebViewTransport transport = (WebView.WebViewTransport) resultMsg.obj;
      transport.setWebView(view);
      resultMsg.sendToTarget();
      return true;
    }

    @Override
    public boolean onShowFileChooser(
        WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
      cancelFileCallback();
      fileCallback = callback;
      Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
      intent.addCategory(Intent.CATEGORY_OPENABLE);
      intent.setType("*/*");
      String[] accept = params == null ? null : params.getAcceptTypes();
      List<String> mimes = new ArrayList<>();
      if (accept != null) {
        for (String item : accept) {
          if (item != null && item.contains("/")) mimes.add(item);
        }
      }
      if (!mimes.isEmpty()) {
        intent.putExtra(Intent.EXTRA_MIME_TYPES, mimes.toArray(new String[0]));
        intent.setType(mimes.get(0));
      }
      if (params != null && params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) {
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
      }
      try {
        startActivityForResult(intent, REQ_FILE);
        return true;
      } catch (ActivityNotFoundException missing) {
        cancelFileCallback();
        return false;
      }
    }
  }

  // ---------------------------------------------------------------- 文件与下载

  @Override
  protected void onActivityResult(int requestCode, int resultCode, Intent data) {
    super.onActivityResult(requestCode, resultCode, data);
    if (requestCode == REQ_FILE) {
      deliverFiles(resultCode, data);
      return;
    }
    if (requestCode == REQ_SAVE) {
      savePicked(resultCode, data);
    }
  }

  private void deliverFiles(int resultCode, Intent data) {
    ValueCallback<Uri[]> callback = fileCallback;
    fileCallback = null;
    if (callback == null) return;
    if (resultCode != RESULT_OK || data == null) {
      callback.onReceiveValue(null);
      return;
    }
    List<Uri> uris = new ArrayList<>();
    if (data.getClipData() != null) {
      for (int i = 0; i < data.getClipData().getItemCount(); i++) {
        Uri uri = data.getClipData().getItemAt(i).getUri();
        if (uri != null) uris.add(uri);
      }
    } else if (data.getData() != null) {
      uris.add(data.getData());
    }
    callback.onReceiveValue(uris.isEmpty() ? null : uris.toArray(new Uri[0]));
  }

  private void cancelFileCallback() {
    if (fileCallback != null) {
      fileCallback.onReceiveValue(null);
      fileCallback = null;
    }
  }

  private void onDownloadRequested(
      String url, String userAgent, String contentDisposition, String mimeType, long size) {
    if (!ZcodeWebSession.isZcodeUrl(url)) return;
    pendingUrl = url;
    pendingMime = mimeType == null || mimeType.isEmpty() ? "application/octet-stream" : mimeType;
    pendingName = fileName(contentDisposition, url);
    pendingBlob = null;
    requestSaveTarget(pendingName, pendingMime);
  }

  private void requestSaveTarget(String name, String mime) {
    if (saveInFlight) return;
    saveInFlight = true;
    Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
    intent.addCategory(Intent.CATEGORY_OPENABLE);
    intent.setType(mime == null || mime.isEmpty() ? "application/octet-stream" : mime);
    if (name != null && !name.isEmpty()) intent.putExtra(Intent.EXTRA_TITLE, name);
    try {
      startActivityForResult(intent, REQ_SAVE);
    } catch (ActivityNotFoundException missing) {
      saveInFlight = false;
      toast(UiText.choose("没有可用的保存位置。", "No app can save this file."));
    }
  }

  private void savePicked(int resultCode, Intent data) {
    saveInFlight = false;
    Uri target = data == null ? null : data.getData();
    if (resultCode != RESULT_OK || target == null) {
      pendingUrl = null;
      clearBlob();
      return;
    }
    String url = pendingUrl;
    File blob = pendingBlob;
    pendingUrl = null;
    pendingBlob = null;
    new Thread(
            () -> {
              boolean ok = blob != null ? copyFile(blob, target) : copyUrl(url, target);
              if (blob != null) blob.delete();
              toast(
                  ok
                      ? UiText.choose("文件已保存。", "File saved.")
                      : UiText.choose("保存失败。", "Could not save the file."));
            },
            "zcode-save")
        .start();
  }

  /** 只从 ZCode 本地服务取数据；不跟外部重定向到别的站点。 */
  private boolean copyUrl(String url, Uri target) {
    if (url == null || !ZcodeWebSession.isZcodeUrl(url)) return false;
    try {
      HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
      conn.setConnectTimeout(15_000);
      conn.setReadTimeout(30_000);
      // 只带 ZCode 自己 Profile 的 Cookie；读不到就不带，绝不借用 DSH 的会话。
      CookieManager manager = cookies != null ? cookies : CookieManager.getInstance();
      String cookie = manager.getCookie(url);
      if (cookie != null && !cookie.isEmpty()) conn.setRequestProperty("Cookie", cookie);
      conn.connect();
      if (conn.getResponseCode() != 200) return false;
      try (InputStream in = conn.getInputStream();
          OutputStream out = getContentResolver().openOutputStream(target)) {
        if (out == null) return false;
        byte[] buffer = new byte[64 * 1024];
        int read;
        while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
      }
      conn.disconnect();
      return true;
    } catch (Exception failed) {
      return false;
    }
  }

  private boolean copyFile(File source, Uri target) {
    try (InputStream in = new java.io.FileInputStream(source);
        OutputStream out = getContentResolver().openOutputStream(target)) {
      if (out == null) return false;
      byte[] buffer = new byte[64 * 1024];
      int read;
      while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
      return true;
    } catch (Exception failed) {
      return false;
    }
  }

  private void clearBlob() {
    if (pendingBlob != null) pendingBlob.delete();
    pendingBlob = null;
  }

  static String fileName(String contentDisposition, String url) {
    String name = "";
    if (contentDisposition != null) {
      int index = contentDisposition.toLowerCase(java.util.Locale.ROOT).indexOf("filename=");
      if (index >= 0) {
        name = contentDisposition.substring(index + 9).trim();
        if (name.startsWith("\"") && name.endsWith("\"") && name.length() > 1) {
          name = name.substring(1, name.length() - 1);
        }
      }
    }
    if (name.isEmpty() && url != null) {
      int slash = url.lastIndexOf('/');
      if (slash >= 0 && slash < url.length() - 1) {
        name = url.substring(slash + 1);
        int query = name.indexOf('?');
        if (query >= 0) name = name.substring(0, query);
      }
    }
    return name.isEmpty() ? "zcode-file" : name;
  }

  // ---------------------------------------------------------------- 页面消息

  private void onPageMessage(
      WebView view,
      WebMessageCompat message,
      Uri sourceOrigin,
      boolean isMainFrame,
      JavaScriptReplyProxy replyProxy) {
    if (message == null || message.getData() == null) return;
    if (!ZcodeWebScripts.isAllowedOrigin(String.valueOf(sourceOrigin))) return;
    try {
      JSONObject payload = new JSONObject(message.getData());
      String type = payload.optString("type");
      if ("drawer".equals(type)) {
        drawerOpen = payload.optBoolean("open");
        return;
      }
      if ("blob-download".equals(type)) {
        onBlobDownload(payload);
      }
    } catch (Exception ignored) {
      // 页面消息只用于诊断和下载，解析失败不影响页面本身。
    }
  }

  private void onBlobDownload(JSONObject payload) {
    if (!"ok".equals(payload.optString("status"))) {
      toast(UiText.choose("文件导出失败。", "Could not export the file."));
      return;
    }
    String encoded = payload.optString("data");
    if (encoded.isEmpty()) return;
    try {
      byte[] bytes = Base64.decode(encoded, Base64.DEFAULT);
      File temp = new File(getCacheDir(), "zcode-download.bin");
      try (FileOutputStream out = new FileOutputStream(temp)) {
        out.write(bytes);
      }
      clearBlob();
      pendingBlob = temp;
      pendingUrl = null;
      pendingMime = payload.optString("mime", "application/octet-stream");
      pendingName = payload.optString("name", "zcode-file");
      requestSaveTarget(pendingName, pendingMime);
    } catch (Exception failed) {
      clearBlob();
      toast(UiText.choose("文件导出失败。", "Could not export the file."));
    }
  }

  // ---------------------------------------------------------------- 状态与工具

  private void applyIme(int height) {
    boolean changed = height != lastIme;
    lastIme = height;
    if (changed) pushIme();
  }

  /** 键盘高度只在真的变化时下发；页面重建后补发一次，避免状态过期。 */
  private void pushIme() {
    if (web == null) return;
    web.evaluateJavascript(ZcodeWebScripts.imeScript(dpToCss(lastIme)), null);
  }

  /** 原生像素 → CSS 像素，避免高密度屏上键盘高度被放大一倍。 */
  private int dpToCss(int px) {
    float density = getResources().getDisplayMetrics().density;
    if (density <= 0f) return px;
    return Math.round(px / density);
  }

  private void closeDrawer() {
    drawerOpen = false;
    if (web != null) web.evaluateJavascript(ZcodeWebScripts.closeDrawerScript(), null);
  }

  private void showProgress(boolean visible) {
    if (progress == null) return;
    progress.setVisibility(visible ? View.VISIBLE : View.GONE);
  }

  private void showError(String detail) {
    if (errorPane == null) return;
    errorText.setText(detail);
    errorPane.setVisibility(View.VISIBLE);
  }

  private void hideError() {
    if (errorPane == null) return;
    errorPane.setVisibility(View.GONE);
  }

  private void toast(String text) {
    main.post(
        () -> {
          if (isFinishing() || isDestroyed()) return;
          android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_SHORT).show();
        });
  }

  private void destroyWeb(WebView view) {
    try {
      view.stopLoading();
      view.setWebChromeClient(null);
      view.setWebViewClient(null);
      view.loadUrl("about:blank");
      view.destroy();
    } catch (Throwable ignored) {
      // WebView 已经不可用时销毁会抛异常，忽略即可。
    }
  }

  private FrameLayout.LayoutParams match() {
    return new FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
  }

  private LinearLayout.LayoutParams matchWrap() {
    return new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
  }

  private int dp(int value) {
    return Math.round(value * getResources().getDisplayMetrics().density);
  }
}
