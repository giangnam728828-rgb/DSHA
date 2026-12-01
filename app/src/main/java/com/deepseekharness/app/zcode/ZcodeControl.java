package com.deepseekharness.app.zcode;

import java.io.IOException;

/**
 * ZCode 运行时的受控命令面。
 *
 * <p>管理器只需要四个动作：看清楚现状、装/修、启动、停止。脚本细节、proot 参数和 Guest
 * 路径都留在实现里；单元测试替换成夹具即可覆盖状态机与安全判定，不需要真的开一个 Guest。
 */
public interface ZcodeControl {

  /** 只读检查：Node 版本、安装完整性、可用空间。不下载、不启动。 */
  String inspect() throws IOException;

  /** 安装或修复；必须幂等，已就绪时立即返回。 */
  String install() throws IOException;

  /** 启动或复用；端口被别人占用时必须失败而不是清理端口。 */
  String start() throws IOException;

  /** 停止；身份无法确认时必须拒绝，不得按端口杀进程。 */
  String stop() throws IOException;

  /** 只读探测：端口、进程身份、页面健康。 */
  String probe() throws IOException;
}
