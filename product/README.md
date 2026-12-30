# 智能阅读器 · 产品开发初版

此目录从 `cf3fb62` 上的产品空基线起步。`experiments/` 只用于参考，不参与产品构建。需求分析 V0.3、架构说明书 36 V1.1、ADR 23 V1.3 和构件 45–47 是本轮输入；构件 API 是内部开发合同，不是已发布的 API。未导入 2 组 DDL、OpenAPI 或业务实体，未修改原交付物。

产品增量见[架构验证增补](../docs/架构设计/阶段成果-V0.4-双端需求补充/34A-产品实现与验证证据追踪增补-V1.0.md)、[构件代码追踪](../docs/构件设计/阶段成果-V1.0/49-产品代码与构件验证追踪增补-V1.0.md)和[开发决策记录](../docs/开发追踪/01-产品开发决策记录.md)。

课堂展示可直接使用[双端离线演示指南](demo/README.md)及合成文档，不需要配置网关、账号或模型。

**Windows 日常使用不需要构建。** 双击 `reader-windows-portable` 解压目录中的 `IntelligentReader.exe` 打开原有本机书架；演示用 `IntelligentReaderDemo.exe`，每次创建独立的临时库。目录自带 Java，不需要另装 JDK、运行命令行或联网；请保留相邻的 `app/` 和 `runtime/`。这是未签名的便携开发包，不是正式安装程序。

## 代码与职责

| 模块 | 配置 / 源码 / 验证 | 本轮交付 |
|---|---|---|
| 共享核心 | `client/settings.gradle.kts`、`client/shared/{build,android}.gradle.kts`、`src/commonMain` / `src/commonTest` | 平台无关文本分块、Markdown 标题路径与测试向量。JVM 测试、Android debug 构建已验证。 |
| Windows | `client/windowsApp/build.gradle.kts`、`src/main/kotlin` / `src/test/kotlin` | Swing 窗口与 CLI；TXT/Markdown、PDF 文本提取和可选本地 OCR；SQLite 版本、任务租约、全文索引、阅读位置、笔记、Markdown 导出；显式进度同步试点和演示问答。 |
| Android | `client/androidApp/build.gradle.kts`、`client/gradle.properties`、`src/main/kotlin` / `src/test/kotlin` / `src/androidTest/kotlin` | Android 12+ SAF 选择、持久 TXT/Markdown 导入、按段续读、当前文档或有界文档库搜索、按段笔记、显式 Markdown 导出及可信本地 PDF 只读预览。不申请 `INTERNET`。 |
| 服务端 | `server/pom.xml`、`src/main/resources/application.yml`、`src/main/resources/db/migration`、`src/main/java` / `src/test/java` | 单应用内 `identitysync`、`ai`、`taskaudit` 三个逻辑单元，各写自己的 PostgreSQL 表。REST/JSON、SSE、最终结果轮询；任务租约与无内容审计，无消息代理。 |

原文与解析结果、全文索引、平台路径留在本机。Windows 导入保存只读内容快照，原文件不写入；版本哈希匹配用于去重，显式关联才更换现行版本。旧锚点保留笔记但标为 `stale`，旧版本不参与检索。文档队列状态和索引写入同事务提交；已过期租约不能写入结果。没有可用 OCR 能力、识别失败或超出限额的 PDF 页面保留降级标记，不伪造识别结果。

## Windows 离线运行

在仓库根目录，使用 JDK 21 和 Gradle（本轮 JVM 在 Gradle 9.5.1 验证）：

```powershell
gradle -p product/client :shared:jvmTest :windowsApp:test :windowsApp:installDist
gradle -p product/client :windowsApp:run --args='gui'
```

分发包入口为 `product/client/windowsApp/build/install/windowsApp/bin/windowsApp.bat`；运行 `help` 查看 CLI。默认库为 `%LOCALAPPDATA%/IntelligentReader/reader.db`，可用 `READER_LOCAL_DB` 指向独立测试库。CLI `import` 后执行 `process`；也可在界面中导入或刷新时处理待执行任务。GUI 支持导入、阅读、检索和笔记；选中文档后点 `Export notes`，可将该文档的笔记保存为 UTF-8 Markdown，不覆盖已有文件。在正文点选目标段落，按 `Save position` 保存；再次打开同一文档后按 `Resume` 返回该段，旧版本位置不会用于定位。搜索默认在选中文档中进行；勾选 `All documents` 搜索全库，在结果中选一项跳转至原文段落。文档版本已变更时，需刷新并重新搜索（PV-W22）。选中文档后可用 `Replace version` 显式更换版本，旧位置和笔记不迁移到新版本；并发换版时需刷新后重新确认（PV-W23）。CLI 原有版本、位置与导出命令仍可用。

在 Windows 构建机完成 `:windowsApp:installDist` 后，以 JDK 21 的 `jpackage` 运行 `./product/scripts/package-windows-app.ps1 -OutputRoot <已有输出目录>`。该步骤生成两个原生启动器和内置运行时，不需要 WiX；输出的 `IntelligentReader/` 目录可整体打包与双击。Product CI 保留开发分发件，并另传 `reader-windows-portable`。

完整离线演示包可做实物验收：将 `READER_DEMO_TEST_PACKAGE` 指向含 `windowsApp/` 和 `demo/` 的解压根目录，按下文配置可信本机 Tesseract（`eng`），从仓库根目录运行 `gradle -p product/client :windowsApp:test --tests reader.windows.PackagedDemoAcceptanceTest`。测试用包内 E5 模型和两份样例验证跨文件排序与单文件范围，并确认扫描 PDF 没有文字层、OCR 后能查到第 1 页且原件未变。未配置包目录时跳过，不访问网络，也不替代手动 GUI 验收。

本地搜索结果显示命中附近的预览；打开时选中实际匹配文字，含同一正文块内仅有空白差异的跨行短语。若索引命中仍无法可靠映射到原文，例如因标点或重音归一化，只打开命中段落并提示未高亮（PV-W28/W40）。

Windows 窗口导入完成后优先打开刚导入的文档；普通刷新仍保留原选择（PV-W41）。

打开文档后点 `Outline` 可跳到当前版本的 Markdown 标题路径变化处，或具有已索引文本块的 PDF 页。目录最多显示前 500 项；未索引页不在目录中（PV-W30）。`Preview PDF page` 则从当前版本的本地原始副本读取指定页，默认采用光标所在块的页码（如有），支持未索引页；仅显示页面，不声称高亮引用坐标（PV-W43）。

本地演示网关按下文启用后，选中文档并点 `Demo ask`。输入检索词和问题后，界面预览问题与当前版本的一条摘录；确认后才提交，并展示答案、端侧引用核验状态和查询 ID。桌面入口仅接受 `http://127.0.0.1` 上的网关（默认端口 8080），不使用代理、不跟随重定向。演示默认关闭，日常本地检索不要求启动网关；真实模型接入状态不变（PV-W25）。

答案中的当前版本引用通过核验时，可点 `Open cited block` 跳到本机原文段落，并选中确切的引用摘录。客户端跳转前再次核对版本、段落和摘录，失效时提示刷新，不尝试猜测位置或联网（PV-W26/W27）。

服务端受理后，Windows 窗口可点 `Cancel demo query`（PV-W36）。取消独立于等待答案，只发送已授权会话和查询 ID，不重发证据；界面区分确认取消、已先完成或失败，以及取消未确认。

Windows 演示问答的 SSE 等待超出 3 秒会关闭本地流并轮询最终结果；调用线程被中断时不继续轮询，也不自动发送取消请求（PV-W04）。服务端受理后 CLI 会立即显示查询 ID；如需停止服务端演示任务，在另一终端沿用相同网关和已授权会话，运行 `windowsApp.bat ask cancel <query-id>`。取消只发送查询 ID，不重发问题或摘录。返回 `cancelled` 才确认已取消；`completed` 表示答案已先完成，`failed` 表示任务已失败；`AI_CANCEL_UNCONFIRMED` 不表示已取消（PV-W07）。独立的本地检索不受影响。

可选 OCR：在当前终端配置 `READER_OCR_TESSERACT` 为可信本地 `tesseract.exe` 的绝对路径，`READER_OCR_TESSDATA` 为本地模型目录绝对路径，`READER_OCR_LANG` 为已安装的语言，例如 `eng` 或 `chi_sim+eng`。不自动搜索、安装或联网调用引擎。只处理无原生文本的 PDF 页面，OCR 结果进入本地索引；应用尝试清理临时图像和文本。OCR 受页数、像素和子进程执行时间限制，未成功的页面仍标 `OCR_REQUIRED`。无已索引块的失败文档或待 OCR 文档可以 `retry <document-id>` 再 `process`；有既有文本块的版本不重排锚点。首次验证请使用新建的本地测试库和合成扫描 PDF。

Windows 界面中打开解析失败或待 OCR、且没有已索引文本的文档后，可点「重试解析 / OCR」并确认，从本机副本重试。若扫描件缺少 OCR 配置，重试入口先打开本机设置；已验证的设置只在当前会话内保留。确认后若发现已换版则拒绝重试；不重建已有索引或移动锚点（PV-W31）。

Windows 阅读页可点 `Go to note`，从当前版本的笔记预览跳到对应正文块。跳转前复核文档版本和笔记；已改动或不存在的笔记不跳转。仅定位，不保存新的续读位置（PV-W32）。

选中文档后点 `Edit note` 可修改当前版本的笔记正文，不改变文档、版本或段落锚点。并发修改或已换版时不覆盖，需刷新后重试（PV-W24）。

点 `Delete note` 选中并明确确认后，才会删除该条当前版本的本机笔记（PV-W38）。若正文、锚点或版本已变化则拒绝；不移动续读位置，不修改已导出的文件，也不发送同步删除请求。

## 服务端联调

```powershell
mvn -B -f product/server/pom.xml verify
java -jar product/server/target/reader-server-0.1.0-SNAPSHOT.jar
```

测试启动临时 PostgreSQL，不需要 Docker，须具备运行该数据库的权限。Windows 上建议将仓库检出到 ASCII 路径，避免 PostgreSQL 测试二进制路径编码问题。本轮在 PostgreSQL 14.20 验证 Flyway V1–V4、HTTP 登录、重复 push/pull、SSE/最终查询、任务租约失效后的恢复以及合成试点的预算预占。

实际运行前，准备空的 PostgreSQL 数据库并以开发专用角色运行迁移，设置 `READER_DB_URL`、`READER_DB_USER`、`READER_DB_PASSWORD` 和稳定随机的 `READER_SYNC_CURSOR_SECRET`（至少 32 UTF-8 字节）。默认仅绑定 `127.0.0.1:8080`。可用 `READER_DEV_ACCOUNT_ID`、`READER_DEV_LOGIN`、`READER_DEV_PASSWORD_HASH` 预置一个本地联调账号（UUID、登录名、BCrypt 哈希；无默认凭据）。服务端没有注册流程，请勿在生产或公共网络部署。

同步推送和拉取默认关闭，已授权请求返回 `503 SYNC_UNAVAILABLE`；登录和当前会话接口不受该开关影响。对新建的隔离联调库，需在启动服务前显式设置 `READER_SYNC_ENABLED=true` 才能测试同步；恢复库不能直接沿用此设置，须先按[恢复放行手册](server/ops/sync-recovery.md)核验。

隔离 PostgreSQL 与 HTTP 合同测试验证：设备撤权成功后，新收到的拉取、推送（包括重放已确认请求）和令牌刷新被拒绝；同账号其他设备仍能读取已提交进度（PV-S18）。不等同于飞行中请求取消或客户端撤权交互已验收。

同步推送在账号写事务内再核验设备会话，先验权，再读取幂等确认或写入同步数据。撤权先提交时，推送返回 `401 AUTH_REQUIRED`；已先取得锁并完成的推送不会被追溯撤销（PV-S19）。

- REST 请求均携带 `X-Contract-Version: 1`；除登录/刷新外需 `Authorization: Bearer …`。同步 push、设备撤销和 AI 创建/取消需要 `Idempotency-Key`。
- `/api/v1/` 的令牌、同步、问答（含 SSE）和认证失败响应均设置 `Cache-Control: no-store`；非 API 路径不受影响（PV-S17）。
- 登录：`POST /api/v1/session/login`，JSON 字段 `loginName`、`password`、`deviceId`（UUID）、`clientVersion`；不要把真实口令或令牌放到 Git 或终端历史。`GET /api/v1/session/current` 返回当前授权的会话与设备 ID。服务端同步载荷只允许结构化进度、受限短笔记和删除，详见 `server/src/main/java/reader/server/identitysync/package-info.java`；Windows 客户端当前仅同步进度。
- AI 演示默认关闭。仅在本地联调时配置服务端 `READER_AI_DEMO_ENABLED=true`，客户端 `READER_ALLOW_DEMO_AI=true`、`READER_ACCESS_TOKEN` 和可选 `READER_GATEWAY_URL`。完成本地索引后运行 `windowsApp.bat ask <document-id> <search-phrase> <question>`，核对预览后输入 `YES` 才发送一个短片段。默认是环回 HTTP，非环回必须 HTTPS；客户端不跟随重定向。演示适配器不调用外部模型。
- `POST /api/v1/ai/queries` 创建请求；`GET /api/v1/ai/queries/{queryId}/events` 提供状态事件；`GET /api/v1/ai/queries/{queryId}` 返回固化结果，`POST …/{queryId}/cancel` 用于取消。不将事件当作最终答案。演示不持久化问题或原证据，服务重启后明确失败而不是重新外发。
- 演示服务取消先固化终态，再移除排队任务或尝试中断运行线程。适配器即使迟到返回，答案也不会覆盖 `cancelled`；已完成答案保持不变。此验证不表示真实供应商已停止生成或计费（PV-S09）。
- `READER_AUDIT_RETENTION_DAYS=0`（默认）不启用审计清理。只有确认保留策略后才设正值；它不决定同步 tombstone 的期限。

本机模拟问答验证：`mvn -o -B -f product/server/pom.xml '-Dtest=AiGatewayLoopbackTest' test`。测试启动临时 PostgreSQL 和随机环回端口，验证合成账号登录、提交问答、SSE 终态和最终结果；不启动桌面应用，也不调用真实模型。

### Windows 本机真实问答演示

- 预备：JDK 21、PowerShell 7、已构建的 Spring Boot JAR 和 Windows 客户端，以及 `server/target/embedded-pg` 下解包的 PostgreSQL（运行一次 Windows 服务端数据库集成测试即可准备它）。密钥从服务端环境变量 `PACKY_AZURE_API_KEY` 读取，不随演示包分发。
- 从仓库根目录运行 `pwsh -File product/scripts/start-local-live-demo.ps1 -WindowsApp <新版 IntelligentReader.exe 的绝对路径>`。脚本启动环回数据库和网关、为本次演示登录，再打开桌面。网关通常为 `http://127.0.0.1:8080`，实际以启动提示为准；它是 API，不是网页版。答辩前启动，令牌过期时关闭并重新运行脚本。
- 导入 [现场问答示例](demo/现场问答示例.md)，顶部搜索框填「备用灯泡」，右侧输入「有几座灯塔需要更换备用灯泡？」。核对摘录后确认；点击回答下方的引用返回原文。清空顶部搜索框时，系统使用问题本身检索；如已配置端侧模型，关键词无命中时也可尝试语义检索。
- 真实路由默认开启，但仅接受环回配置、有有效会话、逐次确认且不超限的请求；`READER_AI_DOCUMENT_LIVE_ENABLED=false` 可关闭。问答使用 `gpt-6-sol` 的 Responses 接口，需要联网且可能计费。失败不会回退为模拟结果，旧固定样本试点及其预算不变。

真实模型试点尚未放行。`/internal/pilot/readiness`（GET）、`/internal/pilot/preview` 与 `/internal/pilot/run`（POST）是独立于演示 API 的服务端管理员入口，默认关闭，不应经反向代理暴露。它们仅接受环回来源和通过 `X-Pilot-Operator-Secret` 提交的专用操作者密钥；预览固定合成样本，运行还需匹配一次性尝试 ID 和明确确认。

`readiness` 仅读取本地状态，不创建预览、不连接计数服务或供应商、不预占预算。未授权返回 `403 PILOT_CLOSED`；已授权但未满足条件时按顺序返回首个 `503` 原因：

| 诊断码 | 检查项 |
| --- | --- |
| `PILOT_BUDGET_BLOCKED` | 结合 `budgetGate` 检查账本是否可读、是否启用、价格是否核验、额度是否足够。 |
| `PILOT_VERIFICATION_REFERENCES_MISSING` | 缺少经核验的放行记录或计数规则记录；不要用占位值。 |
| `PILOT_COUNTER_URL_INVALID` | 计数地址必须为 `http://127.0.0.1:<端口>/count`。 |
| `PILOT_CREDENTIAL_MISSING_OR_INVALID` | 检查服务进程中 `PACKY_AZURE_API_KEY` 是否存在且符合 Bearer 格式，不打印其值。 |

`200 PILOT_PREVIEW_AVAILABLE` 仅表示本地预览条件满足，不证明计数服务可用、密钥有效或供应商已验证。预算必须单独启用并核验价格。环回 `/count` 计数服务需按完整出站 JSON 返回 SHA-256 和精确输入 token 数；哈希绑定不能证明计数规则正确。计数服务及专用项目的版本、价格、政策和授权仍需按 RD-06 核验，不能凭环境变量或测试结果放行真实调用。离线核验：`mvn -o -B -f product/server/pom.xml '-Dtest=PilotAdminControllerTest,PilotAdminServiceTest,PilotInputCounterTest,SyntheticPilotTest' test`。

#### Windows 真实问答试点入口

- 仅限已经核验并放行的本机试点。服务端使用环回监听、配置 PostgreSQL 和迁移，按 RD-06 设置 `READER_PILOT_ENABLED=true`、`READER_PILOT_RELEASE_REFERENCE`、`READER_PILOT_TOKEN_RULE_REFERENCE`、`READER_PILOT_COUNTER_URL`；由服务端进程读取 `PACKY_AZURE_API_KEY`。不要使用占位计数或价格开启试点。
- 桌面和服务端都通过 `READER_PILOT_OPERATOR_SECRET` 获取同一个专用操作者密钥（至少 32 字符），桌面不需要模型密钥。启动 Windows 普通客户端前设置 `READER_ALLOW_LIVE_PILOT=true`；用 `READER_GATEWAY_URL` 指定环回地址，默认 `http://127.0.0.1:8080`。不要使用离线演示启动器。
- 在右侧「智能问答」选择「真实问答试点」，阅读外发目标和固定样本后确认；预览五分钟后失效，每次确认只提交一次。它不读取当前文档、搜索结果或问答输入框，也不会用模拟内容替代失败的模型回答。
- 普通文档仍走本地检索和显式开启的本机模拟问答。单次真实探针通过不等于允许桌面试点或文库摘录外发。

`SyntheticPilotOperator` 可在内部离线演练固定样例的人为确认，使用独立预览类型，不触发传输或计费，也不构成真实调用授权（PV-S20）。

按[开发决策 RD-05](../docs/开发追踪/01-产品开发决策记录.md#rd-05试点供应方优先级)，首选 `https://cf.api.fan/v1` / `gpt-6-sol`。`PackyPilotTransport` 只接受固定合成样本，使用 Java HTTP 客户端将 JSON POST 到 `https://cf.api.fan/v1/responses`，不使用 `/chat/completions`；限制响应大小，不跟进 3xx 或重试失败请求。`PilotResponsesCodec` 拒绝模型不一致、截断、拒答和非预期输出。测试使用假凭据和网络替身；设置 `PACKY_AZURE_API_KEY` 不会开启联网。执行 `mvn -B -f product/server/pom.xml '-Dtest=PackyPilotTransportTest,PilotResponsesCodecTest,SyntheticPilotTest' test`；结果不代表供应方已经互通或快照已锁定。

`PilotHttpExchange` 的 JDK 客户端在离线测试中装配到环回服务，管理员入口仅在显式放行后才会构造固定供应商客户端。它不使用代理或自动重定向；期限覆盖完整响应体，成功响应流最多接收 64 KiB。复现：`mvn -B -f product/server/pom.xml '-Dtest=PilotHttpExchangeTest,PackyPilotTransportTest' test`。测试不读取专用项目凭据，不代表真实供应商侧行为已验收。

环回集成（PV-S08）复用 PostgreSQL/Flyway 测试库，装配固定样本、预算与 HTTP 合同：接收方能从独立连接读到已提交的预占；未确认或预算关闭不发请求；响应体超时保留预占，同一预览不能再次发送。复现：`mvn -B -f product/server/pom.xml '-Dtest=SyntheticPilotBudgetTest,PilotHttpExchangeTest,PackyPilotTransportTest' test`。测试中的固定 token 计数和假凭据仅用于预验收。

V4 默认关闭。100 次 / USD 2 的累计硬上限按每次最大 token 用量和已核验价格预占；超时也保留额度，同一预览不重发。账本仅记录内部尝试 ID、金额和时间，不接收证据；不要手工启用、清空或用旧备份重置账本。专用项目的快照权限、实际定价和数据政策仍须核验。见[开发决策 RD-04](../docs/开发追踪/01-产品开发决策记录.md)。

### Windows 进度同步试点

只允许显式开启的环回 HTTP 网关。设 `READER_ALLOW_SYNC=true`、`READER_SYNC_DEVICE_ID`（登录时的 `deviceId`）、`READER_SYNC_SESSION_ID`（登录返回的 `sessionId`）及 `READER_ACCESS_TOKEN`（登录返回的短期令牌）。可用 `READER_GATEWAY_URL` 更改 `http://127.0.0.1:8080` 的端口；不会跟随重定向。客户端对每次拉取/推送核对会话与设备；令牌不写入本地同步数据库。

1. 用 `position` 保存当前版本的读到块序号；计算的是可索引文本块比例，不是 PDF 页比例。先运行 `sync pull`，再用 `sync status` 查看远端同一版本的修订；未发现远端进度时使用修订 `0`。
2. `sync queue <document-id> <expected-remote-revision>` 保存不变的操作 ID 和待发载荷。`sync push <operation-id>` 输入 `YES` 才发出；响应中断可用同一 ID 重试。出站业务载荷只含版本哈希与阅读百分比，不含原文、路径或笔记。
3. `sync status` 查看 `QUEUED`/`ACKED`/`BLOCKED` 和远端快照。已拉取的远端删除标记会拒绝同一进度的新排队，已有待发操作在尝试发送时转为 `BLOCKED`（`SYNC_REMOTE_PROGRESS_DELETED`），不发请求、不删除本机阅读位置或笔记。出现修订冲突或重基要求时也不会自动改写本机进度；用 `sync discard <operation-id>` 可放弃本地待发项，但不能撤回服务端已接受的操作。自动重基、笔记同步、Android 同步和系统凭据存储尚未接入。
4. 如果原会话仍有效且服务端推进了同步纪元，可运行 `sync rebase` 并输入 `YES`。须先处理全部 `QUEUED` / `BLOCKED` 项；不会自动丢弃或重发。最多拉取 100 页；断线、缺页、纪元再次变化或历史无法保全已知删除时保留旧快照。命令只读网关，不改本机阅读位置、笔记或历史队列（PV-W06）。

`sync rebase` 不能补回服务端快照缺失的删除记录。隔离 PostgreSQL 对照试验（PV-S10）中，仅推进纪元会拒绝旧游标，但若快照早于删除，从头拉取仍会看到旧内容。RD-07 A 要求用库外证据证明已确认删除未丢失，再按[恢复放行手册](server/ops/sync-recovery.md)做库内检查、验证新纪元和人工放行（PV-S11）；实际日志归档和生产恢复未验收。

Windows 收到 `503 SYNC_UNAVAILABLE` 时，不把操作标成冲突，不改游标或远端快照；已排队的操作、阅读位置和笔记保留。待同步恢复后，再按服务端返回的纪元处理旧操作，不自动重发（PV-W08）。试点 HTTP 响应接收上限为 450,000 字节，五秒期限包含响应体（PV-W17）。

排查待发或受阻操作时，用 `sync inspect <operation-id>` 对照已排队的百分比、基础修订和本机最后观察到的远端状态，并确认排队版本是否仍为当前版本（PV-W29）。它不向网关发请求，不自动刷新、重试或合并；远端状态可能不是最新。

`sync status` 还会为待发或受阻项给出基于当前本地快照的提示，例如版本已换、已观察到删除或新修订、需要显式处理的冲突。该命令不发请求、不重试、不自动丢弃（PV-W42）。

仅对 `BLOCKED / REVISION_CONFLICT`，若已经拉取同一版本中更新、未删除的远端进度，可用 `sync resolve <operation-id>` 查看本机与最后观察到的远端百分比。输入 `YES` 后原子丢弃旧待发项并按该修订排入一个新操作；条件变化时拒绝，不发请求、不改本机阅读位置。要发送新操作仍须另行确认 `sync push`；不自动合并冲突（PV-W33）。

双实例回归使用两个独立 SQLite 库与内存测试网关验证冲突、显式重排、拉取收敛和删除传播；不修改两边本机阅读位置（PV-W34）。该结果不替代真实 HTTP 网关、PostgreSQL 或部署环境的双客户端联调。

环回双客户端联调（PV-W35/W37）用两个独立 SQLite 库访问随机端口的 Spring Boot 服务及独立嵌入式 PostgreSQL。验证合成进度的幂等重放、修订冲突与显式重排、拉取收敛、墓碑传播及本地阅读位置隔离。撤权后，旧设备的拉取、推送和已确认请求重放被拒绝，另一设备仍能读取已提交进度。不使用生产账户或数据库，默认 CI 不启动此联调。JDK 21、Maven 和 Gradle 就绪后，从仓库根目录运行 `./product/scripts/test-loopback-sync.ps1` 可一键启动、等待、验证并回收测试夹具。若需手动调试，开两个 PowerShell 窗口，两边都设置 `READER_SYNC_FIXTURE_DIR` 为同一个新建空白私有目录的绝对路径：

1. 服务端运行 `mvn -B -f product/server/pom.xml '-Dtest=TwoClientSyncFixtureTest' test`。
2. 看到该目录出现 `ready.json` 后，三分钟内运行 `gradle -p product/client :windowsApp:test --tests reader.windows.sync.RealHttpTwoClientProgressSyncTest --rerun`。
3. 两条命令均须通过。服务端退出时删除合成会话文件；每轮使用新目录，不复制或分享会话文件。临时数据库不代表生产部署、真实设备撤权或长期离线同步已验收。

同一联调还在隔离测试库保留历史的前提下提升同步纪元（PV-W39）。存活客户端的旧游标被拒绝，显式重基后保留已知墓碑、已提交进度和本机阅读位置。此测试模拟纪元切换，不执行生产备份还原或自动重基。

普通 `sync pull` 每次拉取一页；SQLite V3 分开保存服务端最新修订与本机已消费修订。页内、跨页缺号或重复、有变更但游标未变、尚未追平却返回空页都会拒绝整页。SQLite V2 升级后首次拉取从零重新校验，旧快照和队列保留，旧事件不会覆盖已观察到的新修订（PV-W20）。

## Android 验证

构建需要 JDK 21、Gradle、Android SDK Platform 35 和 Build Tools 35.0.0；本轮使用 Gradle 9.5.1。设置 `ANDROID_HOME` 或本地 `client/local.properties` 的 `sdk.dir`，然后运行：

```powershell
gradle -p product/client -Pandroid :androidApp:testDebugUnitTest :androidApp:assembleDebug
```

Android 单元测试与 debug APK 编译已在本机验证，产物位于 `client/androidApp/build/outputs/apk/debug/androidApp-debug.apk`。SQLite V3 保存导入任务，WorkManager 处理已复制到本机的文本。API 34 模拟器和荣耀 60 真机已验证合成数据的 SQLite 迁移、SAF 导入/导出、强停重开和同签名 debug APK 覆盖升级；最近一轮检索修复仅在本机与模拟器回归。低存储、硬断电、其他设备及 release 签名与升级仍待验证。[Android 模块说明](client/androidApp/README.md)

在书架进入本地 PDF 页面，选择可信文件只预览；另行点击导入才会保存应用私有副本，可在 PDF 列表重开或移除（最多 20 份，每份 25 MiB）。主进程仅把只读文件描述符和页码交给非导出的隔离渲染服务；服务不可用时不回退到主进程解析。API 34 模拟器覆盖合成文件的发布、重开和遗留暂存文件清理；后者通过构造孤立暂存文件验证，不等同于强停、低存储或真实 SAF 提供方验收（PV-A19/A20）。

从 PDF 列表重开私有副本时，恢复上次成功显示的页；无法恢复时尝试首页。页码只保存在本机，随副本移除，选择器临时预览不记录持久页码（PV-A24）。

新导入的 PDF 私有副本在列表显示系统文件选择器提供的有效名称；旧副本或名称不可用时仍按短 ID 区分。显示名称仅保存在本机，不保存来源路径或 URI（PV-A29）。

同名 PDF 私有副本会在列表加上短 ID，打开和移除仍按副本 ID 执行；不改文件名、原始显示名称或存储格式（PV-A30）。

在 Android 15（API 35）及以上，点「读取本页文字（按需）」可从隔离渲染进程提取已显示页面的原生文字，最多返回 4,096 个 UTF-16 码元。无可提取文字时明确提示，旧版系统保留图片预览；文字不保存、不联网、不做 OCR 或索引（PV-A31）。

同一页面也可输入待查原生文字并点「本页定位」（PV-A32）：隔离进程返回有限的页内匹配框，客户端按实际位图和显示比例高亮，重复点击跳转到下一处；「上一处匹配」可以回绕，切页清除位置（PV-A39）。API 31–34 保留图片预览；该功能不做 OCR、跨页搜索、引用锚点持久化或索引。

打开书架中的私有 PDF 副本后可收藏当前页、点击书签跳转或取消收藏（PV-A33）；每份最多 20 页，重开后仍可用，移除私有副本会清理对应书签。临时预览不保存书签；书签不联网、不跨端同步。

PDF 成功显示后，可输入 `1` 到总页数之间的页码并点「跳转到页」。越界输入不改变当前页；渲染期间禁用跳转，私有副本仅在成功显示目标页后更新续读位置（PV-A26）。

笔记导出使用 SQLite V4 的持久队列：先保存私有 Markdown 快照，再选择具有持久写入授权的 SAF 目标；WorkManager 交付，结果不确定时不自动重写目标。API 34/35 模拟器覆盖快照、测试提供方交付和不可自动重试的打开失败（PV-A21/A36）。

API 34 模拟器以独立 V3 数据库验证升级至 V4 时保留文档、笔记、续读和待导入任务（PV-A35）。另用独立调试包名实际覆盖安装 V3→V4，验证文档、笔记、续读位置，以及系统 SAF Downloads 交付 Markdown 后强停重开仍显示已交付（PV-A37）。不代表 release、真实设备、其他提供方或写入中断已验收。

在 Android 阅读界面点按「范围」切换当前文档与文档库。文档库搜索离线扫描最近 20 篇 TXT / Markdown，最多读取 8 MiB 并显示 30 条结果；受限时提示不完整。点结果跳到相应段落，不涉及 PDF 或持久全文索引（PV-A22）。

选中 TXT / Markdown 段落后，可显式加入「本机待发草稿」；SQLite V5 保留草稿，重开后可查看、逐项取消。同一文档、指纹和段落不重复保存，最多 50 条，满额不覆盖。普通续读不入队，草稿未绑定远端、不联网、不上传，不是 Android 跨端同步（PV-A40）。

SQLite V6 增加精确版本绑定与最小预览；V7 将绑定进一步隔离到网关。默认 APK 的草稿仍只保存在本机，不接联调入口（PV-A41/A42/A45、PV-C07）。

Android 15（API 35）增加 PDF「全文查找」：在隔离进程中有界扫描原生文字并列出命中页，可跳页后用既有页内定位高亮。达到时间或页命中上限明确显示部分结果；不做 OCR、持久索引或跨文件搜索。API 34 及以下继续提供页面图片预览（PV-A43）。API 35 模拟器用合成 PDF 验证不建索引的跨页命中、空结果和命中页定位（PV-A48）。

对导入后的私有 PDF，另提供按需建立、搜索和删除原生文字索引。索引按副本和精确 SHA‑256 版本存储在应用私有、不备份的 SQLite 中；提取取消或不完整不发布，删除索引不删原件。此功能不是 OCR、全库检索或跨端坐标核验（PV-A44）。

API 35 模拟器已通过合成多页 PDF 专项：隔离服务逐页提取、私有索引重开、查找后跳至命中页；替换副本内容后拒绝旧命中且不改续读页（PV-A47）。真机、真实文件提供方和 OCR 仍需单独验收。

### Android 本地同步联调

`syncLab` 使用独立包名 `reader.androidapp.synclab`，仅该变体声明 `INTERNET`，传输固定为 `http://127.0.0.1:<端口>`。只允许应用生成的合成文档进入联调；显式校验测试会话、绑定、持久排队和发送，载荷不含正文或笔记。丢弃待发操作不会撤回已提交的远端状态；本地阅读不受影响。默认 debug 和 release 不启用此入口（PV-A45）。

在指定在线模拟器上，用 JDK 21、Maven、Gradle 和 `adb` 从仓库根运行 `./product/scripts/test-android-loopback-sync.ps1 -EmulatorSerial emulator-5560`。脚本也接受显式的 `-Adb`、`-AppApk` 和 `-TestApk`；只设置和撤销本次拥有的反向映射。两个合成会话经实际 Spring HTTP 和隔离 PostgreSQL 检查待发重开、发送前未写入、确认后另一会话可读（PV-A46）。这不是 Windows ↔ Android 联调、正式账号同步或真实设备发布验收。

添加 `-CrossPlatform` 可复现 Windows ↔ Android 环回联调（PV-C08）。Windows JVM 客户端与 API 34 Android `syncLab` 在同一隔离 Spring/PostgreSQL 里分别使用合成会话：Windows 显式发送 50%，Android 只读查看后显式发送 100%，Windows 重开后拉取 100%；两端本机续读位置不变。`syncLab` 的「查看远端进度（只读）」仅用于已绑定的合成文档，不发送进度，也不应用远端位置。正式网关与账号不在此验收内。

`gradle -p product/client :windowsApp:test --tests reader.windows.sync.LostAcknowledgementReplayTest` 在合成故障夹具中验证提交后响应丢失：重开仍用原操作 ID 和请求重放，成功时确认；重放遇冲突时保留受阻和未确认状态（PV-W44）。这不证明跨纪元可自动确认。

同一脚本另支持 `-FaultScenario Revocation`、`Tombstone` 或 `Epoch`（不可与 `-CrossPlatform` 同用）。API 35 模拟器和隔离 Spring/PostgreSQL 验证了撤权后拒绝发送、保留未确认请求，删除后拒绝旧写和新排队，以及纪元切换后重开保留历史和本机续读、将旧请求标为待重基且不自动重发（PV-A49）。纪元切换不是实际长期离线或生产恢复演练。

`mvn -f product/server/pom.xml -Dtest=ShortNoteConflictSyncTest test` 验证合成短笔记合同（PV-S22）：V1 冲突拒绝旧写；V2 的同锚点旧编辑可另存服务端冲突记录，重放不重复，原笔记不被覆盖。双端共享合同只为 TXT/Markdown 的精确版本、解析模式和段落序号建立匹配。Windows 实验入口和 Android `syncLab` 支持显式拉取一页，把 V2 笔记、冲突副本、墓碑和分页检查点原子持久化，并可离线查看各自会话保存的冲突副本。默认不拉取，不允许发送笔记、附着或改写本机段落；双端笔记联调仍待验收。详情见 [RD-09](../docs/开发追踪/01-产品开发决策记录.md#rd-09一期笔记同步与段落冲突副本)。

长段落的命中若离段首较远，Android 打开结果时显示命中附近片段并高亮；点按原段落仍从段首阅读，笔记和续读锚点不变（PV-A38）。

选中 Android 正文段落后，可在该段的已保存笔记旁点「编辑笔记」。保存只更新正文，保留原笔记 ID、文档与段落；若原正文已变化或笔记已不存在，不覆盖。后续新建的导出快照读取更新后的正文，已经生成的快照保持不变（PV-A23）。

同处可点「删除笔记」并确认（PV-A34）。客户端复核文档指纹、段落、ID 和正文；不匹配则拒绝删除。新导出不包含已删笔记，原文和既有快照不变；不联网、不传播删除。

在 Android 阅读页点「查看当前文档笔记（最近 20 条）」，可按段落号和短预览找到已保存的笔记。点选后再次核对笔记和所在段落，匹配才跳转；不访问其他文档或网络（PV-A25）。

打开 Android Markdown 文档后，点「查看当前文档目录（最多 30 个标题）」可跳到标题所在段落。目录沿用现有解析结果，连续相同的标题路径合并；纯文本和无标题文档显示空目录（PV-A27）。

Android 书架可输入标题片段筛选本地 TXT / Markdown。清空输入恢复完整列表，筛选不搜索正文或笔记，也不关闭已打开的阅读页（PV-A28）。

双端测试复用 5 篇合成文档、15 个段落和 9 个查询的中文精确检索基准（PV-C05）；检查文档与段落命中，Android 还检查原文 UTF-16 偏移。该基准不比较排序、跨文档扫描的资源消耗或语义检索收益。

可选资源测量（PV-C06）复用相同夹具，设置 `$env:READER_CHINESE_SEARCH_MEASURE='1'` 后运行：

```powershell
gradle -p product/client :windowsApp:test --tests reader.windows.local.ChineseSearchReferenceTest --rerun --info
gradle -p product/client -Pandroid :androidApp:testDebugUnitTest --tests reader.androidapp.ChineseSearchReferenceTest --rerun --info
```

默认热身 3 次、采样 10 次，可用 `READER_CHINESE_SEARCH_WARMUPS`、`READER_CHINESE_SEARCH_SAMPLES` 调整。`CHINESE_SEARCH_MEASURE` 记录分阶段耗时、已用 JVM 堆快照和命中计数。Windows 测新 SQLite 库导入、解析、FTS5 建索引及查询；Android 在宿主 JVM 测内存块准备及逐文档扫描。堆快照不是峰值，两种口径不作性能排名，不设置合格阈值，也不代表真机或真实语料表现。

## 持续集成

GitHub Actions 的 [Product CI](../.github/workflows/ci.yml) 在 `main` 的推送和拉取请求中并行运行服务端 Maven `verify`、Windows 与共享核心 Gradle 测试及分发构建、Android 单测/lint/应用与测试 APK 构建。Windows 分发构建后执行 `./product/scripts/test-windows-demo.ps1`，只用合成资料和临时 SQLite 库验证离线主流程（PV-CI05）。CI 不连接设备、调用真实模型或部署；自动构建测试 APK 不等于通过设备验收。

[Loopback Sync / manual](../.github/workflows/loopback-sync.yml) 可手动运行 Windows 双客户端真实 HTTP 联调，使用进程内测试引导的隔离 PostgreSQL 与合成进度，不需要外部账号，也不进入普通推送的 CI（PV-CI06）。

`main` 的推送或手动构建通过对应任务后，在该次运行的 Artifacts 区可下载 `reader-windows-portable`、`reader-windows-development` 和 `reader-android-debug`，保留 7 天（PV-CI04）。便携版需完整解压，双击 `IntelligentReader.exe` 使用原本机书架，或双击 `IntelligentReaderDemo.exe` 使用临时书架；不需要另装 Java。只有开发版需要用 JDK 21 运行 `bin/windowsApp.bat gui`。Android 为 CI 调试签名，可能不能覆盖由本机或其他批次签名的 APK。为保留本机数据，不要为了安装 CI 版本而卸载已有应用。

## 一期后续验收门槛

1. **文档与检索**：Windows 便携演示包已用随包 E5 模型离线建索引并验证两份中文样例的跨文件排序与单文件范围；桌面端在启用语义检索后按需为检索范围建索引。扫描 PDF 已用本机 OCR 验证文字命中，打开原始 PDF 时定位到页，不保证页内高亮。API 35 模拟器已验证 Android 私有索引正向路径与不建索引的跨页查找服务（PV-A47/A48）。仍需验收 Android 私有 PDF 的真实设备与文件提供方、端侧语义与 OCR、跨端引用坐标，以及双端更广的中文金标和资源门槛；Windows 演示样例和合成夹具（PV-W21）不代表达到这些门槛。
2. **双端持久任务与同步**：Windows ↔ Android 已完成合成进度环回；双端分别验证撤权、墓碑拒绝旧写与纪元变化保护（PV-W35/W37/W39、PV-A49）。正式账号、HTTPS、真机故障、实际长期离线重基、真实链路响应丢失与双端笔记/冲突副本仍未验收；新版导出仍需真机、其他 SAF 提供方、release 升级和实际写入中断验收。
3. **模型与问答**：按[开发决策 RD-06](../docs/开发追踪/01-产品开发决策记录.md#rd-06专用项目核验与真实试点放行)核对首选专用项目的固定版本、实际计费、数据政策与授权，再接入真实模型；当前只有演示问答和环回试点验证，真实弱网与引用评测仍待验收。
4. **部署与安全**：可用[同步默认停用预检](server/ops/sync-gate-preflight.md)核对脱敏的配置声明；该检查不证明实际运行状态或恢复条件。确认正式账户、TLS 终止、限速、密钥轮换、数据库角色隔离、内容无关日志及保留策略；验证真实部署、设备与升级矩阵。当前未达到生产上线或一期全量验收。
