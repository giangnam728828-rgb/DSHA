package com.deepseekharness.app.zcode;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** 导航策略：本地来源留 WebView，官方登录页留 WebView，其余 https 交系统，未知一律拒绝。 */
public final class ZcodeNavPolicyTest {

  @Test
  public void portMatchesTheRuntime() {
    assertEquals(ZcodeRuntimeManager.PORT, ZcodeNavPolicy.PORT);
  }

  @Test
  public void localOriginStaysInWebView() {
    assertEquals(ZcodeNavPolicy.Target.WEBVIEW, ZcodeNavPolicy.decide("http://127.0.0.1:3030/"));
    assertEquals(
        ZcodeNavPolicy.Target.WEBVIEW,
        ZcodeNavPolicy.decide("http://127.0.0.1:3030/assets/app.js"));
    assertEquals(
        ZcodeNavPolicy.Target.WEBVIEW, ZcodeNavPolicy.decide("http://localhost:3030/chat"));
  }

  @Test
  public void otherLocalPortsAreNotZcode() {
    assertEquals(ZcodeNavPolicy.Target.BLOCK, ZcodeNavPolicy.decide("http://127.0.0.1:3080/"));
    assertEquals(ZcodeNavPolicy.Target.BLOCK, ZcodeNavPolicy.decide("http://127.0.0.1/"));
  }

  @Test
  public void officialLoginHostsStayInWebView() {
    assertEquals(
        ZcodeNavPolicy.Target.WEBVIEW, ZcodeNavPolicy.decide("https://z.ai/oauth/authorize"));
    assertEquals(
        ZcodeNavPolicy.Target.WEBVIEW, ZcodeNavPolicy.decide("https://chat.z.ai/api/oauth"));
    assertEquals(ZcodeNavPolicy.Target.WEBVIEW, ZcodeNavPolicy.decide("https://zcode.z.ai/login"));
  }

  @Test
  public void ordinaryHttpsGoesToTheSystemBrowser() {
    assertEquals(ZcodeNavPolicy.Target.EXTERNAL, ZcodeNavPolicy.decide("https://example.com/docs"));
    assertEquals(ZcodeNavPolicy.Target.EXTERNAL, ZcodeNavPolicy.decide("https://github.com/a/b"));
  }

  @Test
  public void dangerousOrUnknownSchemesAreBlocked() {
    String[] blocked = {
      "http://example.com/",
      "file:///data/data/com.deepseekharness.app/files/x",
      "content://com.android.providers.media.documents/document/1",
      "javascript:alert(1)",
      "data:text/html,<script>alert(1)</script>",
      "intent://scan/#Intent;end",
      "zcode://oauth/callback?code=secret",
      "ftp://example.com/x",
      "",
      null
    };
    for (String url : blocked) {
      assertEquals("blocked: " + url, ZcodeNavPolicy.Target.BLOCK, ZcodeNavPolicy.decide(url));
    }
  }

  @Test
  public void lookalikeAuthDomainsDoNotCount() {
    assertEquals(ZcodeNavPolicy.Target.EXTERNAL, ZcodeNavPolicy.decide("https://z.ai.evil.com/"));
    assertEquals(ZcodeNavPolicy.Target.EXTERNAL, ZcodeNavPolicy.decide("https://evilz.ai/"));
    assertEquals(ZcodeNavPolicy.Target.EXTERNAL, ZcodeNavPolicy.decide("https://z.ai@evil.com/"));
  }
}
