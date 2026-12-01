package com.deepseekharness.app.zcode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** 从 App 进程直接取页面：健康检查用，只读 GET，不跟随到其它站点的重定向。 */
public final class ZcodeHttpFetch implements ZcodeHealth.Fetch {

  private static final int MAX_BODY = ZcodeHealth.MAX_BODY_BYTES;
  private final int timeoutMs;

  public ZcodeHttpFetch() {
    this(8_000);
  }

  public ZcodeHttpFetch(int timeoutMs) {
    this.timeoutMs = Math.max(1_000, timeoutMs);
  }

  @Override
  public ZcodeHealth.Response get(String url) throws IOException {
    HttpURLConnection connection = null;
    try {
      connection = (HttpURLConnection) new URL(url).openConnection();
      connection.setConnectTimeout(timeoutMs);
      connection.setReadTimeout(timeoutMs);
      connection.setInstanceFollowRedirects(false);
      connection.setRequestProperty("Accept", "text/html,application/javascript,*/*");
      int status = connection.getResponseCode();
      InputStream stream =
          status >= 400 ? connection.getErrorStream() : connection.getInputStream();
      StringBuilder body = new StringBuilder();
      if (stream != null) {
        try (InputStream in = stream) {
          ByteArrayOutputStream buffer = new ByteArrayOutputStream(8192);
          byte[] chunk = new byte[8192];
          int read;
          while ((read = in.read(chunk)) > 0 && buffer.size() < MAX_BODY) {
            buffer.write(chunk, 0, Math.min(read, MAX_BODY - buffer.size()));
          }
          body.append(new String(buffer.toByteArray(), StandardCharsets.UTF_8));
        }
      }
      return new ZcodeHealth.Response(status, body.toString());
    } finally {
      if (connection != null) connection.disconnect();
    }
  }
}
