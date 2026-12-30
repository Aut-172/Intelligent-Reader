# 智能阅读器 · 双端离线演示

用[合成样例 `reader-course-sample.md`](reader-course-sample.md)展示导入 → 检索 → 定位 → 笔记 → 导出。先运行这一条完整链路，无需服务端、账号或模型。两个端各自导入样例，**不展示跨端同步**。

## 准备（构建时联网，展示时离线）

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
- [ ] PENDING：拿到刷新后的同一次构建 Windows 分发目录及 Android debug APK，再生成正式包；不要把脚本替身或旧构建产物当正式包。
- [ ] PENDING：演示机 Java 21+、断网 Windows GUI 导入/检索/定位/续读/笔记/新文件导出人工复演；CLI 冒烟结果另记（不能代替 GUI）。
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
