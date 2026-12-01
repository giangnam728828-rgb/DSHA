package com.deepseekharness.app.zcode;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 状态机只允许经过中间状态，任何跳步都必须被拒绝。 */
public final class ZcodeRuntimeStateTest {

  @Test
  public void happyPathWalksEveryStage() {
    ZcodeRuntimeState[] path = {
      ZcodeRuntimeState.STOPPED,
      ZcodeRuntimeState.CHECKING_GUEST,
      ZcodeRuntimeState.INSTALLING,
      ZcodeRuntimeState.STARTING,
      ZcodeRuntimeState.VERIFYING,
      ZcodeRuntimeState.READY,
      ZcodeRuntimeState.STOPPING,
      ZcodeRuntimeState.STOPPED
    };
    for (int index = 0; index < path.length - 1; index++) {
      assertTrue(
          path[index] + "->" + path[index + 1], path[index].canTransitionTo(path[index + 1]));
    }
  }

  @Test
  public void cannotJumpStraightToReady() {
    assertFalse(ZcodeRuntimeState.STOPPED.canTransitionTo(ZcodeRuntimeState.READY));
    assertFalse(ZcodeRuntimeState.CHECKING_GUEST.canTransitionTo(ZcodeRuntimeState.READY));
    assertFalse(ZcodeRuntimeState.FAILED.canTransitionTo(ZcodeRuntimeState.READY));
    assertFalse(ZcodeRuntimeState.STOPPED.canTransitionTo(ZcodeRuntimeState.STARTING));
  }

  @Test
  public void degradationAndRecoveryStayLegal() {
    assertTrue(ZcodeRuntimeState.READY.canTransitionTo(ZcodeRuntimeState.DEGRADED));
    assertTrue(ZcodeRuntimeState.DEGRADED.canTransitionTo(ZcodeRuntimeState.READY));
    assertTrue(ZcodeRuntimeState.DEGRADED.canTransitionTo(ZcodeRuntimeState.CHECKING_GUEST));
    assertTrue(ZcodeRuntimeState.FAILED.canTransitionTo(ZcodeRuntimeState.CHECKING_GUEST));
    assertTrue(ZcodeRuntimeState.STOPPING.canTransitionTo(ZcodeRuntimeState.FAILED));
    assertFalse(ZcodeRuntimeState.STOPPING.canTransitionTo(ZcodeRuntimeState.READY));
  }

  @Test
  public void repeatedStateIsIdempotentAndBusyIsExplicit() {
    for (ZcodeRuntimeState state : ZcodeRuntimeState.values()) {
      assertTrue(state.canTransitionTo(state));
    }
    assertTrue(ZcodeRuntimeState.STARTING.isBusy());
    assertFalse(ZcodeRuntimeState.READY.isBusy());
    assertTrue(ZcodeRuntimeState.DEGRADED.isServing());
    assertFalse(ZcodeRuntimeState.FAILED.isServing());
  }
}
