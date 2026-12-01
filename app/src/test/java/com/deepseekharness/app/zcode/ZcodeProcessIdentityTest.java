package com.deepseekharness.app.zcode;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;

/** 进程身份：PID 只是线索，出生时刻、工作目录、命令行都必须对得上。 */
public final class ZcodeProcessIdentityTest {

  private static final String HOME = "/root/.zcode-cli";

  private static final String PROBE =
      "ZCODE_HOME /root/.zcode-cli\n"
          + "ZCODE_PORT 3030\n"
          + "ZCODE_PORT_OPEN 1\n"
          + "ZCODE_PID 4242\n"
          + "ZCODE_START 998877\n"
          + "ZCODE_CWD /root/.zcode-cli/package\n"
          + "ZCODE_ARG node\n"
          + "ZCODE_ARG bin/zcode.mjs\n"
          + "ZCODE_ARG --web\n"
          + "ZCODE_ARG --port\n"
          + "ZCODE_ARG 3030\n"
          + "ZCODE_ARG --no-open\n";

  @Test
  public void parsesTheProbeBlock() {
    ZcodeProcessIdentity identity = ZcodeProcessIdentity.parse(PROBE);
    assertNotNull(identity);
    assertEquals(4242, identity.pid());
    assertEquals(998877L, identity.startTicks());
    assertEquals("/root/.zcode-cli/package", identity.cwd());
    assertEquals(6, identity.arguments().size());
    assertTrue(identity.isZcode(3030, HOME));
  }

  @Test
  public void rejectsIncompleteProbe() {
    assertNull(ZcodeProcessIdentity.parse(""));
    assertNull(ZcodeProcessIdentity.parse("ZCODE_PID 42\n"));
    assertNull(ZcodeProcessIdentity.parse("ZCODE_PID 42\nZCODE_CWD /root/.zcode-cli/package\n"));
    // 结构完整但不再带 --web：可以解析，但不能被当成 ZCode。
    ZcodeProcessIdentity withoutWeb =
        ZcodeProcessIdentity.parse(PROBE.replace("ZCODE_ARG --web\n", ""));
    assertNotNull(withoutWeb);
    assertFalse(withoutWeb.isZcode(3030, HOME));
  }

  @Test
  public void pidReuseIsDetectedByBirthTime() {
    ZcodeProcessIdentity recorded = ZcodeProcessIdentity.parse(PROBE);
    assertTrue(ZcodeProcessIdentity.matches(recorded, 4242, 998877L));
    // 同一个 PID、不同出生时刻：系统已经把 PID 分配给了别的进程。
    assertFalse(ZcodeProcessIdentity.matches(recorded, 4242, 998878L));
    assertFalse(ZcodeProcessIdentity.matches(recorded, 4243, 998877L));
    assertFalse(ZcodeProcessIdentity.matches(null, 4242, 998877L));
  }

  @Test
  public void wrongCommandLineOrDirectoryIsNotZcode() {
    ZcodeProcessIdentity identity = ZcodeProcessIdentity.parse(PROBE);
    assertFalse(identity.isZcode(3031, HOME));
    assertFalse(identity.isZcode(3030, "/root/.zcode-other"));

    ZcodeProcessIdentity wrongCwd =
        new ZcodeProcessIdentity(
            4242,
            998877L,
            "/root/dsh/workspace",
            List.of("node", "bin/zcode.mjs", "--web", "--port", "3030"));
    assertFalse(wrongCwd.isZcode(3030, HOME));

    ZcodeProcessIdentity wrongEntry =
        new ZcodeProcessIdentity(
            4242,
            998877L,
            HOME + "/package",
            List.of("node", "server.js", "--web", "--port", "3030"));
    assertFalse(wrongEntry.isZcode(3030, HOME));

    ZcodeProcessIdentity noPortFlag =
        new ZcodeProcessIdentity(
            4242, 998877L, HOME + "/package", List.of("node", "bin/zcode.mjs", "--web"));
    assertFalse(noPortFlag.isZcode(3030, HOME));
  }

  @Test
  public void portFlagAcceptsBothForms() {
    ZcodeProcessIdentity equalsForm =
        new ZcodeProcessIdentity(
            7, 5L, HOME + "/package", List.of("node", "bin/zcode.mjs", "--web", "--port=3030"));
    assertTrue(equalsForm.isZcode(3030, HOME));
  }

  @Test
  public void describeDoesNotEchoUnknownArguments() {
    ZcodeProcessIdentity withSecret =
        new ZcodeProcessIdentity(
            9,
            1L,
            HOME + "/package",
            List.of("node", "bin/zcode.mjs", "--web", "--port", "3030", "--token", "secret-value"));
    String described = withSecret.describe();
    assertFalse(described.contains("secret-value"));
    assertTrue(described.contains("bin/zcode.mjs"));
  }
}
