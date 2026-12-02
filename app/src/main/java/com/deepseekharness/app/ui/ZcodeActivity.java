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
import com.deepseekharness.app.zcode.ZcodeLocalHost;
import com.deepseekharness.app.zcode.ZcodeRuntimeManager;
import com.deepseekharness.app.zcode.ZcodeRuntimeState;

/**
 * ZCode 入口页：把运行时状态显示出来。
 *
 * <p>页面本身不判断进程、不记 PID、不自己起服务：所有动作都交给 {@link ZcodeRuntimeManager}，
 * 它才是唯一权威。这里只做三件事——显示状态、触发操作、就绪后打开 ZCode 自己的页面。
 * 关掉本页不会停服务。
 */
public final class ZcodeActivity extends Activity {

  private final Handler main = new Handler(Looper.getMainLooper());
  private TextView status;
  private TextView detail;
  private ProgressBar bar;
  private Button retry;
  private Button repair;
  private Button stop;
  private Button chooseDir;

  private static final int REQ_WORKSPACE = 9301;

  private ZcodeRuntimeManager runtime;
  private boolean opened;
  private boolean listenerAttached;

  private final ZcodeRuntimeManager.Listener listener = this::onRuntimeState;

  public static Intent intent(Context ctx) {
    return new Intent(ctx, ZcodeActivity.class);
  }

  @Override
  protected void onCreate(Bundle saved) {
    super.onCreate(saved);
    setContentView(buildUi());
    runtime = ZcodeRuntimeManager.from(this);
    runtime.addListener(listener);
    listenerAttached = true;
    ZcodeRuntimeState state = runtime.state();
    render(state, runtime.detail());
    if (state == ZcodeRuntimeState.READY) {
      openPage();
    } else if (state == ZcodeRuntimeState.STOPPED) {
      // 从入口进来就是"我要用 ZCode"；已在运行或已失败时不再自动重试，避免循环。
      runtime.start();
    }
  }

  @Override
  protected void onDestroy() {
    if (listenerAttached && runtime != null) runtime.removeListener(listener);
    listenerAttached = false;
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
        new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(140));
    scrollLp.topMargin = dp(12);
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
    retry.setOnClickListener(v -> runtime.start());
    LinearLayout.LayoutParams rLp = wrap();
    rLp.topMargin = dp(10);
    root.addView(retry, rLp);

    repair = new Button(this);
    repair.setText(UiText.choose("修复运行时", "Repair runtime"));
    repair.setVisibility(View.GONE);
    repair.setOnClickListener(
        v -> {
          detail.setVisibility(View.VISIBLE);
          detail.setText(
              UiText.choose(
                  "正在修复；失败时保留原有可用安装。", "Repairing; a working install is kept if this fails."));
          runtime.repair();
        });
    LinearLayout.LayoutParams repairLp = wrap();
    repairLp.topMargin = dp(4);
    root.addView(repair, repairLp);

    stop = new Button(this);
    stop.setText(UiText.choose("停止 ZCode 服务", "Stop ZCode service"));
    stop.setVisibility(View.GONE);
    stop.setOnClickListener(v -> runtime.stop());
    LinearLayout.LayoutParams stopLp = wrap();
    stopLp.topMargin = dp(4);
    root.addView(stop, stopLp);

    /*
     * 只在"工作区不可用"时出现：用户选过的手机目录被删掉、存储授权被撤销、
     * 或目录变成只读。此时重试和修复都救不了，只有重新选目录有用。
     */
    chooseDir = new Button(this);
    chooseDir.setText(UiText.choose("重新选择项目目录", "Choose project folder"));
    chooseDir.setVisibility(View.GONE);
    chooseDir.setOnClickListener(
        v -> startActivityForResult(ZcodeWorkspacePickerActivity.intent(this), REQ_WORKSPACE));
    LinearLayout.LayoutParams chooseLp = wrap();
    chooseLp.topMargin = dp(4);
    root.addView(chooseDir, chooseLp);

    return root;
  }

  @Override
  protected void onActivityResult(int requestCode, int resultCode, Intent data) {
    super.onActivityResult(requestCode, resultCode, data);
    if (requestCode != REQ_WORKSPACE) return;
    if (resultCode != RESULT_OK || data == null) return;
    String path = data.getStringExtra(ZcodeWorkspacePickerActivity.EXTRA_PATH);
    if (path == null || !ZcodeLocalHost.setWorkspace(this, path)) {
      detail.setVisibility(View.VISIBLE);
      detail.setText(
          UiText.choose("这个目录不能作为项目目录。", "That folder cannot be the project directory."));
      return;
    }
    detail.setVisibility(View.VISIBLE);
    detail.setText(UiText.choose("正在用新目录启动…", "Starting with the new folder…"));
    runtime.start();
  }

  private void onRuntimeState(
      ZcodeRuntimeState previous, ZcodeRuntimeState state, String stateDetail) {
    main.post(
        () -> {
          if (isFinishing() || isDestroyed()) return;
          render(state, stateDetail);
          if (state == ZcodeRuntimeState.READY) openPage();
        });
  }

  private void render(ZcodeRuntimeState state, String stateDetail) {
    if (status == null) return;
    bar.setVisibility(state.isBusy() ? View.VISIBLE : View.GONE);
    status.setText(label(state));
    boolean hasDetail =
        stateDetail != null
            && !stateDetail.isEmpty()
            && (state == ZcodeRuntimeState.FAILED || state == ZcodeRuntimeState.DEGRADED);
    detail.setVisibility(hasDetail ? View.VISIBLE : View.GONE);
    if (hasDetail) detail.setText(stateDetail);
    retry.setVisibility(
        state == ZcodeRuntimeState.FAILED || state == ZcodeRuntimeState.DEGRADED
            ? View.VISIBLE
            : View.GONE);
    repair.setVisibility(state == ZcodeRuntimeState.FAILED ? View.VISIBLE : View.GONE);
    stop.setVisibility(
        state == ZcodeRuntimeState.READY
                || state == ZcodeRuntimeState.DEGRADED
                || state == ZcodeRuntimeState.FAILED
            ? View.VISIBLE
            : View.GONE);
    stop.setEnabled(state != ZcodeRuntimeState.STOPPING);
    boolean workspaceProblem =
        stateDetail != null && stateDetail.contains("WORKSPACE_UNAVAILABLE");
    if (chooseDir != null) chooseDir.setVisibility(workspaceProblem ? View.VISIBLE : View.GONE);
  }

  private String label(ZcodeRuntimeState state) {
    return switch (state) {
      case STOPPED -> UiText.choose("ZCode 服务已停止", "ZCode service is stopped");
      case CHECKING_GUEST ->
          UiText.choose("正在检查共享 Ubuntu 环境…", "Checking the shared Ubuntu environment…");
      case INSTALLING ->
          UiText.choose("正在安装或修复 ZCode 运行时…", "Installing or repairing the ZCode runtime…");
      case STARTING -> UiText.choose("正在启动 ZCode…", "Starting ZCode…");
      case VERIFYING -> UiText.choose("正在验证进程身份与页面…", "Verifying process identity and page…");
      case READY -> UiText.choose("服务已就绪，正在打开 ZCode…", "Ready. Opening ZCode…");
      case DEGRADED ->
          UiText.choose(
              "ZCode 服务存在，但没有通过完整健康检查。",
              "ZCode is running but did not pass the full health check.");
      case STOPPING -> UiText.choose("正在停止 ZCode 服务…", "Stopping the ZCode service…");
      case FAILED -> UiText.choose("ZCode 没有启动成功", "ZCode failed to start");
    };
  }

  private void openPage() {
    if (opened) return;
    opened = true;
    startActivity(ZcodeWebActivity.intent(this));
    finish();
  }

  private LinearLayout.LayoutParams matchWrap() {
    return new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
  }

  private LinearLayout.LayoutParams wrap() {
    return new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
  }

  private int dp(int value) {
    return Math.round(value * getResources().getDisplayMetrics().density);
  }
}
