package com.deepseekharness.app.zcode;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;

import java.util.Map;
import org.junit.Test;

/** 原生桥协议：方法白名单、主框架与来源限制、参数与大小边界。 */
public final class ZcodeBridgeProtocolTest {

  private static ZcodeBridgeProtocol.Command parse(
      boolean mainFrame, boolean allowed, String method, Map<String, String> params, int chars)
      throws ZcodeBridgeProtocol.Rejected {
    return ZcodeBridgeProtocol.parse(mainFrame, allowed, method, params, chars);
  }

  @Test
  public void acceptsTheKnownMethods() throws Exception {
    assertEquals(
        "true", parse(true, true, "drawer", Map.of("open", "true"), 30).params().get("open"));
    assertEquals(
        "你好",
        parse(true, true, "share", Map.of("text", " 你好 ", "title", "t"), 40).params().get("text"));
    assertEquals(
        "https://example.com/a",
        parse(true, true, "open-external", Map.of("url", "https://example.com/a"), 60)
            .params()
            .get("url"));
    assertEquals("auth-complete", parse(true, true, "auth-complete", Map.of(), 20).method());
  }

  @Test
  public void rejectsSubFramesAndForeignOrigins() {
    assertEquals(
        ZcodeBridgeProtocol.Reason.NOT_MAIN_FRAME,
        assertThrows(
                ZcodeBridgeProtocol.Rejected.class,
                () -> parse(false, true, "drawer", Map.of("open", "true"), 20))
            .reason());
    assertEquals(
        ZcodeBridgeProtocol.Reason.ORIGIN_DENIED,
        assertThrows(
                ZcodeBridgeProtocol.Rejected.class,
                () -> parse(true, false, "drawer", Map.of("open", "true"), 20))
            .reason());
  }

  @Test
  public void unknownMethodsAreNeverDispatched() {
    for (String method : new String[] {"", "shell", "read-file", "kill", "cookie", "eval"}) {
      assertEquals(
          ZcodeBridgeProtocol.Reason.UNKNOWN_METHOD,
          assertThrows(
                  ZcodeBridgeProtocol.Rejected.class, () -> parse(true, true, method, Map.of(), 20))
              .reason());
    }
  }

  @Test
  public void oversizedMessagesAreRejectedBeforeParsing() {
    assertEquals(
        ZcodeBridgeProtocol.Reason.MESSAGE_TOO_LARGE,
        assertThrows(
                ZcodeBridgeProtocol.Rejected.class,
                () ->
                    parse(
                        true,
                        true,
                        "share",
                        Map.of("text", "x"),
                        ZcodeBridgeProtocol.MAX_MESSAGE_CHARS + 1))
            .reason());
  }

  @Test
  public void externalOpenOnlyAllowsPlainHttps() {
    for (String url :
        new String[] {
          "http://example.com/",
          "file:///etc/passwd",
          "javascript:alert(1)",
          "https://user:pass@x.com/",
          "intent://x#Intent;end",
          ""
        }) {
      assertEquals(
          ZcodeBridgeProtocol.Reason.URL_FORBIDDEN,
          assertThrows(
                  ZcodeBridgeProtocol.Rejected.class,
                  () -> parse(true, true, "open-external", Map.of("url", url), 80))
              .reason());
    }
  }

  @Test
  public void blobNeedsOkStatusAndBoundedBase64() {
    assertEquals(
        ZcodeBridgeProtocol.Reason.STATUS_REJECTED,
        assertThrows(
                ZcodeBridgeProtocol.Rejected.class,
                () -> parse(true, true, "blob-download", Map.of("status", "too-large"), 60))
            .reason());
    assertEquals(
        ZcodeBridgeProtocol.Reason.BAD_PARAMETER,
        assertThrows(
                ZcodeBridgeProtocol.Rejected.class,
                () -> parse(true, true, "blob-download", Map.of("status", "ok", "data", "!!!"), 60))
            .reason());

    String tooBig = "A".repeat(ZcodeBridgeProtocol.MAX_BLOB_BYTES / 3 * 4 + 8);
    assertEquals(
        ZcodeBridgeProtocol.Reason.TOO_LARGE,
        assertThrows(
                ZcodeBridgeProtocol.Rejected.class,
                () ->
                    parse(
                        true,
                        true,
                        "blob-download",
                        Map.of("status", "ok", "data", tooBig),
                        ZcodeBridgeProtocol.MAX_MESSAGE_CHARS))
            .reason());
  }

  @Test
  public void blobSanitizesNameAndMime() throws Exception {
    ZcodeBridgeProtocol.Command command =
        parse(
            true,
            true,
            "blob-download",
            Map.of(
                "status", "ok",
                "data", "aGVsbG8=",
                "name", "../../etc/passwd",
                "mime", "not a mime"),
            80);
    assertEquals("passwd", command.params().get("name"));
    assertEquals("application/octet-stream", command.params().get("mime"));
    assertFalse(command.params().get("name").contains("/"));
  }

  @Test
  public void drawerRequiresAnExplicitBoolean() {
    assertEquals(
        ZcodeBridgeProtocol.Reason.BAD_PARAMETER,
        assertThrows(
                ZcodeBridgeProtocol.Rejected.class,
                () -> parse(true, true, "drawer", Map.of("open", "maybe"), 30))
            .reason());
  }
}
