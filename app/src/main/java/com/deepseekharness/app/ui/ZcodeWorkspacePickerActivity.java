package com.deepseekharness.app.ui;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import com.deepseekharness.app.StorageAccess;
import com.deepseekharness.app.util.UiText;
import com.deepseekharness.app.zcode.ZcodeLocalHost;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * ZCode 项目目录选择器：只列手机存储里真实存在的目录。
 *
 * <p>为什么不用系统 SAF 选择器直接返回 {@code content://}：ZCode 的 Node 进程只接受 POSIX 路径，
 * {@code content://} 传进去必然失败。DSHA 的 PRoot 已经把 {@code /storage/emulated/0} bind 到 Guest
 * 的 {@code /sdcard}，所以这里选出的绝对路径在 Android 与 Guest 两侧指向同一份文件——这是唯一
 * 能让「手机目录 = ZCode 工作区」成立的映射方式。
 *
 * <p>选择结果写入 {@link ZcodeLocalHost}，由调用方重启 ZCode 服务使其生效。选择器本身不启动、
 * 不停止任何进程。
 */
public final class ZcodeWorkspacePickerActivity extends Activity {

  static final String EXTRA_PATH = "zcode.workspace.path";

  private static final int REQ_STORAGE = 9201;

  private File current;
  private TextView pathView;
  private TextView hintView;
  private ListView list;
  private DirectoryAdapter adapter;
  private LinearLayout permissionPane;
  private LinearLayout browsePane;

  public static Intent intent(Context ctx) {
    return new Intent(ctx, ZcodeWorkspacePickerActivity.class);
  }

  @Override
  protected void onCreate(Bundle saved) {
    super.onCreate(saved);
    setContentView(buildUi());
    current = initialDirectory();
    renderAll();
  }

  @Override
  protected void onResume() {
    super.onResume();
    // 从系统授权页回来：权限可能刚被打开，重新按当前状态渲染。
    if (permissionPane != null) renderAll();
  }

  // 这个页面是普通 Activity（没有 AndroidX 的 OnBackPressedDispatcher），返回键的"先回上层
  // 目录、再退出"逻辑只能靠 onBackPressed 覆盖实现；targetSdk 33+ 的 lint 建议不适用于此处。
  @SuppressLint("GestureBackNavigation")
  @Override
  public void onBackPressed() {
    if (browsePane != null && browsePane.getVisibility() == View.VISIBLE && canGoUp()) {
      up();
      return;
    }
    setResult(RESULT_CANCELED);
    super.onBackPressed();
  }

  // ---------------------------------------------------------------- 目录状态

  private File initialDirectory() {
    File root = storageRoot();
    String stored = ZcodeLocalHost.workspace(this);
    File candidate = new File(stored);
    if (candidate.isDirectory() && withinStorage(candidate)) return candidate;
    return root;
  }

  private File storageRoot() {
    return new File(ZcodeLocalHost.phoneStorageRoot());
  }

  private boolean withinStorage(File dir) {
    try {
      String base = storageRoot().getCanonicalPath();
      String path = dir.getCanonicalPath();
      return path.equals(base) || path.startsWith(base + File.separator);
    } catch (Exception unresolved) {
      return false;
    }
  }

  private boolean canGoUp() {
    if (current == null) return false;
    File parent = current.getParentFile();
    return parent != null && withinStorage(parent);
  }

  private void up() {
    File parent = current == null ? null : current.getParentFile();
    if (parent == null || !withinStorage(parent)) return;
    enter(parent);
  }

  private void enter(File dir) {
    if (dir == null || !dir.isDirectory()) return;
    current = dir;
    renderAll();
  }

  private List<File> children() {
    List<File> dirs = new ArrayList<>();
    File[] listed = current == null ? null : current.listFiles();
    if (listed == null) return dirs;
    for (File child : listed) {
      if (child != null && child.isDirectory() && !child.getName().startsWith(".")) dirs.add(child);
    }
    Collections.sort(
        dirs,
        (left, right) ->
            left.getName()
                .toLowerCase(Locale.ROOT)
                .compareTo(right.getName().toLowerCase(Locale.ROOT)));
    return dirs;
  }

  // ---------------------------------------------------------------- 界面

  private View buildUi() {
    FrameLayout frame = new FrameLayout(this);
    frame.setBackgroundColor(Color.parseColor("#101419"));

    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setFitsSystemWindows(true);

    LinearLayout top = new LinearLayout(this);
    top.setOrientation(LinearLayout.HORIZONTAL);
    top.setGravity(Gravity.CENTER_VERTICAL);
    top.setPadding(dp(8), dp(10), dp(12), dp(8));
    top.setBackgroundColor(Color.parseColor("#171C23"));

    Button back = new Button(this);
    back.setText("‹");
    back.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
    back.setTextColor(Color.parseColor("#E9ECF1"));
    back.setBackgroundColor(Color.TRANSPARENT);
    back.setPadding(0, 0, 0, 0);
    back.setMinWidth(dp(40));
    back.setMinimumWidth(dp(40));
    back.setOnClickListener(v -> up());
    top.addView(back, new LinearLayout.LayoutParams(dp(40), dp(40)));

    pathView = new TextView(this);
    pathView.setTextColor(Color.parseColor("#C9D1DB"));
    pathView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
    pathView.setTypeface(Typeface.MONOSPACE);
    pathView.setSingleLine(false);
    pathView.setMaxLines(2);
    pathView.setPadding(dp(4), 0, 0, 0);
    LinearLayout.LayoutParams pathLp =
        new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    top.addView(pathView, pathLp);
    root.addView(top, matchWrap());

    hintView = new TextView(this);
    hintView.setTextColor(Color.parseColor("#8A93A0"));
    hintView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
    hintView.setPadding(dp(16), dp(8), dp(16), dp(4));
    hintView.setText(
        UiText.choose(
            "选中的目录会同时成为此手机的 ZCode 工作区；它通过 PRoot 挂载，Node 可直接读写。",
            "The selected folder becomes the ZCode workspace on this phone and is readable by Node through PRoot."));
    root.addView(hintView, matchWrap());

    // 未授权存储时的说明面板；与浏览面板互斥显示。
    permissionPane = new LinearLayout(this);
    permissionPane.setOrientation(LinearLayout.VERTICAL);
    permissionPane.setGravity(Gravity.CENTER);
    permissionPane.setPadding(dp(28), dp(24), dp(28), dp(24));

    TextView why = new TextView(this);
    why.setTextColor(Color.parseColor("#C9D1DB"));
    why.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
    why.setGravity(Gravity.CENTER);
    why.setText(
        UiText.choose(
            "还没有「所有文件访问」权限，看不到手机目录。\n授权后返回本页即可继续选择。",
            "All-files access is not granted yet, so phone folders are hidden.\nGrant it and come back to this page."));
    permissionPane.addView(why, matchWrap());

    Button grant = new Button(this);
    grant.setText(UiText.choose("去授权", "Grant access"));
    grant.setOnClickListener(v -> requestStorage());
    LinearLayout.LayoutParams grantLp = wrap();
    grantLp.topMargin = dp(16);
    permissionPane.addView(grant, grantLp);

    browsePane = new LinearLayout(this);
    browsePane.setOrientation(LinearLayout.VERTICAL);

    list = new ListView(this);
    list.setDivider(new ColorDrawable(Color.parseColor("#222933")));
    list.setDividerHeight(1);
    list.setBackgroundColor(Color.TRANSPARENT);
    adapter = new DirectoryAdapter();
    list.setAdapter(adapter);
    list.setOnItemClickListener((parent, view, position, id) -> enter(adapter.item(position)));
    browsePane.addView(
        list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

    LinearLayout actions = new LinearLayout(this);
    actions.setOrientation(LinearLayout.HORIZONTAL);
    actions.setPadding(dp(12), dp(10), dp(12), dp(14));
    actions.setBackgroundColor(Color.parseColor("#171C23"));

    Button create = new Button(this);
    create.setText(UiText.choose("新建文件夹", "New folder"));
    create.setOnClickListener(v -> promptNewFolder());
    actions.addView(create, new LinearLayout.LayoutParams(0, dp(44), 1f));

    Button choose = new Button(this);
    choose.setText(UiText.choose("选择此目录", "Use this folder"));
    choose.setOnClickListener(v -> confirmCurrent());
    LinearLayout.LayoutParams chooseLp = new LinearLayout.LayoutParams(0, dp(44), 1f);
    chooseLp.leftMargin = dp(8);
    actions.addView(choose, chooseLp);

    browsePane.addView(actions, matchWrap());

    root.addView(
        permissionPane, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
    root.addView(
        browsePane, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

    frame.addView(
        root,
        new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    return frame;
  }

  private void renderAll() {
    boolean granted = StorageAccess.granted(this);
    permissionPane.setVisibility(granted ? View.GONE : View.VISIBLE);
    browsePane.setVisibility(granted ? View.VISIBLE : View.GONE);
    if (!granted) return;
    if (current == null || !current.isDirectory()) current = storageRoot();
    pathView.setText(current.getAbsolutePath());
    adapter.submit(children());
  }

  private void requestStorage() {
    try {
      if (Build.VERSION.SDK_INT >= 30) {
        Intent manage =
            new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                .setData(Uri.parse("package:" + getPackageName()));
        startActivity(manage);
      } else {
        requestPermissions(
            new String[] {
              android.Manifest.permission.READ_EXTERNAL_STORAGE,
              android.Manifest.permission.WRITE_EXTERNAL_STORAGE
            },
            REQ_STORAGE);
      }
    } catch (Exception unavailable) {
      try {
        startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
      } catch (Exception alsoUnavailable) {
        toast(UiText.choose("打不开系统授权页，请到设置里手动开启。", "Cannot open settings. Grant it manually."));
      }
    }
  }

  @Override
  public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
    super.onRequestPermissionsResult(requestCode, permissions, results);
    if (requestCode == REQ_STORAGE) renderAll();
  }

  private void promptNewFolder() {
    EditText input = new EditText(this);
    input.setInputType(InputType.TYPE_CLASS_TEXT);
    input.setHint(UiText.choose("文件夹名称", "Folder name"));
    int pad = dp(20);
    FrameLayout holder = new FrameLayout(this);
    holder.setPadding(pad, dp(8), pad, 0);
    holder.addView(input, matchWrap());

    new AlertDialog.Builder(this)
        .setTitle(UiText.choose("在当前目录新建文件夹", "New folder here"))
        .setView(holder)
        .setNegativeButton(UiText.choose("取消", "Cancel"), null)
        .setPositiveButton(
            UiText.choose("创建", "Create"),
            (dialog, which) -> {
              String name = input.getText() == null ? "" : input.getText().toString().trim();
              createFolder(name);
            })
        .show();
  }

  private void createFolder(String name) {
    if (name.isEmpty()) {
      toast(UiText.choose("名称不能为空。", "Name cannot be empty."));
      return;
    }
    if (name.contains("/") || name.contains("\u0000") || name.equals(".") || name.equals("..")) {
      toast(UiText.choose("名称里不能包含 / 或 .. 。", "Name cannot contain / or .."));
      return;
    }
    File target = new File(current, name);
    if (target.exists()) {
      toast(UiText.choose("同名文件夹已存在。", "A folder with that name already exists."));
      return;
    }
    if (!target.mkdir()) {
      toast(UiText.choose("创建失败，请检查存储权限。", "Create failed. Check storage access."));
      return;
    }
    enter(target);
  }

  private void confirmCurrent() {
    String path = current == null ? "" : current.getAbsolutePath();
    if (!ZcodeLocalHost.isValid(path)) {
      toast(
          UiText.choose(
              "这个目录不能作为项目目录（不能是存储根或安装目录）。",
              "This folder cannot be the project directory (storage root or install dir)."));
      return;
    }
    if (!ZcodeLocalHost.looksWritable(path)) {
      toast(UiText.choose("目录不可写，请换一个。", "The folder is not writable. Pick another."));
      return;
    }
    setResult(RESULT_OK, new Intent().putExtra(EXTRA_PATH, path));
    finish();
  }

  // ---------------------------------------------------------------- 适配器

  private final class DirectoryAdapter extends BaseAdapter {
    private final List<File> items = new ArrayList<>();

    void submit(List<File> next) {
      items.clear();
      if (next != null) items.addAll(next);
      notifyDataSetChanged();
    }

    File item(int position) {
      return position >= 0 && position < items.size() ? items.get(position) : null;
    }

    @Override
    public int getCount() {
      return items.size();
    }

    @Override
    public Object getItem(int position) {
      return item(position);
    }

    @Override
    public long getItemId(int position) {
      return position;
    }

    @Override
    public View getView(int position, View recycled, ViewGroup parent) {
      LinearLayout row;
      if (recycled instanceof LinearLayout) {
        row = (LinearLayout) recycled;
      } else {
        row = new LinearLayout(ZcodeWorkspacePickerActivity.this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(18), dp(14), dp(18), dp(14));

        TextView icon = new TextView(ZcodeWorkspacePickerActivity.this);
        icon.setText("📁");
        icon.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        row.addView(
            icon, new LinearLayout.LayoutParams(dp(28), ViewGroup.LayoutParams.WRAP_CONTENT));
        icon.setTag("icon");

        TextView name = new TextView(ZcodeWorkspacePickerActivity.this);
        name.setTextColor(Color.parseColor("#E9ECF1"));
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        name.setSingleLine(true);
        name.setTag("name");
        row.addView(
            name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView count = new TextView(ZcodeWorkspacePickerActivity.this);
        count.setTextColor(Color.parseColor("#6F7885"));
        count.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        count.setTag("count");
        row.addView(count, wrap());
      }
      File dir = item(position);
      TextView name = row.findViewWithTag("name");
      TextView count = row.findViewWithTag("count");
      if (name != null) name.setText(dir == null ? "" : dir.getName());
      if (count != null) count.setText(dir == null ? "" : childCountLabel(dir));
      return row;
    }
  }

  private String childCountLabel(File dir) {
    String[] listed = dir.list();
    int total = listed == null ? 0 : listed.length;
    return total == 0 ? "" : String.valueOf(total);
  }

  // ---------------------------------------------------------------- 工具

  private void toast(String text) {
    Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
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
