package com.deepseekharness.app.zcode;

import android.util.Base64;

import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ZCode 原生桥：把页面消息翻译成受控的原生动作。
 *
 * <p>能力面只有"抽屉状态、分享、打开 https、保存 blob 导出、适配器自报、登录完成"。没有
 * 任意文件路径读写、没有 Shell、没有进程操作、没有 Cookie 查询，也不读取 DSH 的任何认证
 * 信息。参数先过 {@link ZcodeBridgeProtocol}，再解码字节，最后才调用宿主。
 */
public final class ZcodeBridge {

  public interface Host {
    void onDrawer(boolean open);

    void onShare(String text, String title);

    void onOpenExternal(String url);

    boolean onSaveDownload(String name, String mime, byte[] data);

    void onAdapter(String status, String version);

    void onAuthComplete();

    /** 打开原生项目目录选择器；路径由原生选择后写入，页面无法指定。 */
    void onPickWorkspace();

    void onRejected(String reason);
  }

  private final Host host;

  public ZcodeBridge(Host host) {
    this.host = host;
  }

  public void handle(String message, boolean mainFrame, boolean allowedOrigin) {
    if (host == null || message == null) return;
    Map<String, String> raw = new LinkedHashMap<>();
    String method;
    try {
      if (message.length() > ZcodeBridgeProtocol.MAX_MESSAGE_CHARS) {
        host.onRejected(ZcodeBridgeProtocol.Reason.MESSAGE_TOO_LARGE.name());
        return;
      }
      JSONObject payload = new JSONObject(message);
      method = payload.optString("type", "");
      for (String key :
          new String[] {
            "open", "text", "title", "url", "name", "mime", "data", "status", "version"
          }) {
        if (!payload.has(key)) continue;
        String value = payload.optString(key, null);
        if (value != null) raw.put(key, value);
      }
    } catch (Exception malformed) {
      host.onRejected(ZcodeBridgeProtocol.Reason.BAD_PARAMETER.name());
      return;
    }
    ZcodeBridgeProtocol.Command command;
    try {
      command = ZcodeBridgeProtocol.parse(mainFrame, allowedOrigin, method, raw, message.length());
    } catch (ZcodeBridgeProtocol.Rejected rejected) {
      host.onRejected(rejected.reason().name());
      return;
    }
    dispatch(command);
  }

  private void dispatch(ZcodeBridgeProtocol.Command command) {
    Map<String, String> params = command.params();
    switch (command.method()) {
      case "drawer" -> host.onDrawer("true".equals(params.get("open")));
      case "share" -> host.onShare(params.get("text"), params.get("title"));
      case "open-external" -> host.onOpenExternal(params.get("url"));
      case "blob-download" -> saveBlob(params);
      case "adapter" -> host.onAdapter(params.get("status"), params.get("version"));
      case "auth-complete" -> host.onAuthComplete();
      case "pick-workspace" -> host.onPickWorkspace();
      default -> host.onRejected(ZcodeBridgeProtocol.Reason.UNKNOWN_METHOD.name());
    }
  }

  private void saveBlob(Map<String, String> params) {
    byte[] bytes;
    try {
      bytes = Base64.decode(params.get("data"), Base64.DEFAULT);
    } catch (IllegalArgumentException malformed) {
      host.onRejected(ZcodeBridgeProtocol.Reason.BAD_PARAMETER.name());
      return;
    }
    if (bytes.length > ZcodeBridgeProtocol.MAX_BLOB_BYTES) {
      host.onRejected(ZcodeBridgeProtocol.Reason.TOO_LARGE.name());
      return;
    }
    if (!host.onSaveDownload(params.get("name"), params.get("mime"), bytes)) {
      host.onRejected(ZcodeBridgeProtocol.Reason.STATUS_REJECTED.name());
    }
  }
}
