# ZCode 双工作台改造（第一阶段 + 第二阶段）

基线：`4099d0e`（main，2026-11-24），DSHA 0.2.2 / build357，ZCode CLI 3.17.1。
本阶段不升级 DSH 运行时、不更换 ZCode 版本、不改应用包名与签名身份。

## 一、目标

让 ZCode 在 DSHA 内拥有独立页面、独立登录环境与适合手机的聊天交互，同时不改变
DeepSeek Harness 的任何现有行为。

## 二、页面与登录隔离

| 项目 | DeepSeek Harness | ZCode |
| --- | --- | --- |
| 入口 Activity | `WebPreviewActivity` | `ZcodeWebActivity` |
| WebView 实例 | `BrowserPageKeeper` | `ZcodePageKeeper` |
| 页面状态 | `PreviewPageSession` | `ZcodeWebSession` |
| 存储 Profile | 默认 Profile | `dsha-zcode` |
| 本地地址 | `127.0.0.1:3080` | `127.0.0.1:3030` |
| 页面脚本 | `WebPageScripts` | `ZcodeWebScripts` |

- ZCode 不再调用 `WebPreviewActivity.intent()`、`PreviewAuth`、`BrowserConversationRoute`、
  `HarnessController.getReadyWebPageIdentity()`、`exchangeDshAuthCookie()`。
- 多 Profile 不可用时（`WebViewFeature.MULTI_PROFILE` 缺失）退回 `localhost:3030` 主机名，
  靠 Cookie 域与 DSH 的 `127.0.0.1` 分开；不会退回共用默认 Profile。
- 两条路径都不会清空全局 Cookie，也不会把 DSH 的 Token 注入 ZCode。

## 三、启动顺序

`ZcodeActivity` 改为固定顺序，环境问题在安装之前暴露：

1. 共享 Ubuntu Guest 是否安装并可用（`ProotBootstrap.isEnvironmentInstalled/isEnvironmentReady`）；
2. 是否有不允许并发的环境维护（`MaintenanceCoordinator.isEnvironmentTaskBusy`）；
3. 是否需要恢复（`EnvironmentAccess.needsRecovery`）；
4. 安装/检查 ZCode 运行时；
5. 启动 3030 服务；
6. 双重 HTTP 校验（脚本内 curl + App 进程 `ZcodeRuntime.pageProblem`）；
7. 进入 `ZcodeWebActivity`。

`zcode-start.sh` 不再把"端口监听成功"当就绪，改为真实 HTTP GET 并校验
`<title>ZCode</title>` / `id="root"`；端口被非 ZCode 进程占用时报
`SERVER_PORT_OCCUPIED` 而不是再拉一个进程；启动进程提前退出时报 `SERVER_EXITED` 并回显
真实日志。

## 四、手机端适配

`app/src/main/assets/zcode/mobile.css` 与 `mobile.js` 由
`WebViewCompat.addDocumentStartJavaScript` 注入，origin 白名单固定为
`http://127.0.0.1:3030` 与 `http://localhost:3030`；其他网页拿不到脚本，也拿不到
`DshaZcode` 消息通道。

- 顶栏：52px 紧凑条（会话菜单 / ZCode 品牌 + 当前会话 / 模型入口），桌面 header 隐藏但功能保留。
- 会话：侧栏改为左滑抽屉，保留新建、切换、搜索、置顶、归档、删除；点外部或返回键关闭。
- 消息：去掉桌面左右大留白，代码块横向滚动，图片自适应，长文本 `overflow-wrap: anywhere`。
- 工具卡：默认一行摘要，展开后限高内滚，不隐藏执行结果。
- 输入框：圆角容器、40px 触摸高度、132px 后内部滚动；键盘由原生 `WindowInsets` 收缩
  WebView，网页只记录状态（`--dsha-zc-native-ime`），不叠加第二份高度；仅在原生未收缩时
  用 `--dsha-zc-ime-fallback` 兜底。
- 弹窗/菜单：窄屏不超出视口，条目不小于 42px。

选择器只用页面自身的 `data-testid` / `data-*` 稳定属性，不依赖哈希类名，也不用
`nth-child` 做关键判据。结构不匹配时（`adapter-mismatch`）退出手机适配并保持原页面，
不静默改别的部分。

## 五、文件与下载

- 附件：系统 SAF（`ACTION_OPEN_DOCUMENT`），支持多选与 `accept` 类型；`AllowFileAccess=false`，
  `AllowContentAccess=true` 只放行用户选中的那一个 URI。
- 下载：`DownloadListener` 只接受 ZCode 来源；`blob:` 导出由 `mobile.js` 捕获后经消息通道
  传给原生。两者都走 `ACTION_CREATE_DOCUMENT`，保存到用户选择的位置。
- 外部导航：只允许 ZCode 来源和 `*.z.ai` 登录域名留在 WebView，其余交给系统浏览器；
  `zcode://oauth/callback` 静默拦截（授权结果由 ZCode 服务端轮询取得）。

## 六、测试

- `ZcodeWebSessionTest`：来源判定、代次互斥、恢复语义。
- `ZcodeWebScriptsTest`：注入白名单、脚本拼装与转义、键盘脚本。
- `ZcodeProfileIsolationTest`：Profile 名、端口、页面身份与 DSH 不重合。

## 七、已知限制

- 基线 `4099d0e` 自身缺少 `WebStopBudget`、`WebForceStopText` 与
  `HarnessController.stopProgressText()`、`Result.unconfirmedStop()`，`LaunchFragment.java`
  因此编译不过；本阶段未修复，已在第三阶段前作为基线修复补齐（不改变停止判定），见
  [ZCode 运行时与原生整合](zcode-runtime-and-native-v1.md)。
- 完整 APK 需要 `dsh-runtime.bin`、`offline-rootfs.bin`、`pnpm-runtime.bin` 等大归档，
  源码检出不含这些文件，本地只能做到 Java 编译与脚本级验证。
- OAuth 在 ZCode Web 模式下本身以服务端轮询完成，未在真机验证完整登录链路。
