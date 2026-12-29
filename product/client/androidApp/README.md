# Android 本地阅读初版

此模块仅在产品 Gradle 根以 `-Pandroid` 启用 `:androidApp` 和 Android target 的 `:shared` 后构建。需要 JDK 21、Android SDK Platform 35 和 Build Tools 35.0.0；项目配置 AGP 8.7.3、Kotlin 2.1.20 与 Google/Maven Central 仓库。本机用 Gradle 9.5.1 验证通过。设置当前终端的 `ANDROID_HOME` 指向已有 SDK（无需修改全局配置），在 `product/client` 运行 `gradle :androidApp:testDebugUnitTest :androidApp:assembleDebug -Pandroid`。产物为 `androidApp/build/outputs/apk/debug/androidApp-debug.apk`；仅在得到设备所有者许可后，才在 Android 12+ 设备安装。

选择系统文件选择器中的 `.txt`、`.md` 或 `.markdown` 文件后，应用先复制至私有存储（上限 10 MiB），再将导入任务写入 SQLite V3。持久任务宿主 WorkManager 只接收任务 ID；任务从私有快照严格按 UTF-8 验证，并用共享 `reader.core.TextParser` 解析，成功后在同一事务移出队列并发布至文档库。导入不保留 SAF 授权；已复制的任务无需重新读取原文件。任务区最多保留 8 项待处理或失败任务，支持取消、丢弃或显式重试；暂时 I/O 错误最多自动尝试 3 次。关闭界面不主动取消已调度工作；若进程在队列写入后、调度完成前退出，重新打开应用会补调度。尚未完成私有复制的选择不算已入队，需重新选择。

文档库、分块阅读、当前文档文本搜索和按块笔记均离线运行；APK 不申请 `INTERNET` 或宽泛文件权限。WorkManager 合并了本机调度相关权限，导入任务没有网络约束。删除应用会删除应用私有数据；当前没有已导入文档的应用内删除、备份、同步、PDF、OCR、AI 或跨文档索引。错误在本地任务区显示，失败的任务不会登记为文档。设备上的 WorkManager 恢复、强制停止后的重新打开和低存储调度仍待验收（PV-A04）。

点击正文段落或搜索结果会保存本机阅读位置。再次从文档库打开同一快照时，恢复对应段落和所在分组；未保存、指纹不符或段落找不到时从第一组打开。SQLite V3 支持从 V1/V2 就地添加缺失的续读表和导入任务表；不重写原有文档与笔记。设备上的应用升级与进程重建仍需验收（PV-A02、PV-A04）。

打开有已保存笔记的文档，点击「导出当前文档笔记…」，在系统选择器新建 UTF-8 Markdown。只写笔记正文与段落序号，不自动附带原文、路径、指纹或阅读位置。若要离线保留，请选本机目录；选择其他提供方时，文件由该提供方处理。取消选择不写入，写入失败时目标可能留下不完整文件，本机笔记不受影响。目前是单次导出，不会在进程终止后自动重试（PV-A03）。
