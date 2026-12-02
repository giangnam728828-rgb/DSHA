package com.deepseekharness.app.ui;

import android.content.Context;
import android.net.Uri;
import android.webkit.WebView;

import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * ZCode 专属页面注入。
 *
 * <p>与 DSH 的 {@code WebPageScripts} 完全分开：不调用它的 compatibility()，也不把
 * DeepSeek 的整段页面脚本塞进 ZCode。这里只有一份手机端布局/交互适配资产，且用
 * {@code addDocumentStartJavaScript} 的 origin 白名单限制在 ZCode 自己的来源上——
 * 访问过 ZCode 之外任何网页都拿不到这段脚本，更拿不到原生桥。
 *
 * <p>脚本不改登录、模型调用、消息发送与 Agent 工具逻辑，只处理布局、抽屉与键盘。
 */
final class ZcodeWebScripts {

  static final String ASSET_CSS = "zcode/mobile.css";
  static final String ASSET_JS = "zcode/mobile.js";

  /** 页面里的原生消息对象名；只有白名单来源能拿到。 */
  static final String BRIDGE_NAME = "DshaZcode";

  /** 诊断行的统一前缀；原生侧据此区分"ZCode 自己打的普通日志"和"我们要求的诊断"。 */
  static final String DIAGNOSTIC_PREFIX = "[dsha-zc]";

  /**
   * 只读诊断脚本，在 {@code mobile.js} 之前执行。
   *
   * <p>目的只有一个：把草稿会话创建这类失败的真实下层原因从页面里带出来。ZCode 前端把四种完全
   * 不同的收口（明确拒绝、dispatch 抛异常、ACK 结构异常、创建后被回收）压成同一句"草稿会话创建
   * 失败"，Console 里却已经有分模块的结构化 warn。这里把参数序列化成单行文本再输出，原生侧才能
   * 通过 {@code onConsoleMessage} 拿到内容——直接传对象只会在那边变成 {@code [object Object]}。
   *
   * <p>边界：不碰 WebSocket、不碰 fetch、不碰任何协议状态，只包一层 console 与全局错误事件，
   * 且始终调用原始 console 保持页面原有行为。包 WebSocket 会让诊断本身变成新的故障源，不值得。
   */
  static final String DIAGNOSTIC_JS =
      "(function(){"
          + "if(window.__dshaZcDiagInstalled)return;"
          + "window.__dshaZcDiagInstalled=true;"
          + "var P='"
          + DIAGNOSTIC_PREFIX
          + " ';"
          // 必须先抓住原始 console.error：下面会替换 console.error，emit 若再调用 console.error
          // 就会命中自己的过滤正则，形成无限递归直到栈溢出。
          + "var rawError=console.error;"
          + "function str(v){try{if(typeof v==='string')return v;"
          + "if(v instanceof Error)return v.name+': '+v.message;"
          + "return JSON.stringify(v);}catch(e){return String(v);}}"
          + "function emit(kind,text){try{"
          + "rawError.call(console,P+kind+' '+String(text).slice(0,1200));}catch(e){}}"
          + "['error','warn'].forEach(function(level){"
          + "var orig=console[level];"
          + "console[level]=function(){"
          + "try{var parts=[];for(var i=0;i<arguments.length;i+=1)parts.push(str(arguments[i]));"
          + "var text=parts.join(' ');"
          + "if(/draft|prewarm|createSession|session|workspace|protocol|transport/i.test(text)){"
          + "emit('CONSOLE_'+level.toUpperCase(),text);}}catch(e){}"
          + "return orig.apply(this,arguments);};});"
          + "window.addEventListener('error',function(ev){"
          + "emit('PAGE_ERROR',(ev&&ev.message?ev.message:'error')+' @'"
          + "+(ev&&ev.filename?ev.filename:'?')+':'+((ev&&ev.lineno)||0));},true);"
          + "window.addEventListener('unhandledrejection',function(ev){"
          + "emit('UNHANDLED_REJECTION',str(ev&&ev.reason));},true);"
          + "})();";

  /** ZCode 独立 WebView Profile；默认 Profile 留给 DSH。 */
  static final String PROFILE = "dsha-zcode";

  private ZcodeWebScripts() {}

  /** 注入白名单：只允许 ZCode 自己的两个本地来源。 */
  static Set<String> allowedOrigins() {
    Set<String> rules = new LinkedHashSet<>();
    rules.add("http://" + ZcodeWebSession.HOST + ":" + ZcodeWebSession.PORT);
    rules.add("http://" + ZcodeWebSession.FALLBACK_HOST + ":" + ZcodeWebSession.PORT);
    return Collections.unmodifiableSet(rules);
  }

  /** 页面来源校验：给 WebViewClient 用，和注入白名单保持同一份定义。 */
  static boolean isAllowedOrigin(String url) {
    if (url == null) return false;
    Uri uri = Uri.parse(url);
    String scheme = uri.getScheme();
    String host = uri.getHost();
    int port = uri.getPort() < 0 ? 80 : uri.getPort();
    if (!"http".equalsIgnoreCase(scheme)) return false;
    return port == ZcodeWebSession.PORT
        && (ZcodeWebSession.HOST.equals(host) || ZcodeWebSession.FALLBACK_HOST.equals(host));
  }

  /** 把诊断、CSS 与 JS 拼成一段 document-start 脚本；CSS 先落到全局变量供 JS 建 style。 */
  static String compose(String css, String js) {
    String safeCss = css == null ? "" : css;
    String safeJs = js == null ? "" : js;
    return DIAGNOSTIC_JS
        + "\nwindow.__DSHA_ZCODE_CSS__="
        + quote(safeCss)
        + ";\n"
        + safeJs;
  }

  /** 最小 JSON 字符串转义；只处理 JS 字面量会踩坑的字符，避免依赖 android.util.JSONObject。 */
  static String quote(String value) {
    if (value == null) return "\"\"";
    StringBuilder out = new StringBuilder(value.length() + 16);
    out.append('"');
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      switch (c) {
        case '"':
          out.append("\\\"");
          break;
        case '\\':
          out.append("\\\\");
          break;
        case '\n':
          out.append("\\n");
          break;
        case '\r':
          out.append("\\r");
          break;
        case '\t':
          out.append("\\t");
          break;
        case '\u2028':
          out.append("\\u2028");
          break;
        case '\u2029':
          out.append("\\u2029");
          break;
        default:
          if (c < 0x20) {
            out.append(String.format("\\u%04x", (int) c));
          } else {
            out.append(c);
          }
      }
    }
    return out.append('"').toString();
  }

  /** 读取资产；缺失时抛 IOException，由调用方决定是报错还是继续打开页面。 */
  static String read(Context ctx, String name) throws IOException {
    try (InputStream in = ctx.getAssets().open(name)) {
      ByteArrayOutputStream out = new ByteArrayOutputStream(16 * 1024);
      byte[] buffer = new byte[8192];
      int read;
      while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
      return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
  }

  /** 在 WebView 创建后、加载 URL 前调用；返回是否真的注入成功。 */
  static boolean install(WebView web, String css, String js) {
    if (web == null) return false;
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return false;
    try {
      WebViewCompat.addDocumentStartJavaScript(web, compose(css, js), allowedOrigins());
      return true;
    } catch (Throwable unsupported) {
      return false;
    }
  }

  /** 页面 → 原生的诊断/下载通道；同样只对 ZCode 来源开放。 */
  static boolean installBridge(
      WebView web, String name, WebViewCompat.WebMessageListener listener) {
    if (web == null || listener == null) return false;
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return false;
    try {
      WebViewCompat.addWebMessageListener(web, name, allowedOrigins(), listener);
      return true;
    } catch (Throwable unsupported) {
      return false;
    }
  }

  /** 键盘高度写回网页的方式：只改变量，不重复叠加布局补偿。 */
  static String imeScript(int heightPx) {
    return "(function(){var h="
        + Math.max(0, heightPx)
        + ";"
        + "if(window.__dshaZcodeSetIme)window.__dshaZcodeSetIme(h);})();";
  }

  static String closeDrawerScript() {
    return "(function(){if(window.__dshaZcodeCloseDrawer)window.__dshaZcodeCloseDrawer();})();";
  }
}
