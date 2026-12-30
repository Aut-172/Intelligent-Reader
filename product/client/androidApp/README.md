# Android 本地阅读初版

此模块仅在产品 Gradle 根以 `-Pandroid` 启用 `:androidApp` 和 Android target 的 `:shared` 后构建。需要 JDK 21、Android SDK Platform 35 和 Build Tools 35.0.0；项目配置 AGP 8.7.3、Kotlin 2.1.20 与 Google/Maven Central 仓库。本机用 Gradle 9.5.1 验证通过。设置当前终端的 `ANDROID_HOME` 指向已有 SDK（无需修改全局配置），在 `product/client` 运行 `gradle :androidApp:testDebugUnitTest :androidApp:assembleDebug -Pandroid`。产物为 `androidApp/build/outputs/apk/debug/androidApp-debug.apk`；仅在得到设备所有者许可后，才在 Android 12+ 设备安装。

选择系统文件选择器中的 `.txt`、`.md` 或 `.markdown` 文件后，应用先复制至私有存储（上限 10 MiB），再将导入任务写入 SQLite V3。持久任务宿主 WorkManager 只接收任务 ID；任务从私有快照严格按 UTF-8 验证，并用共享 `reader.core.TextParser` 解析，成功后在同一事务移出队列并发布至文档库。导入不保留 SAF 授权；已复制的任务无需重新读取原文件。任务区最多保留 8 项待处理或失败任务，支持取消、丢弃或显式重试；暂时 I/O 错误最多自动尝试 3 次。关闭界面不主动取消已调度工作；若进程在队列写入后、调度完成前退出，重新打开应用会补调度。尚未完成私有复制的选择不算已入队，需重新选择。

文档库、分块阅读、当前文档文本搜索和按块笔记均离线运行；APK 不申请 `INTERNET` 或宽泛文件权限。WorkManager 合并了本机调度相关权限，TXT/Markdown 导入任务没有网络约束。删除应用会删除应用私有数据；当前没有 TXT/Markdown 文档的应用内删除、备份、同步、PDF 文字解析、OCR、AI 或跨文档索引。PDF 私有副本有独立的移除入口。API 34 模拟器和荣耀 60（Android 14 / API 34）真机均已完成 `LocalImportDeviceTest` 4/4；真机另完成合成 Markdown 导入、强停重开、SAF 导出、无效 UTF-8 文件拒绝和超 10 MiB 文件拒绝。低存储调度、硬断电和其他真实设备差异仍待验收。

点击正文段落或搜索结果会保存本机阅读位置。再次从文档库打开同一快照时，恢复对应段落和所在分组；未保存、指纹不符或段落找不到时从第一组打开。SQLite V3 支持从 V1/V2 就地添加缺失的续读表和导入任务表；不重写原有文档与笔记。API 34 模拟器和荣耀 60 真机均验证强停重开后的资料保留及同签名 debug APK 覆盖升级后的文档、笔记与阅读位置保留（PV-A06、PV-A09、PV-A12）；不代表 release 签名或其他设备已验收。

搜索范围可在当前文档和文档库间切换；跨文档搜索读取最近 20 篇 TXT / Markdown 私有副本，受 8 MiB 读取量和 30 条结果限制，不创建索引，不搜索 PDF。受限或跳过副本时界面提示结果不完整；点结果跳至命中段落（PV-A22）。

正文段落的笔记列表支持「编辑笔记」；在本机保存 1–4000 字的正文，不改变笔记 ID 或段落锚点。若打开编辑后笔记被修改或删除，不覆盖；可先复制草稿，再取消并重新打开最新版本。无需数据库迁移，不涉及同步（PV-A23）。

「查看当前文档笔记（最近 20 条）」按需列出短预览和段落号。选择条目后应用复核所属文档、笔记和段落，成功才跳转；失效或修改后的条目需重新查看。此列表只读本机现有笔记，不新增数据库表（PV-A25）。

Markdown 阅读页可展开当前文档目录，最多列出前 30 项；点选会打开相应段落并沿用现有续读行为。目录只记录解析后变化的标题路径，不重复列出连续同名路径或正文片段（PV-A27）。

书架的「按标题筛选本地 TXT / Markdown」按标题片段匹配，不读取正文或笔记；清空后恢复完整列表。筛选不影响当前阅读文档和续读位置（PV-A28）。

打开有已保存笔记的文档，点击「导出当前文档笔记…」，应用先生成有界的本机 UTF-8 Markdown 快照，再让用户用系统选择器明确指定目标。SQLite V4 持久保存任务；WorkManager 只接收任务 ID。只写笔记正文与段落序号，不附带原文、路径、指纹或阅读位置。取消选择不写入，快照可从任务区另选目标或丢弃。目标须能提供持久写入授权；若要离线保留，请选择本机目录。

已排队但尚未开始交付的任务可恢复调度。若目标写入已经开始但结果不确定，不自动重写目标；请检查目标文件是否完整。本机原有笔记不受影响。此前 API 34 模拟器与荣耀 60 真机的 Downloads 验证覆盖旧版单次导出（PV-A03、PV-A07、PV-A09），不代表新版持久流程已经真机验收。

本地副本丢失或不可读时，任务直接显示需丢弃并重新导入的错误，而不是作为暂时 I/O 错误等待重试。其他暂时 I/O 错误和数据库失败仍沿用原有三次尝试策略。

失败任务仅在私有副本仍可读且错误属于暂时失败时显示重试；副本缺失、无效 UTF-8、二进制内容、空文本或超限须丢弃并重新选择文件。旧任务持久化的错误文案仍按原值分类。重试操作会再次核验资格，过期的界面按钮不会清除失败状态或重复入队。

## 本机 PDF 临时预览与显式私有导入

从 PDF 列表重开已导入的私有副本时恢复最近成功显示的页面；不存在或无效的页码从首页开始。此设置随副本独立保存和清除。临时预览不保存持久页码；旋转等界面重建仍优先使用系统保存的界面状态。页码异步落盘，不保证在立即强停或断电前写入（PV-A24）。

PDF 成功显示后，可输入页码并点「跳转到页」，有效范围是 `1` 到当前 PDF 的总页数。无效输入保留当前页，渲染期间不能提交新跳转；普通临时预览仍不写入持久页码（PV-A26）。

Android 12+ 可从首页「本地 PDF（预览或显式导入）」进入独立页面，显式选择可信的本机 PDF，再用平台 `PdfRenderer` 逐页只读预览。普通预览不复制；成功显示首个页面后，用户须再次点击「导入当前 PDF 的私有副本」才能复制。选择器请求 `EXTRA_LOCAL_ONLY`，应用另外只接受 Android 系统外部存储、下载和媒体文档提供方，其他提供方（包括云盘及部分厂商本机提供方）会被拒绝。请在系统选择器中选本机文件；选择器提供方的本地声明仍由系统/提供方负责。

预览每页在后台重新打开只读、可定位描述符并检查大小，只把单个描述符与页码传入非导出的 `isolatedProcess` 服务。服务以独立 UID 调用 `PdfRenderer`，通过最多 8 MiB 的只读共享内存返回单页像素；不经 Binder 直接传 bitmap 或原文，不把 URI 或路径交给服务。连接和渲染有超时，超时后取消绑定，渲染进程另有 10 秒看门狗；失败时不回退到主进程解析。不持久保存 URI 权限，不自动复制无法定位的描述符；未知、空或超过 25 MiB 的大小、0 页或超过 500 页均拒绝。单页 bitmap 最长边 1600 像素且不超过 200 万像素；损坏、无权限或无法定位的文件只显示错误，可重新选择。隔离降低解析对主进程的影响，但不保证任意第三方 PDF 安全，界面仍只接受可信本机文件。`PdfPreviewDeviceTest` 使用合成 PDF 覆盖翻页、越界和损坏文件，并校验回包的 Binder 发送 UID 不同于主应用 UID。

导入仅从上述 SAF 选择的 URI 重新打开只读且可定位的描述符，在后台限 25 MiB 复制到 `filesDir/trusted-pdf` 的临时文件。复制长度必须等于描述符报告的大小；写盘同步后，用隔离渲染器验证第一页，成功才在同目录原子改名为随机 ID 的 `.pdf`。失败不发布条目并清理临时文件；进程中断留下的 `.pending-*.tmp` 仅在下次进入 PDF 页面或再次导入时由后台清理，不触碰其他目录。进程内串行发布，最多保留 20 个私有 PDF（最多约 500 MiB）；已发布条目可从本页重开或显式移除，普通临时预览不产生副本。不保留 SAF 权限，不把 PDF 放进 TXT/Markdown 的 SQLite/WorkManager 队列，也不做原文提取、全文索引、OCR、云文件下载或同步。原子改名和文件 `sync` 不等于已验证断电持久性；多进程同时导入、恶意 PDF 与其他真实设备仍未验收。

## 设备验收

仅使用获准的 Android 12+ 测试设备或模拟器。将 `ANDROID_HOME` 设为本机 SDK；从仓库根确认 `adb devices -l` 仅有要验收的设备，然后运行：

```powershell
gradle -p product/client -Pandroid :androidApp:assembleDebugAndroidTest
gradle -p product/client -Pandroid :androidApp:connectedDebugAndroidTest
```

设备测试 `LocalImportDeviceTest` 使用分别命名的临时数据库和快照目录，不清理实际文档库。预期 5 项：V1/V2 数据库迁移保留已有资料、取消后迟到执行不发布、暂时失败可重试而不可恢复失败无法重试、副本丢失后不可重试、重开及重复执行只发布一次。这些用例测试 Android SQLite 和文件，不替代 APK 覆盖安装、系统调度或 SAF 验收。

若 `connectedDebugAndroidTest` 在安装阶段被 MagicOS 拦截，可在获准的测试设备上解锁并保持亮屏，从仓库根单独安装缺失的 debug 应用及测试 APK，确认设备端提示，再直接运行 runner，避免 Gradle 重新安装。`$serial` 为 `adb devices -l` 显示的测试设备序列号：

```powershell
adb -s $serial install -r product/client/androidApp/build/outputs/apk/debug/androidApp-debug.apk
adb -s $serial install -r product/client/androidApp/build/outputs/apk/androidTest/debug/androidApp-debug-androidTest.apk
adb -s $serial shell am instrument -w -r -e class reader.androidapp.LocalImportDeviceTest reader.androidapp.test/androidx.test.runner.AndroidJUnitRunner
```

两个 APK 都已安装且版本匹配时，只需执行最后一行。以 runner 的 `OK (4 tests)` 为通过依据；安装失败时没有产生用例结果（PV-A10、PV-A11）。

在同一设备另做以下检查，只用合成文本：

1. 使用系统选择器导入 TXT、带标题的 Markdown、无效 UTF-8 和超限文件；核对成功项只出现一次、失败项可丢弃、未出现部分文档。
2. 对已复制的排队任务，离开应用后杀进程或重启设备；核对原文件不再可读时也能用本机副本继续。若使用系统「强行停止」，先重新打开应用再检查；记录操作方式，不把强制停止等同普通进程死亡。
3. 在低存储约束下记录任务等待；恢复空间后检查能完成。取消排队任务后重新启动，确认文档库没有出现被取消的条目。
4. 使用相同签名的旧版 debug APK 在空白测试安装中创建笔记和续读位置，再覆盖安装新版；核对原文、笔记及定位仍可读，并手工验证 SAF 本机 Markdown 导出。设备上若已有真实资料，不卸载、不清库、不覆盖安装。此项目前是人工设备验收，不由 `LocalImportDeviceTest` 自动执行；本模块尚无旧版/新版 APK 固定物、签名指纹比较、覆盖安装和安装后数据断言的自动化测试。

记录 Android API、测试 APK 提交、签名是否一致、提供方、各操作及结果；不要提交录屏里的本地路径、文档正文或设备标识。没有设备结果前，不关闭 D-26 设备恢复与 D-34 兼容验收项。
