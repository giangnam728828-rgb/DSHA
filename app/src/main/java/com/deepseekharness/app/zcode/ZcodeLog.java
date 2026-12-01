package com.deepseekharness.app.zcode;

/** ZCode 运行日志的落点；与 DSH 的业务日志分开，不含 Token、Cookie 或授权码。 */
public interface ZcodeLog {
  void event(String stage, String detail);

  /** 测试与降级路径用：不写任何地方。 */
  ZcodeLog NONE =
      new ZcodeLog() {
        @Override
        public void event(String stage, String detail) {}
      };
}
