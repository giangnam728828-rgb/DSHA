package com.deepseekharness.app.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import androidx.webkit.Profile;

import com.deepseekharness.app.util.Constants;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * 两套工作台的隔离边界：Profile 名、页面来源、端口三者都不能和 DSH 重合。
 *
 * <p>这里断言的是"设计上的隔离面"，不需要真的起 WebView；真机上的 Cookie 独立性由
 * Profile 容器保证，验收时单独验证。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public final class ZcodeProfileIsolationTest {

  @Test
  public void zcodeUsesItsOwnNamedProfile() {
    assertNotEquals(Profile.DEFAULT_PROFILE_NAME, ZcodeWebScripts.PROFILE);
    assertEquals("dsha-zcode", ZcodeWebScripts.PROFILE);
    // 名字带 dsha- 前缀，避免和系统里其他应用的 profile 撞名。
    assertTrue(ZcodeWebScripts.PROFILE.startsWith("dsha-"));
  }

  @Test
  public void zcodePortDiffersFromDshWebPort() {
    assertNotEquals(Constants.DSH_WEB_PORT, ZcodeWebSession.PORT);
    assertEquals(3030, ZcodeWebSession.PORT);
  }

  @Test
  public void dshPortIsNeverInsideZcodeScope() {
    String dsh = "http://127.0.0.1:" + Constants.DSH_WEB_PORT + "/";
    assertFalse(ZcodeWebScripts.isAllowedOrigin(dsh));
    assertFalse(ZcodeWebSession.isZcodeUrl(dsh));
    assertFalse(
        ZcodeWebScripts.allowedOrigins().contains("http://127.0.0.1:" + Constants.DSH_WEB_PORT));
  }

  @Test
  public void twoPlatformsDoNotSharePageIdentity() {
    String zcode = ZcodeWebSession.defaultPageUrl();
    String dsh = "http://127.0.0.1:" + Constants.DSH_WEB_PORT + "/";
    assertNotEquals(zcode, dsh);
    // ZCode 的备用主机名也只指向自己的端口，不会变成 DSH 的地址。
    assertEquals(
        "http://localhost:3030/",
        ZcodeWebSession.pageUrl(ZcodeWebSession.FALLBACK_HOST, ZcodeWebSession.PORT));
  }

  @Test
  public void fallbackHostIsStillLocalOnly() {
    String fallback = ZcodeWebSession.pageUrl(ZcodeWebSession.FALLBACK_HOST, ZcodeWebSession.PORT);
    assertTrue(ZcodeWebSession.isZcodeUrl(fallback));
    assertTrue(ZcodeWebScripts.isAllowedOrigin(fallback));
    assertFalse(ZcodeWebSession.isZcodeUrl("http://10.0.2.2:3030/"));
  }
}
