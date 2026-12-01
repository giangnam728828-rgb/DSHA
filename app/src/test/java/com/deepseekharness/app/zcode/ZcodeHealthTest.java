package com.deepseekharness.app.zcode;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import org.junit.Test;

/** 健康检查：只认 200 + ZCode 页面标识 + 本地脚本可取。 */
public final class ZcodeHealthTest {

  private static final String BASE = "http://127.0.0.1:3030/";

  private static final class Pages implements ZcodeHealth.Fetch {
    final Map<String, ZcodeHealth.Response> pages = new HashMap<>();

    @Override
    public ZcodeHealth.Response get(String url) throws IOException {
      ZcodeHealth.Response response = pages.get(url);
      if (response == null) throw new IOException("connect failed");
      return response;
    }
  }

  @Test
  public void healthyPageAndAssetPass() {
    Pages pages = new Pages();
    pages.pages.put(
        BASE,
        new ZcodeHealth.Response(
            200,
            "<html><head><title>ZCode</title></head><body><div id=\"root\"></div>"
                + "<script type=\"module\" src=\"/assets/index-abc.js\"></script></body></html>"));
    pages.pages.put(
        "http://127.0.0.1:3030/assets/index-abc.js",
        new ZcodeHealth.Response(200, "console.log(1)"));
    ZcodeHealth.Result result = ZcodeHealth.check(pages, BASE);
    assertTrue(result.healthy());
    assertEquals("ok", result.summary());
  }

  @Test
  public void otherServiceOnThePortIsNotZcode() {
    Pages pages = new Pages();
    pages.pages.put(BASE, new ZcodeHealth.Response(200, "<html><title>Some API</title></html>"));
    ZcodeHealth.Result result = ZcodeHealth.check(pages, BASE);
    assertFalse(result.healthy());
    assertTrue(result.summary().contains("UNEXPECTED_PAGE"));
  }

  @Test
  public void serverErrorIsNotReady() {
    Pages pages = new Pages();
    pages.pages.put(BASE, new ZcodeHealth.Response(502, "bad gateway"));
    ZcodeHealth.Result result = ZcodeHealth.check(pages, BASE);
    assertFalse(result.healthy());
    assertTrue(result.summary().contains("HTTP 502"));
  }

  @Test
  public void missingScriptFailsTheAssetProbe() {
    Pages pages = new Pages();
    pages.pages.put(
        BASE,
        new ZcodeHealth.Response(
            200, "<title>ZCode</title><script src=\"/assets/missing.js\"></script>"));
    pages.pages.put("http://127.0.0.1:3030/assets/missing.js", new ZcodeHealth.Response(404, ""));
    ZcodeHealth.Result result = ZcodeHealth.check(pages, BASE);
    assertTrue(result.pageReady());
    assertFalse(result.assetReady());
    assertFalse(result.healthy());
  }

  @Test
  public void pageWithoutScriptReferenceIsAcceptedAsPageOnly() {
    Pages pages = new Pages();
    pages.pages.put(BASE, new ZcodeHealth.Response(200, "<title>ZCode</title>"));
    ZcodeHealth.Result result = ZcodeHealth.check(pages, BASE);
    assertTrue(result.healthy());
    assertTrue(result.summary().contains("NO_ASSET_REFERENCE"));
  }

  @Test
  public void connectionFailureIsReported() {
    ZcodeHealth.Result result = ZcodeHealth.check(new Pages(), BASE);
    assertFalse(result.healthy());
    assertTrue(result.summary().startsWith("page-fail"));
  }

  @Test
  public void resolvesRelativeAndAbsoluteReferences() {
    assertEquals("http://127.0.0.1:3030/assets/a.js", ZcodeHealth.resolve(BASE, "/assets/a.js"));
    assertEquals("http://127.0.0.1:3030/assets/a.js", ZcodeHealth.resolve(BASE, "assets/a.js"));
    assertEquals(
        "https://cdn.example.com/a.js", ZcodeHealth.resolve(BASE, "https://cdn.example.com/a.js"));
    assertEquals(
        "http://cdn.example.com/a.js", ZcodeHealth.resolve(BASE, "//cdn.example.com/a.js"));
  }
}
