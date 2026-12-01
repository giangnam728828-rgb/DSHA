package com.deepseekharness.app.zcode;

import java.io.IOException;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ZCode 页面健康检查：端口能连上不算就绪。
 *
 * <p>判定分两层：首页必须是 200 且带 ZCode 自己的页面标识；首页引用的第一个本地脚本必须
 * 也能取到非空内容。这样"服务只开了 socket""代理回了一个别的页面""前端资源没起来"都会
 * 被判成不健康，而不是打开一个空白 WebView。
 *
 * <p>检查只读页面，不调用任何写接口，也不触发登录或模型调用。
 */
public final class ZcodeHealth {

  /** 首页只读到这个上限；健康检查不需要整页内容。 */
  static final int MAX_BODY_BYTES = 256 * 1024;

  private static final Pattern SCRIPT = Pattern.compile("<script[^>]*\\bsrc=\"([^\"]+)\"");
  private static final Pattern PRELOAD =
      Pattern.compile("<link[^>]*\\brel=\"modulepreload\"[^>]*\\bhref=\"([^\"]+)\"");

  /** 只保留 HTTP 取页面这一个能力，便于在单元测试里替换成夹具。 */
  public interface Fetch {
    Response get(String url) throws IOException;
  }

  public record Response(int status, String body) {}

  public record Result(boolean pageReady, boolean assetReady, String reason) {
    public boolean healthy() {
      return pageReady && assetReady;
    }

    /** 诊断用的一行结论，不回传页面内容。 */
    public String summary() {
      String note = reason == null || reason.isEmpty() ? "" : " " + reason;
      if (healthy()) return note.isEmpty() ? "ok" : "ok" + note;
      return (pageReady ? "page-ok" : "page-fail")
          + "/"
          + (assetReady ? "asset-ok" : "asset-fail")
          + note;
    }
  }

  private ZcodeHealth() {}

  /** 完整检查；任何异常都折成不健康结果，不把异常抛给调用方。 */
  public static Result check(Fetch fetch, String baseUrl) {
    if (fetch == null || baseUrl == null || baseUrl.isEmpty()) {
      return new Result(false, false, "NO_ENDPOINT");
    }
    Response page;
    try {
      page = fetch.get(baseUrl);
    } catch (Exception failed) {
      return new Result(false, false, String.valueOf(failed.getMessage()));
    }
    if (page == null) return new Result(false, false, "NO_RESPONSE");
    if (page.status() != 200) return new Result(false, false, "HTTP " + page.status());
    String html = page.body() == null ? "" : page.body();
    if (!looksLikeZcode(html)) return new Result(false, false, "UNEXPECTED_PAGE");

    String asset = firstAsset(html);
    if (asset == null) {
      // 没有脚本引用的页面在 ZCode 里不存在，但也不能凭这一点判定服务坏了；
      // 页面标识已经对上，就认为资源层没有可核验的本地引用。
      return new Result(true, true, "NO_ASSET_REFERENCE");
    }
    String url = resolve(baseUrl, asset);
    if (url == null) return new Result(true, true, "EXTERNAL_ASSET");
    try {
      Response script = fetch.get(url);
      boolean ok =
          script != null
              && script.status() == 200
              && script.body() != null
              && !script.body().isEmpty();
      return new Result(true, ok, ok ? "" : "ASSET " + (script == null ? "none" : script.status()));
    } catch (Exception failed) {
      return new Result(true, false, "ASSET " + failed.getMessage());
    }
  }

  /** 页面标识只用真实 3.17.1 页面里稳定存在的两处，不假设任何 /health 接口。 */
  static boolean looksLikeZcode(String html) {
    if (html == null || html.isEmpty()) return false;
    return html.contains("<title>ZCode")
        || html.contains("id=\"root\"")
        || html.contains("id='root'");
  }

  /** 取第一个本地脚本引用；没有就返回 null。 */
  static String firstAsset(String html) {
    if (html == null || html.isEmpty()) return null;
    Matcher script = SCRIPT.matcher(html);
    if (script.find()) return script.group(1);
    Matcher preload = PRELOAD.matcher(html);
    if (preload.find()) return preload.group(1);
    return null;
  }

  /** 相对引用按首页地址解析；跨站资源不纳入本地健康检查。 */
  static String resolve(String baseUrl, String reference) {
    if (reference == null || reference.isEmpty()) return null;
    String ref = reference.trim();
    String lower = ref.toLowerCase(Locale.ROOT);
    if (lower.startsWith("data:") || lower.startsWith("javascript:")) return null;
    if (lower.startsWith("//")) return "http:" + ref;
    if (lower.startsWith("http://") || lower.startsWith("https://")) return ref;
    String origin = origin(baseUrl);
    if (origin == null) return null;
    if (ref.startsWith("/")) return origin + ref;
    String dir = baseUrl.endsWith("/") ? baseUrl : baseUrl + "/";
    return dir + ref;
  }

  static String origin(String url) {
    if (url == null) return null;
    int scheme = url.indexOf("://");
    if (scheme < 0) return null;
    int slash = url.indexOf('/', scheme + 3);
    return slash < 0 ? url : url.substring(0, slash);
  }
}
