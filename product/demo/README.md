# 智能阅读器 · 一期演示

正式演示先记录三条主线的验收结果，再决定展示顺序：真实 AI 问答（须按 RD-06 独立放行）、端侧语义检索、扫描 PDF 本机 OCR。同步和账号不在展示主线；以下离线流程仍可用作基础验收与无网回退。

现场优先按[一期重点演示](一期重点演示.md)操作。

- **跨文件**：导入 [`供电记录`](reader-lab-battery.md) 和 [`低温复盘`](reader-lab-thermal.md)。用「北岸试验」验证同一个关键词能查到来自两份文件的证据；用「怎样让传感节点更久不用换电池」观察本机语义排序，检查排序是否优先返回供电调整，再核对低温复盘。没有命中或用的是全文检索时，不声称语义主线已通过。
- **扫描 PDF**：先确认样例页没有文本层，再本机 OCR、搜索样例词并跳到命中页。仅能打开页面图像不算 OCR 通过。
- **真实问答**：只展示经批准的固定合成请求；明确区分本机预览、环回替身和实际供应方调用。演示包中的普通离线入口不是实际供应方的放行入口。

用[合成样例 `reader-course-sample.md`](reader-course-sample.md)展示导入 → 检索 → 定位 → 笔记 → 导出。先运行这一条完整链路，无需服务端、账号或模型。两个端各自导入样例，**不展示跨端同步**。

## 展示机：无需构建

- 优先使用自带 Java 的 Windows 原生目录：完整解压归档，双击 `windowsApp/IntelligentReaderDemo.exe`，再导入 `demo/reader-course-sample.md`。演示每次启动使用新的临时库，不读取常用书架、不提供问答外发入口；重开应用会开启一场新演示。
- 日常使用双击同目录的 `IntelligentReader.exe`，仍使用原有本机书架。不要单独移动任一个 `.exe`；相邻的 `app/` 和 `runtime/` 是程序的一部分。此开发分发未签名，不等同于正式安装包。
- Android 需要 Android 12 或更新版本。事先把样例复制到测试设备的 Downloads，用设备的文件管理器打开同包的 `androidApp-debug.apk` 并按提示安装。若签名不兼容，不卸载或清除资料；改用模拟器或回退到 Windows 演示。

## 构建机：生成演示包

- 将 Windows 原生应用目录与 Android 调试 APK 合并（输出根目录须已存在）：

  ```powershell
  .\product\scripts\prepare-offline-demo.ps1 -OutputRoot C:\DemoPackages `
    -WindowsAppImage <包含两个exe的目录> -AndroidApk <androidApp-debug.apk路径>
  ```

如果只有开发版 Windows 分发，仍可按以下方式备份准备：

- 构建机需要 JDK 21、Gradle 9.5.1（或已缓存的兼容 Gradle）及 Android SDK Platform 35 / Build Tools 35.0.0。先取得同一次 Product CI 的 `reader-windows-development` 与 `reader-android-debug`；或在仓库根目录构建 `gradle -p product/client :windowsApp:installDist` 和 `gradle -p product/client -Pandroid :androidApp:assembleDebug`。后者可能需要联网解析依赖，**不要在展示现场构建**。
- 在 Windows 构建机将两个产物准备成唯一目录（`OutputRoot` 是已有文件夹；不会清理或覆盖其中的内容）：

  ```powershell
  .\product\scripts\prepare-offline-demo.ps1 -OutputRoot C:\DemoPackages
  ```

  使用 CI 解压件时附加 `-InstallDirectory <windowsApp目录> -AndroidApk <androidApp-debug.apk路径>`。输出目录含 `windowsApp/`、`androidApp-debug.apk`、`demo/` 和启动脚本。复制整个目录到演示机；运行 Windows 端只需 Java 21 或更新版本（`JAVA_HOME` 或 `PATH`），不需 Gradle、Android SDK、服务端或网络。在包根目录运行 `./launch-offline-demo.ps1`；每次启动创建独立临时 SQLite 库并打印路径，不碰默认书架。需续演同一次数据时在同一会话保持窗口打开；重新运行会用新库。
- Android 需要 Android 12 或更新版本。事先把 `demo/reader-course-sample.md` 复制到测试设备 Downloads，用设备的文件管理器打开 APK 并按系统提示安装；只在空白测试安装/模拟器使用。若已有安装、签名不兼容或安装被阻止，**不卸载、不清除数据**，改用另一台测试设备或模拟器；现场不可用则只演示 Windows 并明确 Android 待验。不依赖设备网络。
- 出发前断网复演一次：启动 Windows、导入样例并完成下表，Android 另行安装/复演。不要将样例与自己的资料混用，也不要把输出文件选在已有文件上。

Windows 分发包也可以先跑一次 CLI 冒烟检查：在仓库根目录执行 `./product/scripts/test-windows-demo.ps1`，或用 `-InstallDirectory` 指定已解压的分发目录。脚本用独立临时 SQLite 库检查导入、检索、续读和导出，保留合成夹具供排查，不验收 GUI 或 Android。

## 交接勾选

- [x] PASS（脚本替身）：两次打包生成不同目录，原有文件未覆盖；启动使用独立库并恢复环境变量，样例复制哈希一致；Java 21 与较新版本路径已检查。
- [ ] 演示前确认：Windows 原生目录及 Android APK 来自已验证构建，且没有携带真实 SQLite 库。
- [ ] 演示前确认：断网 Windows GUI 导入/检索/定位/续读/笔记/新文件导出人工复演；CLI 冒烟结果另记（不能代替 GUI）。Java 21+ 仅是开发版回退方案的运行要求。
- [ ] PENDING：Android 测试设备安装并完成同一离线流程；如未装机，注明设备/签名原因，现场按 Windows 单端回退。

跨端同步、真实模型、OCR/PDF 和真实设备兼容性不属于这条 V1 离线主链路；不要在展示中声称已验收。

## 演示顺序

| 步骤 | Windows | Android | 预期 |
|---|---|---|---|
| 1. 导入 | 窗口导入样例，等待书架出现条目 | 通过系统文件选择器导入 TXT / Markdown | 文档可读，选择器中的源文件不被修改 |
| 2. 检索 | 选中文档搜索「夜航计划」，打开含「十九时」的结果 | 在当前文档搜索同一关键词，点击相同段落 | 跳到命中文字所在段落；没有中文输入法时可改搜 `POLARIS` |
| 3. 笔记与续读 | 在正文选段，写入「核对十九时的首轮记录」，保存位置并重开、点 `Resume` | 选段后写入同一笔记，返回或重开应用，再从书架打开该文档 | 能回到段落并查看笔记；两端独立 |
| 4. 导出 | `Export notes`，选择一个不存在的输出文件 | `导出当前文档笔记…`，用系统选择器存到 Downloads，等任务显示「已交付」 | Markdown 包含笔记与段落编号，不包含原文全文 |

如需额外展示，Windows 可用 `Outline` 跳标题。Android PDF 预览需要自带可信文件；API 35+ 才支持原生页内文字定位，不将 PDF 页检索或 OCR 纳入上述演示。环回演示问答不在此离线包中；跳过，不切换到真实模型。
