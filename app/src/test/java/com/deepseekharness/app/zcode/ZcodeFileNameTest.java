package com.deepseekharness.app.zcode;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 下载文件名：只留下纯文件名，不允许路径、控制字符或超长扩展名。 */
public final class ZcodeFileNameTest {

  @Test
  public void keepsOrdinaryNames() {
    assertEquals("report.pdf", ZcodeFileName.sanitize("report.pdf"));
    assertEquals("会议纪要 2026.md", ZcodeFileName.sanitize("会议纪要 2026.md"));
  }

  @Test
  public void stripsDirectoriesAndControlCharacters() {
    assertEquals("passwd", ZcodeFileName.sanitize("../../etc/passwd"));
    assertEquals("x.txt", ZcodeFileName.sanitize("C:\\Users\\a\\x.txt"));
    assertEquals("a_b.txt", ZcodeFileName.sanitize("a\u0000b.txt"));
    assertFalse(ZcodeFileName.sanitize("a/b/c.txt").contains("/"));
  }

  @Test
  public void handlesContentDispositionForms() {
    assertEquals("报告.pdf", ZcodeFileName.sanitize("attachment; filename=\"报告.pdf\""));
    assertEquals(
        "报告 2026.pdf",
        ZcodeFileName.sanitize("attachment; filename*=UTF-8''%E6%8A%A5%E5%91%8A%202026.pdf"));
  }

  @Test
  public void fallsBackForEmptyOrDotOnlyNames() {
    assertEquals("zcode-file", ZcodeFileName.sanitize(""));
    assertEquals("zcode-file", ZcodeFileName.sanitize(null));
    assertEquals("zcode-file", ZcodeFileName.sanitize("..."));
    assertEquals("zcode-file", ZcodeFileName.sanitize("/"));
  }

  @Test
  public void boundsLengthButKeepsTheExtension() {
    String longName = "a".repeat(400) + ".tar.gz";
    String safe = ZcodeFileName.sanitize(longName);
    assertTrue(safe.length() <= 120);
    assertTrue(safe.endsWith(".gz"));
  }

  @Test
  public void reservedCharactersBecomeUnderscores() {
    assertEquals("a_b_c_d.txt", ZcodeFileName.sanitize("a:b*c?d.txt"));
  }
}
