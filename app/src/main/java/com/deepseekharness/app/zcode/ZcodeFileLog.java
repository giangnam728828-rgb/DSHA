package com.deepseekharness.app.zcode;

import android.content.Context;

import com.deepseekharness.app.util.SensitiveData;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * ZCode 专属运行日志：单文件上限 96 KiB，写满后滚动一份，再写满就覆盖最旧的。
 *
 * <p>只记录阶段、结论与错误码。输出摘要先过 {@link SensitiveData#redact(String)}，避免把
 * 页面回显的凭据写进文件；日志本身不参与状态判定。
 */
public final class ZcodeFileLog implements ZcodeLog {

  static final long MAX_BYTES = 96 * 1024;
  private static final int MAX_DETAIL = 600;

  private final File file;
  private final File rotated;
  private final SimpleDateFormat stamp = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.ROOT);

  public ZcodeFileLog(Context context) {
    File directory = new File(context.getApplicationContext().getFilesDir(), "zcode");
    this.file = new File(directory, "runtime.log");
    this.rotated = new File(directory, "runtime.log.1");
  }

  @Override
  public synchronized void event(String stage, String detail) {
    String safeStage = stage == null || stage.isEmpty() ? "EVENT" : stage;
    String safeDetail = SensitiveData.redact(detail == null ? "" : detail);
    safeDetail = safeDetail.replace('\n', ' ').replace('\r', ' ');
    if (safeDetail.length() > MAX_DETAIL) safeDetail = safeDetail.substring(0, MAX_DETAIL) + "…";
    String line =
        stamp.format(new Date()) + " " + safeStage + (safeDetail.isEmpty() ? "" : " " + safeDetail);
    try {
      File directory = file.getParentFile();
      if (directory != null && !directory.isDirectory() && !directory.mkdirs()) return;
      if (file.length() + line.length() + 2 > MAX_BYTES) rotate();
      try (FileOutputStream out = new FileOutputStream(file, true)) {
        out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
      }
    } catch (IOException | RuntimeException ignored) {
      // 日志写不进去不能影响运行时本身。
    }
  }

  private void rotate() {
    if (rotated.exists() && !rotated.delete()) return;
    if (file.exists() && !file.renameTo(rotated)) {
      // 改名失败时退化为截断，保证文件不会无限增长。
      try (FileOutputStream out = new FileOutputStream(file, false)) {
        out.write(new byte[0]);
      } catch (IOException ignored) {
        // 下一次写入仍会尝试；不在这里放大错误。
      }
    }
  }

  /** 诊断导出用：只给路径，不读内容。 */
  public File file() {
    return file;
  }
}
