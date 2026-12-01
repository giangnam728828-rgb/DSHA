package com.deepseekharness.app.zcode;

import java.io.IOException;

/**
 * ZCode 运行时的受控命令面。
 *
 * <p>命令分成两类，绝不能混用：
 *
 * <ul>
 *   <li><b>短命控制命令</b>（{@link #inspect()}、{@link #install()}、{@link #start()}、{@link
 *       #stop()}、{@link #probe()}、{@link #checkpoint()}、{@link #releaseCheckpoint()}）由一次性
 *       proot 进程执行，必须有超时、必须回收退出码；
 *   <li><b>长期运行命令</b>（{@link #launchService()}）只负责交出 Node Web 服务的前台进程句柄，
 *       生命周期由 {@link ZcodeProcessOwner} 持有。它不能走任何"超时即强杀"的短命路径：杀启动器
 *       等于杀服务本身。
 * </ul>
 *
 * <p>脚本细节、proot 参数和 Guest 路径都留在实现里；单元测试替换成夹具即可覆盖状态机与安全判定，
 * 不需要真的开一个 Guest。
 */
public interface ZcodeControl {

  /**
   * 一条控制命令的完整结果。
   *
   * <p>只把 stdout 当判据是不够的：脚本被超时强杀、退出码非零、以及"文本里恰好出现成功标记"
   * 都必须能被上层区分。{@code timedOut} 为真时永远不算成功，即使进程在终止前打印过成功标记。
   */
  record CommandResult(String output, int exitCode, boolean timedOut, long elapsedMs) {

    public static CommandResult ok(String output, long elapsedMs) {
      return new CommandResult(output == null ? "" : output, 0, false, elapsedMs);
    }

    public static CommandResult failed(String output, int exitCode, long elapsedMs) {
      return new CommandResult(output == null ? "" : output, exitCode, false, elapsedMs);
    }

    public static CommandResult timedOut(String output, long elapsedMs) {
      return new CommandResult(output == null ? "" : output, -1, true, elapsedMs);
    }

    /** 只有正常退出且退出码为 0 才算完成；被强杀的进程永远不满足。 */
    public boolean completed() {
      return !timedOut && exitCode == 0;
    }

    /** 诊断用的一行摘要；不含命令原文，避免把参数里的凭据带进日志。 */
    public String describe() {
      return "exit=" + exitCode + " timedOut=" + (timedOut ? 1 : 0) + " " + elapsedMs + "ms";
    }
  }

  /** 只读检查：Node 版本、安装完整性、可用空间。不下载、不启动。 */
  CommandResult inspect() throws IOException;

  /** 安装或修复；必须幂等，已就绪时立即返回。 */
  CommandResult install() throws IOException;

  /**
   * 启动前的一次性判定：已有可确认实例、端口被占用、还是可以新起。
   *
   * <p>它<b>不</b>负责拉起服务。真正的服务进程由 {@link #launchService()} 交出，并由 {@link
   * ZcodeProcessOwner} 持有；否则 proot 退出时会连带清掉后台子进程。
   */
  CommandResult start() throws IOException;

  /** 停止；身份无法确认时必须拒绝，不得按端口杀进程。 */
  CommandResult stop() throws IOException;

  /** 只读探测：端口、进程身份、页面健康。 */
  CommandResult probe() throws IOException;

  /**
   * 交出 ZCode Node Web 服务的前台进程。
   *
   * <p>调用方持有返回的 {@link Process} 直到服务退出；Node 必须以容器主进程方式运行（{@code exec
   * node bin/zcode.mjs ...}），不能后台化。返回后调用方必须持续读取输出并监控退出。
   */
  Process launchService() throws IOException;

  /**
   * 重装前为现有安装留一份回退副本。
   *
   * <p>只在用户明确要求修复时使用。健康验收通过前不得删除它，否则回退能力只存在几秒。
   */
  default CommandResult checkpoint() throws IOException {
    return CommandResult.ok("CHECKPOINT_SKIPPED", 0);
  }

  /** 新服务通过健康验收后再释放回退副本。 */
  default CommandResult releaseCheckpoint() throws IOException {
    return CommandResult.ok("CHECKPOINT_RELEASED", 0);
  }
}
