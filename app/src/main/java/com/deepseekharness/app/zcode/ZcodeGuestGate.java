package com.deepseekharness.app.zcode;

import android.content.Context;

/**
 * 启动前必须通过的 Guest 前置条件。
 *
 * <p>ZCode 依赖共享 Ubuntu 环境，不依赖 DSH 的聊天 Web 服务。维护、停止或待恢复时直接拒绝，
 * 避免和备份/升级抢同一套 rootfs，也避免"装完才发现环境不可用"。
 *
 * <p>状态取不到时<b>不再</b>放行：Guest 检查抛异常意味着无法判断环境是否正在被维护、迁移或修复，
 * 此时继续启动会在一个状态不明的 rootfs 上写文件、起进程。这里明确返回 {@code CHECK_FAILED}，
 * 由上层显示这条原因，而不是把异常吞掉当作"没问题"。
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
      // 状态不明时不能默认继续：Guest 可能正在迁移/修复，写入会毁掉进行中的事务。
      return "CHECK_FAILED";
    }
    return null;
  }
}
