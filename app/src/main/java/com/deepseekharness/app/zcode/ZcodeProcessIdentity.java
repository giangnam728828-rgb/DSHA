package com.deepseekharness.app.zcode;

import java.util.ArrayList;
import java.util.List;

/**
 * 一次 ZCode 进程身份快照：PID、内核出生时刻、工作目录与完整命令行。
 *
 * <p>PID 只是查找线索。PID 会被系统重用，所以停止前必须重新核对
 * {@link #matches(ZcodeProcessIdentity, int, String)}：出生时刻不同就是另一个进程，
 * 命令行或工作目录不符也不能动。App 进程重启后不信任上一次保存的任何 PID。
 */
public final class ZcodeProcessIdentity {

  private final int pid;
  private final long startTicks;
  private final String cwd;
  private final List<String> arguments;

  public ZcodeProcessIdentity(int pid, long startTicks, String cwd, List<String> arguments) {
    this.pid = pid;
    this.startTicks = startTicks;
    this.cwd = cwd == null ? "" : cwd;
    this.arguments = arguments == null ? List.of() : List.copyOf(arguments);
  }

  public int pid() {
    return pid;
  }

  public long startTicks() {
    return startTicks;
  }

  public String cwd() {
    return cwd;
  }

  public List<String> arguments() {
    return arguments;
  }

  /**
   * 解析 {@code zcode-start.sh probe} 的键值块。
   *
   * <p>只接受明确标记的行；缺 PID、出生时刻、工作目录或命令行都返回 {@code null}，
   * 让调用方走"身份无法确认"的安全分支，而不是拿残缺信息去发信号。
   */
  public static ZcodeProcessIdentity parse(String output) {
    if (output == null || output.isEmpty()) return null;
    int pid = 0;
    long start = 0;
    String cwd = "";
    List<String> arguments = new ArrayList<>();
    for (String raw : output.split("\n")) {
      String line = raw.trim();
      if (line.isEmpty()) continue;
      int space = line.indexOf(' ');
      String key = space < 0 ? line : line.substring(0, space);
      String value = space < 0 ? "" : line.substring(space + 1).trim();
      switch (key) {
        case "ZCODE_PID" -> pid = positiveInt(value);
        case "ZCODE_START" -> start = positiveLong(value);
        case "ZCODE_CWD" -> cwd = value;
        case "ZCODE_ARG" -> {
          if (!value.isEmpty()) arguments.add(value);
        }
        default -> {
          // 其它诊断行不参与身份判定。
        }
      }
    }
    if (pid <= 0 || start <= 0 || cwd.isEmpty() || arguments.isEmpty()) return null;
    return new ZcodeProcessIdentity(pid, start, cwd, arguments);
  }

  /**
   * 与已保存的身份核对：PID、出生时刻、工作目录都必须一致，命令行必须仍是 ZCode 入口。
   *
   * @param recorded 保存的身份
   * @param pid 当前进程号
   * @param startTicks 当前进程的出生时刻
   */
  public static boolean matches(ZcodeProcessIdentity recorded, int pid, long startTicks) {
    return recorded != null
        && recorded.pid > 0
        && recorded.pid == pid
        && recorded.startTicks > 0
        && recorded.startTicks == startTicks;
  }

  /** 本次进程是否真的运行 {@code <home>/package/bin/zcode.mjs --web --port <port>}。 */
  public boolean isZcode(int port, String home) {
    if (home == null || home.isEmpty()) return false;
    String packageDir = stripTrailingSlash(home) + "/package";
    // proot 内外看到的 cwd 可能带 rootfs 前缀；只要仍以安装目录结尾就算同一个位置。
    if (!cwd.equals(packageDir) && !cwd.endsWith(packageDir)) return false;
    boolean entry = false;
    boolean web = false;
    boolean portMatches = false;
    for (int index = 0; index < arguments.size(); index++) {
      String argument = arguments.get(index);
      if (argument == null || argument.isEmpty()) continue;
      String base = stripTrailingSlash(argument);
      if (base.equals("bin/zcode.mjs") || base.endsWith("/bin/zcode.mjs")) entry = true;
      if ("--web".equals(argument)) web = true;
      if ("--port".equals(argument)
          && index + 1 < arguments.size()
          && String.valueOf(port).equals(arguments.get(index + 1))) {
        portMatches = true;
      }
      if (argument.equals("--port=" + port)) portMatches = true;
    }
    return entry && web && portMatches;
  }

  /** 诊断用：只保留入口脚本与端口，不打印可能含 token 的其它参数。 */
  public String describe() {
    StringBuilder text = new StringBuilder("pid=").append(pid).append(" start=").append(startTicks);
    for (String argument : arguments) {
      if (argument.endsWith("zcode.mjs") || argument.equals("--web") || argument.equals("--port")) {
        text.append(' ').append(argument);
      } else if (argument.matches("\\d{2,5}")) {
        text.append(' ').append(argument);
      }
    }
    return text.toString();
  }

  private static String stripTrailingSlash(String value) {
    String text = value == null ? "" : value;
    while (text.length() > 1 && text.endsWith("/")) text = text.substring(0, text.length() - 1);
    return text;
  }

  private static int positiveInt(String value) {
    try {
      int parsed = Integer.parseInt(value.trim());
      return parsed > 1 ? parsed : 0;
    } catch (NumberFormatException invalid) {
      return 0;
    }
  }

  private static long positiveLong(String value) {
    try {
      long parsed = Long.parseLong(value.trim());
      return parsed > 0 ? parsed : 0;
    } catch (NumberFormatException invalid) {
      return 0;
    }
  }

  @Override
  public String toString() {
    return "ZcodeProcessIdentity(" + describe() + ", cwd=" + cwd + ")";
  }
}
