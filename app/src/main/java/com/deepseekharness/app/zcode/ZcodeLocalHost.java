package com.deepseekharness.app.zcode;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;

import java.io.File;
import java.util.Locale;
import java.util.UUID;

/**
 * ZCode 的「本机（Android）」身份与项目目录。
 *
 * <p>这里<b>不</b>伪造桌面 Host：ZCode CLI 跑在 Ubuntu PRoot Guest 里，它的 Host 就是它自己，
 * {@code process.platform} 只能是 {@code linux}。本类只做三件在 Android 上真实成立的事：
 *
 * <ul>
 *   <li>给这个 Host 一个<b>稳定</b>的设备标识（{@code ZCODE_SERVER_ID}），重启 App 或 Guest 后不变；
 *   <li>给它一个可读的名字（{@code ZCODE_SERVER_NAME}），让「此电脑」在识别层面就有 Android 语义；
 *   <li>把用户选择的手机目录作为 {@code ZCODE_WORKSPACE} 交给 CLI，使工作区落在真实可写的位置。
 * </ul>
 *
 * <p><b>路径语义</b>：DSHA 的 PRoot 把 {@code /storage/emulated/0} bind 到 Guest 的 {@code
 * /sdcard} 与 {@code /storage/emulated/0}（见 {@code ContainerRuntime.binds}）。因此 Android 侧
 * 看到的 {@code /storage/emulated/0/Projects/x} 与 Guest 内 Node 看到的 {@code /sdcard/Projects/x}
 * 是同一份 inode。工作区路径保留用户选择的原始形式（通常是 {@code /storage/emulated/0/...}），
 * 不做 {@code content://} 转换——Node 只接受 POSIX 路径，URI 传进去必然失败。
 *
 * <p><b>生效时机</b>：{@code ZCODE_SERVER_ID} / {@code ZCODE_SERVER_NAME} / {@code ZCODE_WORKSPACE}
 * 都只在服务进程启动时读取。改变项目目录后必须重启 ZCode 服务，否则页面拿到的仍是旧工作区。
 */
public final class ZcodeLocalHost {

  /**
   * 未选择项目目录时的默认工作区。
   *
   * <p>必须与 {@code app/src/main/assets/zcode-start.sh} 里 {@code ZCODE_WORKSPACE} 的默认值、以及
   * DSHA 文件管理器（{@code WorkspaceFilesActivity} 的 {@code linux/ubuntu/root/Documents}）保持
   * 一致。{@code tools/test-zcode-local-host.py} 会断言三处相等。
   */
  public static final String DEFAULT_WORKSPACE = "/root/Documents";

  /** 页面与诊断里显示的本机名称。改这里等于改 {@code ZCODE_SERVER_NAME}。 */
  public static final String DISPLAY_NAME = "本机（Android）";

  /** 设备标识前缀：一眼能看出这是 Android 宿主，不是某台桌面机的 hostname。 */
  static final String DEVICE_PREFIX = "android-";

  static final String PREFS = "zcode-local-host";
  static final String KEY_DEVICE = "deviceId";
  static final String KEY_WORKSPACE = "workspace";

  /** CLI 安装目录；工作区永远不能落在它里面。与脚本里的 {@code WORKSPACE_IS_INSTALL_DIR} 对应。 */
  static final String INSTALL_HOME = "/root/.zcode-cli";

  private static final int MAX_PATH_CHARS = 512;

  private ZcodeLocalHost() {}

  /**
   * 稳定的本机设备标识：首次生成后写入 SharedPreferences，之后每次返回同一个值。
   *
   * <p>不用 {@code Build.FINGERPRINT} 之类的系统值：同一台设备重装 App 后应视为新的本地 Host，
   * 而同一个安装内的多次启动必须一致。UUID 正好满足这两点。
   */
  public static synchronized String deviceId(Context context) {
    SharedPreferences prefs = prefs(context);
    String existing = prefs.getString(KEY_DEVICE, "");
    if (existing != null && !existing.isEmpty()) return existing;
    String created = DEVICE_PREFIX + UUID.randomUUID().toString().replace("-", "");
    prefs.edit().putString(KEY_DEVICE, created).apply();
    return created;
  }

  /** 当前项目目录；未选择或存的路径已失效时回退到 {@link #DEFAULT_WORKSPACE}。 */
  public static String workspace(Context context) {
    String stored = prefs(context).getString(KEY_WORKSPACE, "");
    if (!isUsable(stored)) return DEFAULT_WORKSPACE;
    return normalize(stored);
  }

  /** 是否由用户显式选择过项目目录（用于 UI 区分"默认"和"已选择"）。 */
  public static boolean hasChosenWorkspace(Context context) {
    return isUsable(prefs(context).getString(KEY_WORKSPACE, ""));
  }

  /**
   * 记录项目目录。
   *
   * @return 写入成功返回 true；路径不合法返回 false，旧值保持不变
   */
  public static boolean setWorkspace(Context context, String path) {
    if (!isValid(path)) return false;
    return prefs(context).edit().putString(KEY_WORKSPACE, normalize(path)).commit();
  }

  /** 清除用户选择，回到默认工作区。 */
  public static void resetWorkspace(Context context) {
    prefs(context).edit().remove(KEY_WORKSPACE).apply();
  }

  /**
   * 路径是否可以作为工作区：绝对 POSIX 路径、无上跳、长度受限、不在 CLI 安装目录内。
   *
   * <p>故意不检查"目录存在"：选择器可能刚创建目录，重启服务前还有一次 mkdir；存在性与可写性由
   * 脚本的 {@code WORKSPACE_* } 闸门在 Guest 内以 root 身份最终判定。
   */
  public static boolean isValid(String path) {
    if (path == null) return false;
    String value = normalize(path);
    if (value.isEmpty() || value.length() > MAX_PATH_CHARS) return false;
    if (!value.startsWith("/")) return false;
    if (value.contains("/../") || value.endsWith("/..") || value.equals("..")) return false;
    if (value.contains("\u0000") || value.contains("\n") || value.contains("\r")) return false;
    if (value.equals(INSTALL_HOME) || value.startsWith(INSTALL_HOME + "/")) return false;
    // 手机存储根目录本身不作为项目目录：文件太多，索引与文件树都会拖垮页面。
    if (isPhoneStorage(value) && value.equals(phoneStorageRoot())) return false;
    return true;
  }

  private static boolean isUsable(String path) {
    return isValid(path);
  }

  /** 去掉尾部斜杠（根目录 {@code /} 除外），保持用户选择的原始大小写。 */
  public static String normalize(String path) {
    if (path == null) return "";
    String value = path.trim();
    while (value.length() > 1 && value.endsWith("/")) {
      value = value.substring(0, value.length() - 1);
    }
    return value;
  }

  /** 是否落在 Android 共享存储里（Guest 内可直接按 POSIX 路径访问）。 */
  public static boolean isPhoneStorage(String path) {
    String value = normalize(path);
    if (value.isEmpty()) return false;
    String lower = value.toLowerCase(Locale.ROOT);
    return lower.equals("/sdcard")
        || lower.startsWith("/sdcard/")
        || lower.equals("/storage/emulated/0")
        || lower.startsWith("/storage/emulated/0/")
        || lower.equals("/mnt/sdcard")
        || lower.startsWith("/mnt/sdcard/")
        || lower.equals("/storage/self/primary")
        || lower.startsWith("/storage/self/primary/");
  }

  /** 手机共享存储在 Android 侧的根；不同 ROM 可能给出不同前缀，统一取系统值。 */
  public static String phoneStorageRoot() {
    try {
      File root = Environment.getExternalStorageDirectory();
      if (root != null) return normalize(root.getAbsolutePath());
    } catch (Throwable ignored) {
      // 极少数 ROM 在类初始化阶段抛异常；退回约定路径。
    }
    return "/storage/emulated/0";
  }

  /**
   * 目录在 Android 侧是否可写。
   *
   * <p>只在选目录时做一次快速否定判断（不存在、明显只读）。真正的写权限以 Guest 内 {@code
   * test -w} 为准——App 进程和 PRoot 里的 root 不是同一套权限模型。
   */
  public static boolean looksWritable(String path) {
    if (!isValid(path)) return false;
    try {
      File dir = new File(normalize(path));
      return dir.isDirectory() && dir.canRead() && dir.canWrite();
    } catch (Throwable unreadable) {
      return false;
    }
  }

  private static SharedPreferences prefs(Context context) {
    return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
  }
}
