package com.deepseekharness.app.zcode;

import java.util.Locale;

/**
 * 下载文件名净化：网页给的名字只当建议，不能变成任意路径。
 *
 * <p>去掉目录分隔符、控制字符、前导点与保留字符，限制长度并保留扩展名；处理
 * {@code filename*=UTF-8''…} 这种 RFC 5987 形式。结果永远是一个纯文件名，不含任何 {@code /}。
 */
public final class ZcodeFileName {

  private static final int MAX_LENGTH = 120;
  private static final String FALLBACK = "zcode-file";

  private ZcodeFileName() {}

  public static String sanitize(String raw) {
    String name = raw == null ? "" : raw.trim();
    if (name.isEmpty()) return FALLBACK;
    String lower = name.toLowerCase(Locale.ROOT);
    int encoded = lower.indexOf("filename*=");
    if (encoded >= 0) {
      String value = name.substring(encoded + "filename*=".length()).trim();
      int quote = value.indexOf("''");
      if (quote >= 0) value = value.substring(quote + 2);
      name = percentDecode(value);
    } else {
      int plain = lower.indexOf("filename=");
      if (plain >= 0) name = name.substring(plain + "filename=".length()).trim();
    }
    if (name.startsWith("\"") && name.endsWith("\"") && name.length() > 1) {
      name = name.substring(1, name.length() - 1);
    }
    name = name.replace('\\', '/');
    int slash = name.lastIndexOf('/');
    if (slash >= 0) name = name.substring(slash + 1);
    StringBuilder safe = new StringBuilder(name.length());
    for (int index = 0; index < name.length(); index++) {
      char value = name.charAt(index);
      if (value < 0x20 || value == 0x7f || "\\:*?\"<>|".indexOf(value) >= 0) {
        safe.append('_');
      } else {
        safe.append(value);
      }
    }
    String cleaned = safe.toString().trim();
    while (cleaned.startsWith(".")) cleaned = cleaned.substring(1);
    if (cleaned.isEmpty()) return FALLBACK;
    if (cleaned.length() > MAX_LENGTH) {
      int dot = cleaned.lastIndexOf('.');
      String extension = dot > 0 && cleaned.length() - dot <= 12 ? cleaned.substring(dot) : "";
      cleaned = cleaned.substring(0, MAX_LENGTH - extension.length()) + extension;
    }
    return cleaned;
  }

  /** 只做一次有界百分号解码；非法序列原样保留，不抛异常。 */
  static String percentDecode(String value) {
    if (value == null || value.indexOf('%') < 0) return value;
    java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream(value.length());
    for (int index = 0; index < value.length(); index++) {
      char current = value.charAt(index);
      if (current == '%' && index + 2 < value.length()) {
        int high = Character.digit(value.charAt(index + 1), 16);
        int low = Character.digit(value.charAt(index + 2), 16);
        if (high >= 0 && low >= 0) {
          bytes.write((high << 4) + low);
          index += 2;
          continue;
        }
      }
      byte[] rest = String.valueOf(current).getBytes(java.nio.charset.StandardCharsets.UTF_8);
      bytes.write(rest, 0, rest.length);
    }
    return new String(bytes.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
  }
}
