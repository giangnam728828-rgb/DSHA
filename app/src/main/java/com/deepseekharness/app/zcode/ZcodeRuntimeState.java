package com.deepseekharness.app.zcode;

/**
 * ZCode 服务的生命周期状态。
 *
 * <p>唯一权威来源是 {@link ZcodeRuntimeManager}：Activity 只读它、订阅它，不自己维护第二套
 * "进程还在不在"的判断。合法迁移集中在 {@link #canTransitionTo(ZcodeRuntimeState)}，任何
 * 组件想直接改状态都必须先过这一关。
 */
public enum ZcodeRuntimeState {
  /** 服务没有运行。 */
  STOPPED,
  /** 正在检查 Ubuntu Guest、维护占用与恢复需求。 */
  CHECKING_GUEST,
  /** 正在安装或修复 ZCode 运行时。 */
  INSTALLING,
  /** 正在启动 ZCode 服务。 */
  STARTING,
  /** 进程已经拉起，正在验证身份与 HTTP 页面。 */
  VERIFYING,
  /** 通过健康检查，可以加载页面。 */
  READY,
  /** 服务存在，但身份或页面健康检查不完整。 */
  DEGRADED,
  /** 正在停止服务。 */
  STOPPING,
  /** 启动、安装或运行失败；{@link ZcodeRuntimeManager#detail()} 给出原因。 */
  FAILED;

  /** 是否占用串行操作位：这些状态下不允许再排第二个启动/停止。 */
  public boolean isBusy() {
    return this == CHECKING_GUEST
        || this == INSTALLING
        || this == STARTING
        || this == VERIFYING
        || this == STOPPING;
  }

  /** 是否认为服务可用（页面可以打开）。 */
  public boolean isServing() {
    return this == READY || this == DEGRADED;
  }

  /**
   * 合法迁移表。
   *
   * <p>同一状态重复设置视为幂等，允许；其余跨状态跳步都必须经停中间状态，避免
   * "从 STOPPED 直接跳到 READY"这种掩盖失败路径的写法。
   */
  public boolean canTransitionTo(ZcodeRuntimeState next) {
    if (next == null || next == this) return true;
    return switch (this) {
      case STOPPED -> next == CHECKING_GUEST;
      case CHECKING_GUEST ->
          next == INSTALLING || next == STARTING || next == STOPPED || next == FAILED;
      case INSTALLING -> next == STARTING || next == STOPPED || next == FAILED;
      case STARTING -> next == VERIFYING || next == STOPPING || next == STOPPED || next == FAILED;
      case VERIFYING -> next == READY || next == DEGRADED || next == STOPPING || next == FAILED;
      case READY ->
          next == CHECKING_GUEST || next == DEGRADED || next == STOPPING || next == FAILED;
      case DEGRADED ->
          next == CHECKING_GUEST || next == READY || next == STOPPING || next == FAILED;
      case STOPPING -> next == STOPPED || next == DEGRADED || next == FAILED;
      case FAILED -> next == CHECKING_GUEST || next == STOPPING || next == STOPPED;
    };
  }
}
