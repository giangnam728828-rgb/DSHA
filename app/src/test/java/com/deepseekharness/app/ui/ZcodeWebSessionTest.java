package com.deepseekharness.app.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** ZCode 页面状态：来源判定、代次互斥与恢复语义。纯 JVM 测试，不碰 Android。 */
public final class ZcodeWebSessionTest {

  @Test
  public void pageUrlStaysOnZcodePort() {
    assertEquals("http://127.0.0.1:3030/", ZcodeWebSession.defaultPageUrl());
    assertEquals("http://localhost:3030/", ZcodeWebSession.pageUrl("localhost", 3030));
  }

  @Test
  public void zcodeUrlAcceptsOnlyOwnOrigin() {
    assertTrue(ZcodeWebSession.isZcodeUrl("http://127.0.0.1:3030/"));
    assertTrue(ZcodeWebSession.isZcodeUrl("http://127.0.0.1:3030/assets/index.js"));
    assertTrue(ZcodeWebSession.isZcodeUrl("http://localhost:3030/"));
    assertTrue(ZcodeWebSession.isZcodeUrl("blob:http://127.0.0.1:3030/abc"));

    // DSH 自己的端口、外部站点、缺省端口都不能当成 ZCode。
    assertFalse(ZcodeWebSession.isZcodeUrl("http://127.0.0.1:3080/"));
    assertFalse(ZcodeWebSession.isZcodeUrl("http://127.0.0.1/"));
    assertFalse(ZcodeWebSession.isZcodeUrl("https://chat.z.ai/"));
    assertFalse(ZcodeWebSession.isZcodeUrl("file:///data/local/tmp/x"));
    assertFalse(ZcodeWebSession.isZcodeUrl(null));
  }

  @Test
  public void authHostCoversOfficialLoginButNotOthers() {
    assertTrue(ZcodeWebSession.isAuthHost("https://chat.z.ai/api/oauth/authorize"));
    assertTrue(ZcodeWebSession.isAuthHost("https://zcode.z.ai/app/oauth/login"));
    assertTrue(ZcodeWebSession.isAuthHost("zcode://oauth/callback?code=x"));

    assertFalse(ZcodeWebSession.isAuthHost("https://example.com/"));
    assertFalse(ZcodeWebSession.isAuthHost("https://z.ai.evil.example/"));
    assertFalse(ZcodeWebSession.isAuthHost("http://chat.z.ai/"));
  }

  @Test
  public void staleGenerationCannotOverrideNewState() {
    ZcodeWebSession session = new ZcodeWebSession();
    int first = session.getGeneration();
    session.beginLoad("http://127.0.0.1:3030/", first);
    session.markReady("http://127.0.0.1:3030/", first);
    assertEquals(ZcodeWebSession.Phase.READY, session.getPhase());

    int second = session.advanceGeneration();
    assertNotEquals(first, second);
    session.beginLoad("http://127.0.0.1:3030/next", second);
    // 旧代次的迟到回调不得把新页面标成失败或就绪。
    session.markFailed("stale", first);
    assertEquals(ZcodeWebSession.Phase.LOADING, session.getPhase());
    session.markReady("http://127.0.0.1:3030/next", second);
    assertEquals(ZcodeWebSession.Phase.READY, session.getPhase());
    assertEquals("http://127.0.0.1:3030/next", session.getCurrentUrl());
  }

  @Test
  public void serviceLossAsksForReloadWhilePlainFailureDoesNot() {
    ZcodeWebSession session = new ZcodeWebSession();
    assertTrue("全新实例需要加载", session.needsReload());

    session.markReady("http://127.0.0.1:3030/", session.getGeneration());
    assertFalse("页面正常时前后台切换不重载", session.needsReload());

    session.markServiceLost("connection refused", session.getGeneration());
    assertTrue("服务没了必须重连", session.needsReload());

    session.markReady("http://127.0.0.1:3030/", session.getGeneration());
    session.markFailed("dns", session.getGeneration());
    assertFalse("普通加载失败由重试按钮处理，不强制重载", session.needsReload());
  }

  @Test
  public void lastGoodUrlFallsBackToDefaultPage() {
    ZcodeWebSession session = new ZcodeWebSession();
    assertEquals(ZcodeWebSession.defaultPageUrl(), session.getLastGoodUrl());
    session.markReady("http://127.0.0.1:3030/task/1", session.getGeneration());
    assertEquals("http://127.0.0.1:3030/task/1", session.getLastGoodUrl());
  }

  @Test
  public void identitiesAreDistinctPerInstance() {
    ZcodeWebSession first = new ZcodeWebSession();
    ZcodeWebSession second = new ZcodeWebSession();
    assertNotEquals(first.getIdentity(), second.getIdentity());
    assertTrue(first.getIdentity().startsWith("zcode-"));
  }
}
