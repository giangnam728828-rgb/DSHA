package com.deepseekharness.app.ui;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import com.deepseekharness.app.util.UiText;

/**
 * ZCode 入口页：确认共享环境可用、运行时就绪、3030 页面真的能访问，然后进入 ZCode 自己的页面。
 *
 * <p>刻意不碰 DSH 的启动目标与页面路由：ZCode 是并行的第二个工作台，互不影响。所有重活都在
 * 后台线程，主线程只更新这一个页面的文案，失败时把真实输出原样展示，不吞错误。
 */
public final class ZcodeActivity extends Activity {

  /** 与 ZcodeRuntime 共用的端口；ZcodeWebActivity 直接指向它。 */
  static final int PORT = 3030;

  private final Handler main = new Handler(Looper.getMainLooper());
  private TextView status;
  private TextView detail;
  private ProgressBar bar;
  private Button retry;
  private volatile boolean working;

  public static Intent intent(Context ctx) {
    return new Intent(ctx, ZcodeActivity.class);
  }

  @Override
  protected void onCreate(Bundle saved) {
    super.onCreate(saved);
    setContentView(buildUi());
    begin();
  }

  @Override
  protected void onDestroy() {
    working = false;
    super.onDestroy();
  }

  private View buildUi() {
    int pad = dp(24);
    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setGravity(Gravity.CENTER);
    root.setPadding(pad, pad, pad, pad);
    root.setBackgroundColor(Color.parseColor("#101419"));

    TextView title = new TextView(this);
    title.setText("ZCode");
    title.setTextColor(Color.parseColor("#E9ECF1"));
    title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 30);
    title.setTypeface(Typeface.DEFAULT_BOLD);
    title.setGravity(Gravity.CENTER);
    root.addView(title, matchWrap());

    TextView sub = new TextView(this);
    sub.setText(
        UiText.choose(
            "桌面版工作台 · 独立于 DeepSeek 运行", "Desktop workbench, runs independently of DeepSeek"));
    sub.setTextColor(Color.parseColor("#8A93A0"));
    sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
    sub.setGravity(Gravity.CENTER);
    LinearLayout.LayoutParams subLp = matchWrap();
    subLp.topMargin = dp(6);
    root.addView(sub, subLp);

    bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
    bar.setIndeterminate(true);
    LinearLayout.LayoutParams barLp = matchWrap();
    barLp.topMargin = dp(28);
    root.addView(bar, barLp);

    status = new TextView(this);
    status.setTextColor(Color.parseColor("#C9D1DB"));
    status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
    status.setGravity(Gravity.CENTER);
    LinearLayout.LayoutParams stLp = matchWrap();
    stLp.topMargin = dp(16);
    root.addView(status, stLp);

    ScrollView scroll = new ScrollView(this);
    LinearLayout.LayoutParams scrollLp =
        new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(160));
    scrollLp.topMargin = dp(14);
    detail = new TextView(this);
    detail.setTextColor(Color.parseColor("#6F7885"));
    detail.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
    detail.setTypeface(Typeface.MONOSPACE);
    detail.setVisibility(View.GONE);
    scroll.addView(detail);
    root.addView(scroll, scrollLp);

    retry = new Button(this);
    retry.setText(UiText.choose("重试", "Retry"));
    retry.setVisibility(View.GONE);
    retry.setOnClickListener(v -> begin());
    LinearLayout.LayoutParams rLp =
        new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    rLp.topMargin = dp(12);
    root.addView(retry, rLp);

    return root;
  }

  private void begin() {
    if (working) return;
    working = true;
    runOnUiThread(
        () -> {
          bar.setVisibility(View.VISIBLE);
          retry.setVisibility(View.GONE);
          detail.setVisibility(View.GONE);
          status.setText(
              UiText.choose("正在检查共享 Ubuntu 环境…", "Checking the shared Ubuntu environment…"));
        });
    new Thread(
            () -> {
              // 顺序固定：先确认共享 Guest 可用、没有并发维护，再谈安装和启动。
              // 以前是"装完、启动完才发现 Guest 不可用"，用户白等几分钟才看到错误。
              String blocker = environmentBlocker();
              if (blocker != null) {
                fail(blocker);
                working = false;
                return;
              }
              status(UiText.choose("环境就绪，正在准备 ZCode…", "Environment ready. Preparing ZCode…"));
              String log = ZcodeRuntime.prepare(this, stage -> status(stage));
              if (!isFinishing() && !isDestroyed()) {
                if (log == null) {
                  status(UiText.choose("正在打开 ZCode…", "Opening ZCode…"));
                  startActivity(ZcodeWebActivity.intent(this));
                  finish();
                } else {
                  fail(log);
                }
              }
              working = false;
            },
            "zcode-bringup")
        .start();
  }

  /**
   * 返回阻断原因；null 表示可以继续。
   *
   * <p>只看共享 Guest 的状态，不看 DSH 的聊天 Web 服务：ZCode 依赖的是环境，不是 DSH 的
   * 页面身份。维护进行中也不允许并发启动，避免和备份/升级抢同一套 rootfs。
   */
  private String environmentBlocker() {
    try {
      com.deepseekharness.app.runtime.ProotBootstrap boot =
          new com.deepseekharness.app.runtime.ProotBootstrap(this, false);
      if (!boot.isEnvironmentInstalled() || !boot.isEnvironmentReady()) {
        return UiText.choose(
            "共享 Ubuntu 环境还没有准备好。请先回到首页启动一次 DeepSeek，等基础环境安装完成后再打开 ZCode。",
            "The shared Ubuntu environment is not ready. Start DeepSeek once on the home screen, wait for it to install, then open ZCode again.");
      }
      if (com.deepseekharness.app.core.MaintenanceCoordinator.isEnvironmentTaskBusy()) {
        return UiText.choose(
            "基础环境正在维护（安装、备份或升级），暂时不能启动 ZCode。请等这次维护结束后重试。",
            "The base environment is being maintained. Wait for it to finish, then retry.");
      }
      if (com.deepseekharness.app.core.EnvironmentAccess.needsRecovery(
          com.deepseekharness.app.core.HarnessController.get(this))) {
        return UiText.choose(
            "DSH 的运行环境需要恢复。请先回到首页完成一次环境恢复，再打开 ZCode。",
            "The DSH runtime needs recovery. Finish a recovery on the home screen, then open ZCode.");
      }
    } catch (Throwable unknown) {
      // 取不到状态时不阻断用户：真正的原因会由下面的启动日志原样报出来。
      return null;
    }
    return null;
  }

  private void status(String text) {
    main.post(
        () -> {
          if (status != null) status.setText(text);
        });
  }

  private void fail(String output) {
    main.post(
        () -> {
          bar.setVisibility(View.GONE);
          status.setText(UiText.choose("ZCode 没有启动成功", "ZCode failed to start"));
          detail.setText(output);
          detail.setVisibility(View.VISIBLE);
          retry.setVisibility(View.VISIBLE);
        });
  }

  private LinearLayout.LayoutParams matchWrap() {
    return new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
  }

  private int dp(int value) {
    return Math.round(value * getResources().getDisplayMetrics().density);
  }
}
