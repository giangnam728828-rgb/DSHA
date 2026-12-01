package com.deepseekharness.app.zcode;

import android.content.Context;

/**
 * 启动前必须通过的 Guest 前置条件。
 *
 * <p>ZCode 依赖共享 Ubuntu 环境，不依赖 DSH 的聊天 Web 服务。维护、停止或待恢复时直接拒绝，
 * 避免和备份/升级抢同一套 rootfs，也避免"装完才发现环境不可用"。
 */
public final class ZcodeGuestGate implements ZcodeRuntimeManager.GuestGate {

  private final Context context;

  public ZcodeGuestGate(Context context) {
    this.context = context.getApplicationContext();
  }

  @Override
  public String blocker() {
    try {
      com.deepseekharness.app.runtime.ProotBootstrap boot =
          new com.deepseekharness.app.runtime.ProotBootstrap(context, false);
      if (!boot.isEnvironmentInstalled()) return "ENV_NOT_INSTALLED";
      if (!boot.isEnvironmentReady()) return "ENV_NOT_READY";
      if (com.deepseekharness.app.core.MaintenanceCoordinator.isEnvironmentTaskBusy()) {
        return "MAINTENANCE";
      }
      if (com.deepseekharness.app.core.EnvironmentAccess.needsRecovery(
          com.deepseekharness.app.core.HarnessController.get(context))) {
        return "NEEDS_RECOVERY";
      }
    } catch (Throwable unavailable) {
      // 状态取不到时不在前置条件上拦人：真正的失败会由启动脚本原样报出来。
      return null;
    }
    return null;
  }
}
