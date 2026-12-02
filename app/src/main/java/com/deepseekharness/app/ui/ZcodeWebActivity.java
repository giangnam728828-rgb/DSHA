package com.deepseekharness.app.ui;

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
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.ConsoleMessage;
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

import androidx.activity.ComponentActivity;
import androidx.activity.OnBackPressedCallback;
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
import com.deepseekharness.app.zcode.ZcodeBridge;
import com.deepseekharness.app.zcode.ZcodeFileLog;
import com.deepseekharness.app.zcode.ZcodeFileName;
import com.deepseekharness.app.zcode.ZcodeLocalHost;
import com.deepseekharness.app.zcode.ZcodeNavPolicy;
import com.deepseekharness.app.zcode.ZcodeRuntimeManager;
import com.deepseekharness.app.zcode.ZcodeRuntimeState;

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
public final class ZcodeWebActivity extends ComponentActivity {

  private static final String STATE_URL = "zcode.state.url";
  private static final String STATE_PHASE = "zcode.state.phase";

  private static final int REQ_FILE = 9101;
  private static final int REQ_SAVE = 9102;
  private static final int REQ_WORKSPACE = 9103;

  /** 单次最多选 10 个文件，总量 512 MiB；超出直接拒绝并提示，不静默截断。 */
  private static final int MAX_UPLOAD_FILES = 10;

  private static final long MAX_UPLOAD_BYTES = 512L * 1024 * 1024;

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

  private ZcodeRuntimeManager runtime;
  private ZcodeBridge bridge;
  private ZcodeFileLog webLog;
  private int rendererRecoveries;

  /** Console 落盘预算：诊断行本身不能变成新的卡顿源。按秒计数，超了直接丢。 */
  private static final int CONSOLE_LINES_PER_SECOND = 20;

  private static final int CONSOLE_MAX_CHARS = 1200;

  private long consoleWindowSecond;
  private int consoleLines;

  /** 用户刚换过项目目录：服务重启到 READY 后必须强制重载，页面才会用新的 server-info。 */
  private boolean reloadAfterWorkspaceChange;

  /** 运行时状态监听：恢复成功后自动把页面接回来，不需要用户再点一次。 */
  private final ZcodeRuntimeManager.Listener runtimeListener =
      (previous, state, detail) ->
          main.post(
              () -> {
                if (state != ZcodeRuntimeState.READY || web == null) return;
                if (reloadAfterWorkspaceChange) {
                  reloadAfterWorkspaceChange = false;
                  loadPage(pageUrl());
                  return;
                }
                if (errorPane != null && errorPane.getVisibility() == View.VISIBLE) {
                  rendererLost = false;
                  hideError();
                  loadPage(pageUrl());
                }
              });

  public static Intent intent(Context ctx) {
    return new Intent(ctx, ZcodeWebActivity.class);
  }

  @Override
  protected void onCreate(Bundle saved) {
    super.onCreate(saved);
    session = new ZcodeWebSession();
    runtime = ZcodeRuntimeManager.from(this);
    bridge = new ZcodeBridge(new BridgeHost());
    webLog = new ZcodeFileLog(this);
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
    installBackHandler();
    attachWebView(saved != null);
    runtime.addListener(runtimeListener);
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
      if (runtime != null) runtime.refresh();
      showError(
          UiText.choose(
              "ZCode 页面已断开，需要重新连接。", "The ZCode page was disconnected. Reconnect to continue."));
    }
  }

  @Override
  protected void onDestroy() {
    if (runtime != null) runtime.removeListener(runtimeListener);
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

  /**
   * 返回先收抽屉、再退页面历史，最后才交给系统。
   *
   * <p>清单里 {@code enableOnBackInvokedCallback} 已开启，API 33+ 不会回调
   * {@code onBackPressed}，所以统一走 AndroidX 的返回分发器；最后一跳把回调关掉再分发，
   * 避免再次进入自己。
   */
  private void installBackHandler() {
    getOnBackPressedDispatcher()
        .addCallback(
            this,
            new OnBackPressedCallback(true) {
              @Override
              public void handleOnBackPressed() {
                if (stepBack()) return;
                setEnabled(false);
                getOnBackPressedDispatcher().onBackPressed();
              }
            });
  }

  private boolean stepBack() {
    if (drawerOpen) {
      closeDrawer();
      return true;
    }
    if (web != null && web.canGoBack()) {
      web.goBack();
      return true;
    }
    return false;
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

    Button stopService = new Button(this);
    stopService.setText(UiText.choose("停止 ZCode 服务", "Stop ZCode service"));
    stopService.setOnClickListener(
        v -> {
          if (runtime == null) return;
          runtime.stop();
          toast(UiText.choose("正在停止 ZCode 服务…", "Stopping the ZCode service…"));
        });
    LinearLayout.LayoutParams stopLp =
        new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    stopLp.topMargin = dp(4);
    errorPane.addView(stopService, stopLp);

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
    if (runtime != null && !runtime.state().isServing()) {
      // 后端确实停了：交给 Runtime 走完整启动流程，页面等 READY 再自动接回。
      showProgress(true);
      runtime.start();
      return;
    }
    if (web == null) {
      attachWebView(false);
      return;
    }
    loadPage(pageUrl());
  }

  /** 渲染层恢复：用同一个独立 Profile 重建 WebView，再加载最近一次有效页面。 */
  private void recoverRenderer() {
    if (isFinishing() || isDestroyed()) return;
    rendererLost = false;
    hideError();
    attachWebView(false);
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
        // 先让运行时核对：页面坏了但服务还在时只重载页面，服务真退出才走恢复。
        if (runtime != null) runtime.recover("page-load");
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
      // 渲染进程退出只是页面层故障：Runtime 和 Node 进程都还在，不能因此重启后端。
      rendererLost = true;
      session.markServiceLost("renderer", session.getGeneration());
      if (view != null) {
        ViewGroup parent = (ViewGroup) view.getParent();
        if (parent != null) parent.removeView(view);
        destroyWeb(view);
      }
      if (web == view) web = null;
      showProgress(false);
      if (rendererRecoveries < 2) {
        rendererRecoveries++;
        toast(UiText.choose("渲染进程被回收，正在恢复页面…", "Renderer was reclaimed. Restoring the page…"));
        main.postDelayed(ZcodeWebActivity.this::recoverRenderer, 300);
      } else {
        showError(
            UiText.choose(
                "渲染进程多次被系统回收，页面无法自动恢复。",
                "The renderer was reclaimed repeatedly; the page cannot recover automatically."));
      }
      return true;
    }

    @Override
    public void doUpdateVisitedHistory(WebView view, String url, boolean reload) {
      if (ZcodeWebScripts.isAllowedOrigin(url)) {
        session.markReady(url, session.getGeneration());
      }
    }
  }

  /** 只允许 ZCode 自己的来源和登录域名留在 WebView；明文外站与未知 scheme 直接拒绝。 */
  private boolean route(String url) {
    if (url == null) return true;
    switch (ZcodeNavPolicy.decide(url)) {
      case WEBVIEW:
        return false;
      case EXTERNAL:
        openExternal(url);
        return true;
      default:
        // 包括 zcode://、file://、未知 scheme：不跳转，也不交给系统执行。
        return true;
    }
  }

  private void openExternal(String url) {
    try {
      startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
    } catch (ActivityNotFoundException ignored) {
      // 没有浏览器可接管时留在当前页面，不弹崩溃。
    }
  }

  private final class Chrome extends WebChromeClient {

    /**
     * 把页面 Console 接进 ZCode 运行日志。
     *
     * <p>只落两类：注入脚本产出的诊断行（{@code [dsha-zc] …}，参数已在页面里序列化成单行）和
     * ERROR 级别。其余 console.log 不落盘——ZCode 前端调试输出量很大，全收会把日志冲光，
     * 反而看不到真正有用的那几行。返回 {@code false} 让系统继续按默认方式输出到 logcat。
     */
    @Override
    public boolean onConsoleMessage(ConsoleMessage message) {
      if (message == null) return false;
      try {
        String text = message.message();
        if (text == null || text.isEmpty()) return false;
        boolean diagnostic = text.startsWith(ZcodeWebScripts.DIAGNOSTIC_PREFIX);
        boolean severe = message.messageLevel() == ConsoleMessage.MessageLevel.ERROR;
        if (!diagnostic && !severe) return false;
        long second = System.currentTimeMillis() / 1000L;
        if (second != consoleWindowSecond) {
          consoleWindowSecond = second;
          consoleLines = 0;
        }
        if (consoleLines >= CONSOLE_LINES_PER_SECOND) return false;
        consoleLines++;
        String clipped =
            text.length() > CONSOLE_MAX_CHARS ? text.substring(0, CONSOLE_MAX_CHARS) + "…" : text;
        if (webLog != null) {
          webLog.event(
              "WEB_CONSOLE",
              message.messageLevel()
                  + " "
                  + message.sourceId()
                  + ":"
                  + message.lineNumber()
                  + " "
                  + clipped);
        }
      } catch (RuntimeException ignored) {
        // 日志本身不能影响页面。
      }
      return false;
    }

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
      return;
    }
    if (requestCode == REQ_WORKSPACE) {
      applyWorkspace(resultCode, data);
    }
  }

  /**
   * 用户选完项目目录：写入本机身份存储，重启服务让 {@code ZCODE_WORKSPACE} 生效。
   *
   * <p>不在此处直接改 WebView 状态：新的 {@code /api/server-info} 只有在服务重启后才会返回新
   * {@code workspaces[0].path}，提前重载页面只会拿到旧值。重启完成由运行时监听统一触发重载。
   */
  private void applyWorkspace(int resultCode, Intent data) {
    if (resultCode != RESULT_OK || data == null) return;
    String path = data.getStringExtra(ZcodeWorkspacePickerActivity.EXTRA_PATH);
    if (path == null || !ZcodeLocalHost.setWorkspace(this, path)) {
      toast(
          UiText.choose(
              "这个目录不能作为项目目录，请换一个。", "That folder cannot be the project directory."));
      return;
    }
    if (runtime == null) return;
    reloadAfterWorkspaceChange = true;
    toast(
        UiText.choose(
            "项目目录已设为 " + path + "，正在重启 ZCode 服务…",
            "Workspace set to " + path + "; restarting ZCode…"));
    runtime.restart();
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
        if (uri != null && !uris.contains(uri)) uris.add(uri);
      }
    } else if (data.getData() != null) {
      uris.add(data.getData());
    }
    if (uris.size() > MAX_UPLOAD_FILES) {
      toast(
          String.format(
              java.util.Locale.ROOT,
              UiText.choose("一次最多选择 %s 个文件。", "Select at most %s files."),
              MAX_UPLOAD_FILES));
      callback.onReceiveValue(null);
      return;
    }
    long total = 0;
    for (Uri uri : uris) {
      long size = sizeOf(uri);
      if (size > 0) total += size;
      if (total > MAX_UPLOAD_BYTES) {
        toast(UiText.choose("所选文件超过 512MB，请分批上传。", "Selection exceeds 512MB; upload in batches."));
        callback.onReceiveValue(null);
        return;
      }
    }
    callback.onReceiveValue(uris.isEmpty() ? null : uris.toArray(new Uri[0]));
  }

  /** 只查询系统给的 SIZE 列；查不到就当未知，不尝试把 content URI 转成真实路径。 */
  private long sizeOf(Uri uri) {
    try (android.database.Cursor cursor =
        getContentResolver()
            .query(uri, new String[] {android.provider.OpenableColumns.SIZE}, null, null, null)) {
      if (cursor != null && cursor.moveToFirst()) {
        int column = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE);
        if (column >= 0 && !cursor.isNull(column)) return cursor.getLong(column);
      }
    } catch (RuntimeException ignored) {
      // 提供方不返回 SIZE 时按未知处理；WebView 仍会按流读取。
    }
    return 0;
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
    String name = pendingName;
    String mime = pendingMime;
    pendingUrl = null;
    pendingBlob = null;
    new Thread(
            () -> {
              boolean ok = blob != null ? copyFile(blob, target) : copyUrl(url, target);
              if (blob != null) blob.delete();
              main.post(
                  () -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (!ok) {
                      toast(UiText.choose("保存失败。", "Could not save the file."));
                      return;
                    }
                    offerOpenOrShare(target, name, mime);
                  });
            },
            "zcode-save")
        .start();
  }

  /** 保存成功后给出"打开 / 分享"两个出口；都走系统授权，不复制到应用私有目录。 */
  private void offerOpenOrShare(Uri target, String name, String mime) {
    String type = mime == null || mime.isEmpty() ? "application/octet-stream" : mime;
    new android.app.AlertDialog.Builder(this)
        .setTitle(name == null ? "ZCode" : name)
        .setMessage(UiText.choose("文件已保存。", "File saved."))
        .setPositiveButton(
            UiText.choose("打开", "Open"),
            (dialog, which) -> {
              try {
                startActivity(
                    new Intent(Intent.ACTION_VIEW)
                        .setDataAndType(target, type)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
              } catch (ActivityNotFoundException noViewer) {
                toast(UiText.choose("没有可以打开该文件的应用。", "No app can open this file."));
              }
            })
        .setNeutralButton(
            UiText.choose("分享", "Share"),
            (dialog, which) -> {
              Intent send =
                  new Intent(Intent.ACTION_SEND)
                      .setType(type)
                      .putExtra(Intent.EXTRA_STREAM, target)
                      .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
              try {
                startActivity(Intent.createChooser(send, UiText.choose("分享文件", "Share file")));
              } catch (ActivityNotFoundException noTarget) {
                toast(UiText.choose("没有可以分享的应用。", "No app can share this file."));
              }
            })
        .setNegativeButton(UiText.choose("关闭", "Close"), null)
        .show();
  }

  /** 只从 ZCode 本地服务取数据；同源重定向最多跟三次，跨源一律失败。 */
  private boolean copyUrl(String url, Uri target) {
    String current = url;
    for (int hop = 0; hop < 4 && current != null; hop++) {
      if (!ZcodeWebSession.isZcodeUrl(current)) return false;
      HttpURLConnection conn = null;
      try {
        conn = (HttpURLConnection) new URL(current).openConnection();
        conn.setConnectTimeout(15_000);
        conn.setReadTimeout(30_000);
        // 手动处理重定向：只允许回到 ZCode 自己的来源，避免被导到外部站点。
        conn.setInstanceFollowRedirects(false);
        // 只带 ZCode 自己 Profile 的 Cookie；读不到就不带，绝不借用 DSH 的会话。
        CookieManager manager = cookies != null ? cookies : CookieManager.getInstance();
        String cookie = manager.getCookie(current);
        if (cookie != null && !cookie.isEmpty()) conn.setRequestProperty("Cookie", cookie);
        int status = conn.getResponseCode();
        if (status >= 300 && status < 400) {
          String location = conn.getHeaderField("Location");
          conn.disconnect();
          if (location == null) return false;
          current = new URL(new URL(current), location).toString();
          continue;
        }
        if (status != 200) return false;
        try (InputStream in = conn.getInputStream();
            OutputStream out = getContentResolver().openOutputStream(target)) {
          if (out == null) return false;
          byte[] buffer = new byte[64 * 1024];
          int read;
          while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
        }
        return true;
      } catch (Exception failed) {
        return false;
      } finally {
        if (conn != null) conn.disconnect();
      }
    }
    return false;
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

  /** 网页给的文件名只作建议：先净化成纯文件名，再交给系统保存对话框。 */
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
    return ZcodeFileName.sanitize(name.isEmpty() ? "zcode-file" : name);
  }

  // ---------------------------------------------------------------- 页面消息

  private void onPageMessage(
      WebView view,
      WebMessageCompat message,
      Uri sourceOrigin,
      boolean isMainFrame,
      JavaScriptReplyProxy replyProxy) {
    if (message == null || message.getData() == null) return;
    boolean allowed = ZcodeWebScripts.isAllowedOrigin(String.valueOf(sourceOrigin));
    bridge.handle(message.getData(), isMainFrame, allowed);
  }

  /** 桥接宿主：只转发已校验的动作，不在这里再做解析。 */
  private final class BridgeHost implements ZcodeBridge.Host {
    @Override
    public void onDrawer(boolean open) {
      drawerOpen = open;
    }

    @Override
    public void onShare(String text, String title) {
      Intent send =
          new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text);
      if (title != null && !title.isEmpty()) send.putExtra(Intent.EXTRA_SUBJECT, title);
      try {
        startActivity(Intent.createChooser(send, UiText.choose("分享", "Share")));
      } catch (ActivityNotFoundException noTarget) {
        toast(UiText.choose("没有可以分享的应用。", "No app can share this text."));
      }
    }

    @Override
    public void onOpenExternal(String url) {
      openExternal(url);
    }

    @Override
    public boolean onSaveDownload(String name, String mime, byte[] data) {
      if (saveInFlight) return false;
      try {
        File temp = new File(getCacheDir(), "zcode-dl-" + System.currentTimeMillis() + ".bin");
        try (FileOutputStream out = new FileOutputStream(temp)) {
          out.write(data);
        }
        clearBlob();
        pendingBlob = temp;
        pendingUrl = null;
        pendingMime = mime;
        pendingName = name;
        requestSaveTarget(name, mime);
        return true;
      } catch (Exception failed) {
        clearBlob();
        return false;
      }
    }

    @Override
    public void onAdapter(String status, String version) {
      if (!"ok".equals(status)) {
        android.util.Log.w("ZcodeWeb", "mobile adapter status=" + status + " version=" + version);
      }
    }

    @Override
    public void onAuthComplete() {
      // 登录页回到 ZCode 来源时，页面自己会刷新；这里只补一次当前页面状态。
      if (web != null && ZcodeWebSession.isZcodeUrl(web.getUrl()))
        session.markReady(web.getUrl(), session.getGeneration());
    }

    @Override
    public void onPickWorkspace() {
      // 路径只能由原生选择器写入，页面传什么都不采纳。
      startActivityForResult(ZcodeWorkspacePickerActivity.intent(ZcodeWebActivity.this), REQ_WORKSPACE);
    }

    @Override
    public void onRejected(String reason) {
      // 拒绝不改变页面，只留一条有界诊断；文件导出失败要给用户可见的提示。
      if ("TOO_LARGE".equals(reason) || "STATUS_REJECTED".equals(reason)) {
        toast(UiText.choose("文件导出失败或文件过大。", "Export failed or the file is too large."));
      }
      android.util.Log.w("ZcodeBridge", "rejected " + reason);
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
