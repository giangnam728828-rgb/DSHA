# ZCode 运行时与原生整合（第三、第四阶段）

第三阶段补齐 ZCode 的运行时管理：状态机、进程身份、健康检查、串行启停与有界恢复。第四阶段
补齐 Android 原生能力：受控文件选择与保存、最小桥接、导航策略、渲染进程恢复与双工作台隔离
回归。两阶段都不改 DSH 的核心业务、认证与进程保护逻辑。

## 零、先修的基线问题

`4099d0e` 本身有六处遗留，全部在第三阶段开工前补齐，处理方式都不放宽任何判定：

| 问题 | 处理 |
| --- | --- |
| 缺 `WebStopBudget`、`WebForceStopText` | 按 `LaunchFragment` 的实际调用补齐；只提供文案与重试预算常量 |
| 缺 `Result.unconfirmedStop()` | 只在 `Status.UNCONFIRMED` 为真；取消、失败、已停止都不升级为强制结束 |
| 缺 `HarnessController.stopProgressText()` | 转发 `WebLifecycleController` 的已用秒数，不参与停止判定 |
| `runtime-descriptor.json` 与源码不一致 | 用 `prepare-runtime-descriptor.py --write` 重算 |
| `zcode/mobile.css`、`zcode/mobile.js` 未登记 | 补进 `tools/asset-deployment.json`，并把读者指向 `ZcodeGuestControl`、`ZcodeWebScripts` |
| `zcode_entry`／`zcode_entry_hint` 缺八语翻译 | 进 `tools/i18n` 目录并重新生成本地化资源 |

另删除 8 个一次性探针 workflow：它们用未钉 SHA 的 `actions/checkout@v4`、`setup-node@v4`，
`check-source-hygiene.py` 因此报 `UNPINNED_ACTION`。

## 一、运行时状态机

权威状态只有 `ZcodeRuntimeManager` 一份，`ZcodeActivity` 只订阅与触发：

| 状态 | 含义 |
| --- | --- |
| `STOPPED` | 服务没有运行 |
| `CHECKING_GUEST` | 检查共享 Guest、维护占用与恢复需求 |
| `INSTALLING` | 安装或修复运行环境 |
| `STARTING` | 启动 ZCode 服务 |
| `VERIFYING` | 核对进程身份与 HTTP 页面 |
| `READY` | 健康检查通过 |
| `DEGRADED` | 进程存在但身份或页面检查不完整 |
| `STOPPING` | 正在停止 |
| `FAILED` | 启动、安装或运行失败，`detail` 给出稳定原因码 |

合法迁移集中在 `ZcodeRuntimeState.canTransitionTo`，跳步会被拒绝并记录 `STATE_REJECTED`。
同一状态重复设置是幂等的。

所有启动、停止、重启、修复都在单线程队列上串行执行；重复点击复用同一个 `Future`，因此不会
拉起第二个 Node 服务，也不会让停止与启动交叉。

## 二、进程身份

PID 只是查找线索。启动时脚本记录 PID、`/proc/<pid>/stat` 的出生时刻、工作目录与完整命令行
到 `/root/.zcode-cli/runtime.json`；停止前重新核对：

1. 当前 PID 的出生时刻与记录一致；
2. 工作目录是 `<home>/package`（proot 内外视图都接受，但必须仍以安装目录结尾）；
3. 命令行包含 `bin/zcode.mjs`、`--web` 与 `--port 3030`。

任一项不符就拒绝发送信号。系统把 PID 分配给别的进程时，出生时刻不同，会被识别为另一个
进程。App 重启后不直接信任旧记录：先看记录，再扫 `/proc`，两步都要过同一套核验。

停止顺序：`SIGTERM` → 有限等待 → 再次核验身份 → 仍为同一进程才 `SIGKILL` → 重新检查端口与
页面。禁止按端口杀进程、禁止 `pkill node`、禁止直接 `kill $(cat pid)`。

## 三、端口冲突

- 端口未占用：正常启动。
- 端口被可确认的 ZCode 实例占用且页面健康：复用，不重复拉起。
- 端口被可确认的 ZCode 实例占用但页面不健康：`DEGRADED`，不重复拉起。
- 端口被其他进程占用：`FAILED / PORT_CONFLICT`，不清理端口、不杀未知进程。
- 停止时端口仍有监听且不属于可确认的 ZCode：`STOP_REFUSED`，环境保持原样。

## 四、健康检查

不看"端口能连上"。检查首页 HTTP 200、页面标识（`<title>ZCode` 或 `id="root"`），再取首页
引用的第一个本地脚本，要求 200 且非空。跨站脚本不纳入本地健康检查。没有专用 `/health`
接口，也不假设它存在。

## 五、恢复

`recover()` 先做一次健康检查：

- 页面健康：只让 WebView 重载，不重启 Node；
- 页面不健康：静默停止后重启，最多 3 次，退避 5/15/45 秒；
- 超过预算：`FAILED / AUTO_RECOVERY_EXHAUSTED`，不再自动重试；
- 用户显式停止后不自动恢复，直到下一次手动启动。

WebView Renderer 崩溃单独处理：重建同一个 Profile 的 WebView 并重载页面，最多两次；只有
重新加载仍失败才交给运行时恢复。

## 六、生命周期

关页面、切到 DSH、旋转、Activity 重建、退到后台都不会停 Node。`ZcodeRuntimeManager` 由
`DshaApp` 持有，Activity 重建只重新订阅状态。停止只有两个入口：`ZcodeActivity` 的"停止
ZCode 服务"和页面错误面板里的同名按钮。

返回键走 AndroidX `OnBackPressedDispatcher`（清单已开 `enableOnBackInvokedCallback`，API 33+
不会再回调 `onBackPressed`）：先收抽屉，再退页面历史，都没有才交给系统。

## 七、安装与修复

`zcode-install.sh` 只安装 `@ljwei-stak/zcode-cli` 3.17.1：

- 安装前检查可用空间（≥ 1.5 GiB）与 Node 版本（≥ 24.14）；
- 下载写 `.part`，成功才改名；
- 有 npm 元数据时核对 `dist.integrity`（sha512），没有时至少验证 tar 结构，不编造校验值；
- 解包与 `postinstall` 全在 `stage/` 完成，验证入口文件与语法后才替换原安装；
- 失败保留旧版本，临时目录清理；
- 目录锁互斥，安装与启动不并发。

## 八、日志

`filesDir/zcode/runtime.log`，单文件 96 KiB，写满滚动一份。记录阶段、结论与错误码，写入前
过 `SensitiveData.redact`，不记录 Token、Cookie、授权码或密码。

## 九、原生桥接与文件

`ZcodeBridgeProtocol` 只接受方法白名单：`drawer`、`share`、`open-external`、
`blob-download`、`adapter`、`adapter-mismatch`、`auth-complete`。每条消息都要过主框架、
来源白名单、大小上限与参数校验；未知方法直接拒绝，不会落到默认分支执行。

- 上传：系统 SAF 多选，最多 10 个文件、总量 512 MiB，只读用户选中的 `content://`；
  文件内容由 WebView 自己流式上传，不落 Guest 路径，也不把 Android 私有路径交给网页。
- 下载：`DownloadListener` 与 blob 导出都走系统"另存为"，文件名经 `ZcodeFileName` 净化；
  同源重定向最多三次；保存成功后提供打开/分享入口。
- 分享与外部打开：只接受 `https`，带用户信息的 URL 拒绝。

## 十、导航策略

| 链接 | 处理 |
| --- | --- |
| `http://127.0.0.1:3030`、`http://localhost:3030` | 留在 WebView |
| `https://z.ai`、`*.z.ai` | 留在 WebView（OAuth） |
| 其他 `https` | 系统浏览器 |
| 其他 `http` | 拒绝 |
| `zcode://`、`file://`、`content://`、`javascript:`、`data:`、`intent:`、未知 scheme | 拒绝 |

外部登录页不会拿到 ZCode 的高权限桥接：桥接只对 ZCode 两个本地来源注册。

## 十一、测试

纯 JVM 单测（`app/src/test/java/com/deepseekharness/app/zcode/`）：

- `ZcodeRuntimeStateTest`：合法/非法迁移、幂等、busy/serving。
- `ZcodeProcessIdentityTest`：解析、PID 重用、命令行/工作目录/端口不匹配。
- `ZcodeHealthTest`：页面标识、HTTP 错误、脚本缺失、相对引用解析。
- `ZcodeRuntimeManagerTest`：单飞、并发停止、端口冲突、复用、身份不明、健康失败、Guest
  不可用、安装中断、Node 过旧、磁盘不足、停止拒绝、恢复预算、用户停止、页面级恢复。
- `ZcodeBridgeProtocolTest`：方法白名单、主框架/来源限制、URL 与大小边界、文件名净化。
- `ZcodeFileNameTest`、`ZcodeNavPolicyTest`：文件名与导航策略。

脚本级验证（本机 Linux，非真机）：`zcode-start.sh` 的 `inspect/start/probe/stop`、复用已有
实例、记录被篡改后重新扫描、外部进程占用端口时启动失败且停止拒绝、`zcode-install.sh` 的
互斥与下载失败分支。

## 十二、已知限制

- 未在 Android 真机执行：登录、流式聊天、附件上传、下载保存、OAuth 回调、旋转、后台恢复、
  Renderer 崩溃恢复、两个工作台并行切换。这些项目需要设备证据，不能以单测替代。
- 完整安装（85 MB 下载 + 约 500 MB 展开）未在本轮执行；只验证了互斥、版本门槛与下载失败
  分支。`dist.integrity` 校验逻辑已实现，但未对真实包跑过一次成功路径。
- `zcode-start.sh` 的进程扫描依赖 `/proc` 可读；在 hidepid 严格限制的设备上，不属于本应用
  的进程不可读，因此只会更保守（拒绝停止），不会误杀。
- 回归环境要求：备份/配置事务测试用真实文件做 `fsync` 与同目录 rename，并在 `stat` 中比对
  `unix:dev`。在 overlayfs 容器里，新建目录与其中新建文件的 `st_dev` 可能不同（如 68 与
  69），会让 `JvmBackupFileSystem.move` 必然抛 `UNSAFE_MOVE`。这类失败是环境问题，须在普通
  文件系统或 tmpfs 上运行；本轮即以 `-Djava.io.tmpdir` 指向 tmpfs 复跑全量单测。
