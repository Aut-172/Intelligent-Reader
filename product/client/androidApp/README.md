# Android 本地阅读初版

此模块仅在产品 Gradle 根以 `-Pandroid` 启用 `:androidApp` 和 Android target 的 `:shared` 后构建。需要 JDK 21、Android SDK Platform 35 和 Build Tools 35.0.0；项目配置 AGP 8.7.3、Kotlin 2.1.20 与 Google/Maven Central 仓库。本机用 Gradle 9.5.1 验证通过。设置当前终端的 `ANDROID_HOME` 指向已有 SDK（无需修改全局配置），在 `product/client` 运行 `gradle :androidApp:testDebugUnitTest :androidApp:assembleDebug -Pandroid`。产物为 `androidApp/build/outputs/apk/debug/androidApp-debug.apk`；仅在得到设备所有者许可后，才在 Android 12+ 设备安装。

选择系统文件选择器中的 `.txt`、`.md` 或 `.markdown` 文件，应用将严格按 UTF-8 读取（上限 10 MiB），通过共享 `reader.core.TextParser` 解析，保存副本及元数据到本机应用私有存储。导入后不保留 SAF 授权；撤销原文件授权不会删除已导入副本。文档库、分块阅读、当前文档文本搜索和按块笔记均离线运行；不申请网络或宽泛文件权限，不上传内容。删除应用会删除本地数据；当前没有应用内删除、备份、导出、同步、PDF、OCR、AI 或跨文档索引。错误会在界面明确显示，失败的导入不会登记为文档。

点击正文段落或搜索结果会保存本机阅读位置。再次从文档库打开同一快照时，恢复对应段落和所在分组；未保存、指纹不符或段落找不到时从第一组打开。SQLite V2 在升级时只新增 `reading_positions`，保留原有文档与笔记。设备上的应用升级与进程重建仍需验收（PV-A02）。
