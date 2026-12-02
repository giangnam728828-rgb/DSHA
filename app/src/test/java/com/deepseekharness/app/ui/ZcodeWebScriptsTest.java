package com.deepseekharness.app.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Set;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** ZCode 页面注入：来源白名单、脚本拼装与转义。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public final class ZcodeWebScriptsTest {

  @Test
  public void allowedOriginsStayOnZcodePort() {
    Set<String> rules = ZcodeWebScripts.allowedOrigins();
    assertEquals(2, rules.size());
    assertTrue(rules.contains("http://127.0.0.1:3030"));
    assertTrue(rules.contains("http://localhost:3030"));
    assertFalse("不能把 DSH 的 Web 端口放进 ZCode 白名单", rules.contains("http://127.0.0.1:3080"));
  }

  @Test
  public void originCheckMatchesInjectionScope() {
    assertTrue(ZcodeWebScripts.isAllowedOrigin("http://127.0.0.1:3030/"));
    assertTrue(ZcodeWebScripts.isAllowedOrigin("http://127.0.0.1:3030/task?id=1"));
    assertTrue(ZcodeWebScripts.isAllowedOrigin("http://localhost:3030/"));

    assertFalse(ZcodeWebScripts.isAllowedOrigin("https://127.0.0.1:3030/"));
    assertFalse(ZcodeWebScripts.isAllowedOrigin("http://127.0.0.1:3080/"));
    assertFalse(ZcodeWebScripts.isAllowedOrigin("http://127.0.0.1/"));
    assertFalse(ZcodeWebScripts.isAllowedOrigin("file:///android_asset/x.html"));
    assertFalse(ZcodeWebScripts.isAllowedOrigin(null));
  }

  @Test
  public void composePutsStylesBeforeAdapter() {
    String script = ZcodeWebScripts.compose("html{}", "console.log(1);");
    int diagnostic = script.indexOf("__dshaZcDiagInstalled");
    int styles = script.indexOf("window.__DSHA_ZCODE_CSS__=\"html{}\";");
    int adapter = script.indexOf("console.log(1);");
    assertTrue("诊断必须先于页面脚本安装，否则捕获不到早期失败", diagnostic >= 0 && diagnostic < styles);
    assertTrue("样式必须先于适配器落地", styles >= 0 && styles < adapter);
    assertTrue("适配器必须留在末尾", script.endsWith("console.log(1);"));
  }

  @Test
  public void composeEscapesContentThatWouldBreakTheLiteral() {
    String script = ZcodeWebScripts.compose("a{content:\"x\"}\\n", "b");
    assertTrue(script.contains("\\\"x\\\""));
    assertFalse("换行必须转义，否则脚本会被截断", script.contains("}\n"));
  }

  @Test
  public void quoteHandlesControlAndSeparatorCharacters() {
    assertEquals("\"a\\\\b\"", ZcodeWebScripts.quote("a\\b"));
    assertEquals("\"a\\nb\"", ZcodeWebScripts.quote("a\nb"));
    assertEquals("\"a\\u2028b\"", ZcodeWebScripts.quote("a\u2028b"));
    assertEquals("\"\"", ZcodeWebScripts.quote(null));
  }

  @Test
  public void imeScriptNeverSendsNegativeHeight() {
    assertEquals(
        "(function(){var h=0;if(window.__dshaZcodeSetIme)window.__dshaZcodeSetIme(h);})();",
        ZcodeWebScripts.imeScript(-40));
    assertTrue(ZcodeWebScripts.imeScript(320).contains("h=320"));
  }

  @Test
  public void bridgeNameIsNotTheDshChannel() {
    assertEquals("DshaZcode", ZcodeWebScripts.BRIDGE_NAME);
  }
}
