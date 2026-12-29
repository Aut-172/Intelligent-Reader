# 智能阅读器 · 产品开发初版

此目录从 `cf3fb62` 上的产品空基线起步。`experiments/` 只用于参考，不参与产品构建。需求分析 V0.3、架构说明书 36 V1.1、ADR 23 V1.3 和构件 45–47 是本轮输入；构件 API 是内部开发合同，不是已发布的 API。未导入 2 组 DDL、OpenAPI 或业务实体，未修改原交付物。

## 代码与职责

| 模块 | 配置 / 源码 / 验证 | 本轮交付 |
|---|---|---|
| 共享核心 | `client/settings.gradle.kts`、`client/shared/{build,android}.gradle.kts`、`src/commonMain` / `src/commonTest` | 平台无关文本分块、Markdown 标题路径与测试向量。JVM 目标已验证，Android 构建待验证。 |
| Windows | `client/windowsApp/build.gradle.kts`、`src/main/kotlin` / `src/test/kotlin` | Swing 窗口与 CLI；TXT/Markdown、PDF 文本提取；SQLite 版本、任务租约、全文索引、阅读位置、笔记与 Markdown 导出；本地片段裁剪、明确同意、SSE/查询降级及引用核验。 |
| Android | `client/androidApp/build.gradle.kts`、`src/main/AndroidManifest.xml`、`src/main/kotlin` / `src/test/kotlin` | Android 12+ SAF 选择，TXT/Markdown 导入、阅读、单文档检索、按段笔记。无网络权限。 |
| 服务端 | `server/pom.xml`、`src/main/resources/application.yml`、`src/main/resources/db/migration`、`src/main/java` / `src/test/java` | 单应用内 `identitysync`、`ai`、`taskaudit` 三个逻辑单元，各写自己的 PostgreSQL 表。REST/JSON、SSE、最终结果轮询；任务租约与无内容审计，无消息代理。 |

原文与解析结果、全文索引、平台路径留在本机。Windows 导入保存只读内容快照，原文件不写入；版本哈希匹配用于去重，显式关联才更换现行版本。旧锚点保留笔记但标为 `stale`，旧版本不参与检索。文档队列状态和索引写入同事务提交；已过期租约不能写入结果。没有 OCR 能力的 PDF 页面要求降级处理，不伪造识别结果。

## Windows 离线运行

在仓库根目录，使用 JDK 21 和 Gradle（本轮 JVM 在 Gradle 9.5.1 验证）：

```powershell
gradle -p product/client :shared:jvmTest :windowsApp:test :windowsApp:installDist
gradle -p product/client :windowsApp:run --args='gui'
```

分发包入口为 `product/client/windowsApp/build/install/windowsApp/bin/windowsApp.bat`；运行 `help` 查看 CLI。默认库为 `%LOCALAPPDATA%/IntelligentReader/reader.db`，可用 `READER_LOCAL_DB` 指向独立测试库。CLI `import` 后执行 `process`；也可在界面中导入或刷新时处理待执行任务。GUI 入门支持导入、阅读、检索和笔记，版本更换、位置、导出及演示问答使用 CLI。

## 服务端联调

```powershell
mvn -B -f product/server/pom.xml verify
java -jar product/server/target/reader-server-0.1.0-SNAPSHOT.jar
```

测试启动临时 PostgreSQL，不需要 Docker，须具备运行该数据库的权限。Windows 上建议将仓库检出到 ASCII 路径，避免 PostgreSQL 测试二进制路径编码问题。本轮在 PostgreSQL 14.20 验证 Flyway V1–V3、HTTP 登录、重复 push/pull、SSE/最终查询以及任务租约失效后的恢复。

实际运行前，准备空的 PostgreSQL 数据库并以开发专用角色运行迁移，设置 `READER_DB_URL`、`READER_DB_USER`、`READER_DB_PASSWORD` 和稳定随机的 `READER_SYNC_CURSOR_SECRET`（至少 32 UTF-8 字节）。默认仅绑定 `127.0.0.1:8080`。可用 `READER_DEV_ACCOUNT_ID`、`READER_DEV_LOGIN`、`READER_DEV_PASSWORD_HASH` 预置一个本地联调账号（UUID、登录名、BCrypt 哈希；无默认凭据）。服务端没有注册流程，请勿在生产或公共网络部署。

- REST 请求均携带 `X-Contract-Version: 1`；除登录/刷新外需 `Authorization: Bearer …`。同步 push、设备撤销和 AI 创建/取消需要 `Idempotency-Key`。
- 登录：`POST /api/v1/session/login`，JSON 字段 `loginName`、`password`、`deviceId`（UUID）、`clientVersion`；不要把真实口令或令牌放到 Git 或终端历史。同步载荷只允许结构化进度、受限短笔记和删除，其细节在 `server/src/main/java/reader/server/identitysync/package-info.java`。客户端同步出站队列、合并/重基和系统凭据存储尚未接入；目前只能使用 API 联调。
- AI 演示默认关闭。仅在本地联调时配置服务端 `READER_AI_DEMO_ENABLED=true`，客户端 `READER_ALLOW_DEMO_AI=true`、`READER_ACCESS_TOKEN` 和可选 `READER_GATEWAY_URL`。完成本地索引后运行 `windowsApp.bat ask <document-id> <search-phrase> <question>`，核对预览后输入 `YES` 才发送一个短片段。默认是环回 HTTP，非环回必须 HTTPS；客户端不跟随重定向。演示适配器不调用外部模型。
- `POST /api/v1/ai/queries` 创建请求；`GET /api/v1/ai/queries/{queryId}/events` 提供状态事件；`GET /api/v1/ai/queries/{queryId}` 返回固化结果，`POST …/{queryId}/cancel` 用于取消。不将事件当作最终答案。演示不持久化问题或原证据，服务重启后明确失败而不是重新外发。
- `READER_AUDIT_RETENTION_DAYS=0`（默认）不启用审计清理。只有确认保留策略后才设正值；它不决定同步 tombstone 的期限。

## Android 验证

需要 JDK 21、Gradle 8.9、Android SDK Platform 35 和 Android 12+ 设备或模拟器。设置 `ANDROID_HOME` 或本地 `client/local.properties` 的 `sdk.dir`，然后运行：

```powershell
gradle -p product/client -Pandroid :androidApp:testDebugUnitTest :androidApp:assembleDebug
```

本轮已验证 AGP 配置可解析，Android 独立检索 JVM 测试通过；本机缺少 SDK，APK、安装、SAF 授权和进程重建均未验收。补齐 SDK 后先检查首次/重复导入、文件选择取消、持久笔记、后台切换及大文件降级，再做双端同源语义验证。[Android 模块说明](client/androidApp/README.md)

## 一期后续验收门槛

1. **文档与检索**：评估 Android PDF、双端本地 OCR、定位坐标、向量与混合检索；使用构件 47 的金标样本与资源门槛。当前 PDF 只有 Windows 文本层，不包含 OCR 或 PDF 图形渲染；Android 只有文本搜索。
2. **双端持久任务与同步**：接入 Android 持久任务和系统凭据存储，完善本地事务 outbox、冲突副本、撤权、同步重放和长期离线重基；按批准的 tombstone 保留策略验证删除。不得把服务端当前的冲突拒绝当作完整冲突处理。
3. **模型与问答**：先确认模型供应方、固定快照、数据政策和证据预算，再接入真实模型；增加可核验引用、输出评测、弱网和取消的完整验收。当前只有演示问答、非生产凭据和客户端版本/块/文本核验。
4. **部署与安全**：确认正式账户、TLS 终止、限速、密钥轮换、数据库角色隔离、内容无关日志及保留策略；验证真实部署、设备与升级矩阵。当前未达到生产上线或一期全量验收。
