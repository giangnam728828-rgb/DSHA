package com.deepseekharness.app.zcode;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 测试用的进程替身：可以按行喂输出、按需要退出，退出前一直"存活"。
 *
 * <p>Android 的 {@link Process} 在 JVM 单测里没法真的 fork，所以进程生命周期相关的行为（持续输出、
 * 退出码、销毁、单实例）只能用一个可控替身来证明。它只服务测试，不进入生产代码。
 */
final class ZcodeFakeProcess extends Process {

  private final Channel output = new Channel();
  private final CountDownLatch finished = new CountDownLatch(1);
  private volatile int code;
  private volatile boolean destroyed;

  ZcodeFakeProcess print(String line) {
    output.write(line + "\n");
    return this;
  }

  void exit(int exitCode) {
    if (finished.getCount() == 0) return;
    code = exitCode;
    output.close();
    finished.countDown();
  }

  boolean destroyed() {
    return destroyed;
  }

  @Override
  public OutputStream getOutputStream() {
    return OutputStream.nullOutputStream();
  }

  @Override
  public InputStream getInputStream() {
    return output;
  }

  @Override
  public InputStream getErrorStream() {
    return new Channel();
  }

  @Override
  public int waitFor() throws InterruptedException {
    finished.await();
    return code;
  }

  @Override
  public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
    return finished.await(timeout, unit);
  }

  @Override
  public int exitValue() {
    if (finished.getCount() > 0) throw new IllegalThreadStateException();
    return code;
  }

  @Override
  public void destroy() {
    destroyed = true;
    exit(143);
  }

  @Override
  public boolean isAlive() {
    return finished.getCount() > 0;
  }

  /** 阻塞式字节通道：模拟"进程还在跑、日志持续输出"。 */
  private static final class Channel extends InputStream {
    private final LinkedBlockingQueue<byte[]> chunks = new LinkedBlockingQueue<>();
    private byte[] current;
    private int offset;
    private volatile boolean closed;

    void write(String text) {
      chunks.add(text.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public void close() {
      closed = true;
    }

    @Override
    public int read() throws IOException {
      byte[] one = new byte[1];
      return read(one, 0, 1) <= 0 ? -1 : one[0] & 0xff;
    }

    @Override
    public int read(byte[] buffer, int start, int length) throws IOException {
      while (true) {
        if (current == null) {
          if (closed && chunks.isEmpty()) return -1;
          try {
            current = chunks.poll(20, TimeUnit.MILLISECONDS);
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return -1;
          }
          offset = 0;
          if (current == null) continue;
        }
        int take = Math.min(current.length - offset, length);
        System.arraycopy(current, offset, buffer, start, take);
        offset += take;
        if (offset >= current.length) current = null;
        return take;
      }
    }
  }
}
