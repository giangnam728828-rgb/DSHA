package com.deepseekharness.app.zcode;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * ZCode 原生桥的协议校验：方法名、参数、大小与来源都在这里判定。
 *
 * <p>只解析、不执行。校验失败返回带原因的拒绝，调用方只记录不执行；任何未知方法都不会
 * 落到"默认分支"里被顺手执行。纯 Java，便于逐条覆盖边界。
 */
public final class ZcodeBridgeProtocol {

  /** 单条消息上限；页面正常只发几百字节。 */
  public static final int MAX_MESSAGE_CHARS = 64 * 1024;

  /** 单次 blob 导出上限 32 MiB；页面侧另有 24 MiB 的更严限制。 */
  public static final int MAX_BLOB_BYTES = 32 * 1024 * 1024;

  /** 分享文本上限。 */
  public static final int MAX_SHARE_CHARS = 8 * 1024;

  private static final String MIME = "[a-z0-9][a-z0-9.+-]*/[a-z0-9][a-z0-9.+-]*";

  public enum Reason {
    NOT_MAIN_FRAME,
    ORIGIN_DENIED,
    MESSAGE_TOO_LARGE,
    UNKNOWN_METHOD,
    BAD_PARAMETER,
    TOO_LARGE,
    URL_FORBIDDEN,
    STATUS_REJECTED
  }

  public record Command(String method, Map<String, String> params) {}

  public static final class Rejected extends Exception {
    private final Reason reason;

    Rejected(Reason reason, String detail) {
      super(reason + (detail == null || detail.isEmpty() ? "" : ":" + detail));
      this.reason = reason;
    }

    public Reason reason() {
      return reason;
    }
  }

  private ZcodeBridgeProtocol() {}

  /**
   * 校验一条页面消息。
   *
   * @param mainFrame 只接受主框架；子框架（广告、内嵌预览）没有原生能力
   * @param allowedOrigin 来源必须已经通过 ZCode 白名单
   */
  public static Command parse(
      boolean mainFrame, boolean allowedOrigin, String method, Map<String, String> raw, int chars)
      throws Rejected {
    if (!mainFrame) throw new Rejected(Reason.NOT_MAIN_FRAME, null);
    if (!allowedOrigin) throw new Rejected(Reason.ORIGIN_DENIED, null);
    if (chars > MAX_MESSAGE_CHARS)
      throw new Rejected(Reason.MESSAGE_TOO_LARGE, String.valueOf(chars));
    if (method == null || method.isEmpty()) throw new Rejected(Reason.UNKNOWN_METHOD, null);
    Map<String, String> params = raw == null ? Map.of() : new LinkedHashMap<>(raw);
    return switch (method) {
      case "drawer" -> new Command(method, Map.of("open", booleanParam(params, "open")));
      case "share" -> new Command(method, share(params));
      case "open-external" -> new Command(method, Map.of("url", httpsUrl(params)));
      case "blob-download" -> new Command(method, blob(params));
      case "adapter", "adapter-mismatch" -> new Command("adapter", adapter(method, params));
      case "auth-complete" -> new Command(method, Map.of());
        // 打开原生项目目录选择器：只切换工作区，不接受页面传来的路径，
        // 避免网页把任意字符串塞成工作区。
      case "pick-workspace" -> new Command(method, Map.of());
      default -> throw new Rejected(Reason.UNKNOWN_METHOD, method);
    };
  }

  private static Map<String, String> share(Map<String, String> params) throws Rejected {
    String text = trim(params.get("text"));
    if (text.isEmpty()) throw new Rejected(Reason.BAD_PARAMETER, "text");
    if (text.length() > MAX_SHARE_CHARS) throw new Rejected(Reason.TOO_LARGE, "text");
    String title = trim(params.get("title"));
    if (title.length() > 200) title = title.substring(0, 200);
    Map<String, String> clean = new LinkedHashMap<>();
    clean.put("text", text);
    clean.put("title", title);
    return clean;
  }

  private static String httpsUrl(Map<String, String> params) throws Rejected {
    String url = trim(params.get("url"));
    String lower = url.toLowerCase(Locale.ROOT);
    if (!lower.startsWith("https://")) throw new Rejected(Reason.URL_FORBIDDEN, url);
    if (url.length() > 2048) throw new Rejected(Reason.BAD_PARAMETER, "url");
    // 明确拒绝带账号信息的 URL，避免把凭据写进系统浏览器历史。
    String authority = lower.substring("https://".length());
    int slash = authority.indexOf('/');
    if (slash >= 0) authority = authority.substring(0, slash);
    if (authority.contains("@")) throw new Rejected(Reason.URL_FORBIDDEN, "userinfo");
    return url;
  }

  private static Map<String, String> blob(Map<String, String> params) throws Rejected {
    String status = trim(params.get("status"));
    if (!"ok".equals(status)) throw new Rejected(Reason.STATUS_REJECTED, status);
    String data = params.get("data");
    if (data == null || data.isEmpty()) throw new Rejected(Reason.BAD_PARAMETER, "data");
    long bytes = (long) data.length() * 3 / 4;
    if (bytes > MAX_BLOB_BYTES) throw new Rejected(Reason.TOO_LARGE, String.valueOf(bytes));
    if (!data.matches("[A-Za-z0-9+/=\\r\\n]+")) throw new Rejected(Reason.BAD_PARAMETER, "data");
    String name = ZcodeFileName.sanitize(params.get("name"));
    String mime = trim(params.get("mime")).toLowerCase(Locale.ROOT);
    if (!mime.matches(MIME)) mime = "application/octet-stream";
    Map<String, String> clean = new LinkedHashMap<>();
    clean.put("name", name);
    clean.put("mime", mime);
    clean.put("data", data);
    return clean;
  }

  private static Map<String, String> adapter(String method, Map<String, String> params) {
    String status = "adapter-mismatch".equals(method) ? "mismatch" : trim(params.get("status"));
    if (!"ok".equals(status) && !"mismatch".equals(status)) status = "unknown";
    String version = trim(params.get("version"));
    if (version.length() > 32) version = version.substring(0, 32);
    Map<String, String> clean = new LinkedHashMap<>();
    clean.put("status", status);
    clean.put("version", version);
    return clean;
  }

  private static String booleanParam(Map<String, String> params, String key) throws Rejected {
    String value = trim(params.get(key)).toLowerCase(Locale.ROOT);
    if ("true".equals(value)) return "true";
    if ("false".equals(value)) return "false";
    throw new Rejected(Reason.BAD_PARAMETER, key);
  }

  private static String trim(String value) {
    return value == null ? "" : value.trim();
  }
}
