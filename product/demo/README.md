# 智能阅读器 · 双端离线演示

用[合成样例 `reader-course-sample.md`](reader-course-sample.md)展示导入 → 检索 → 定位 → 笔记 → 导出。先运行这一条完整链路，无需服务端、账号或模型。两个端各自导入样例，**不展示跨端同步**。

## 准备

- 从同一次通过的 Product CI 下载 `reader-windows-development` 和 `reader-android-debug`；若使用本地演示包，直接使用 `windowsApp/` 和 `androidApp-debug.apk`，样例在 `demo/`。
- Windows 使用 JDK 21 和全新的 SQLite 路径，避免读取现有书架。下例在解压后的 Windows 分发目录运行：

  ```powershell
  $env:READER_LOCAL_DB = Join-Path ([IO.Path]::GetTempPath()) "reader-demo-$([guid]::NewGuid()).db"
  .\bin\windowsApp.bat gui
  ```

- Android 需要 Android 12 或更新版本。把样例复制到设备的 Downloads；用空白测试安装演示。如果已有安装且 APK 签名不兼容，改用模拟器或另一台测试设备，不卸载、不清除资料。

Windows 分发包也可以先跑一次 CLI 冒烟检查：在仓库根目录执行 `./product/scripts/test-windows-demo.ps1`，或用 `-InstallDirectory` 指定已解压的分发目录。脚本用独立临时 SQLite 库检查导入、检索、续读和导出，保留合成夹具供排查，不验收 GUI 或 Android。

## 演示顺序

| 步骤 | Windows | Android | 预期 |
|---|---|---|---|
| 1. 导入 | 窗口导入样例，等待书架出现条目 | 通过系统文件选择器导入 TXT / Markdown | 文档可读，选择器中的源文件不被修改 |
| 2. 检索 | 选中文档搜索「夜航计划」，打开含「十九时」的结果 | 在当前文档搜索同一关键词，点击相同段落 | 跳到命中文字所在段落；没有中文输入法时可改搜 `POLARIS` |
| 3. 笔记与续读 | 在正文选段，写入「核对十九时的首轮记录」，保存位置并重开、点 `Resume` | 选段后写入同一笔记，返回或重开应用，再从书架打开该文档 | 能回到段落并查看笔记；两端独立 |
| 4. 导出 | `Export notes`，选择一个不存在的输出文件 | `导出当前文档笔记…`，用系统选择器存到 Downloads，等任务显示「已交付」 | Markdown 包含笔记与段落编号，不包含原文全文 |

如需额外展示，Windows 可用 `Outline` 跳标题。Android PDF 预览需要自带可信文件；API 35+ 才支持原生页内文字定位，不将 PDF 页检索或 OCR 纳入上述演示。环回演示问答是可选加演，启动方式见仓库 `product/README.md` 的「服务端联调」；若未事先核验网关，直接跳过，不切换到真实模型。
