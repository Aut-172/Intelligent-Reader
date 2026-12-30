import fs from 'node:fs/promises';
import { createRequire } from 'node:module';
import path from 'node:path';
import { pathToFileURL } from 'node:url';

const require = createRequire(import.meta.url);
const modulePath = process.env.READER_NODE_MODULES;
const entry = require.resolve('@oai/artifact-tool', modulePath ? { paths: [path.dirname(modulePath)] } : {});
const { Presentation, PresentationFile } = await import(pathToFileURL(entry).href);
const out = process.argv[2];
if (!out) throw new Error('Specify an output directory');
const mergeEdition = process.argv.includes('--merge');
await fs.mkdir(out, { recursive: true });

const deck = Presentation.create({ slideSize: { width: 1280, height: 720 } });
const ink = '#142B29', paper = '#F7F4EC', mint = '#CEE0D4', pale = '#E6EDE3';
const green = '#236852', white = '#FFFFFF', muted = '#4D6159', gold = '#E6BC71';
const rule = '#C9D1C3', font = 'Microsoft YaHei';
const noLine = { style: 'solid', fill: 'none', width: 0 };
let counter = 0;
const notes = [];

function shape(slide, x, y, width, height, fill) {
  return slide.shapes.add({ name: `shape-${++counter}`, geometry: 'rect',
    position: { left: x, top: y, width, height }, fill, line: noLine });
}
function text(slide, value, x, y, width, height, size, color = ink, bold = false) {
  const box = slide.shapes.add({ name: `text-${++counter}`, geometry: 'textbox', fill: 'none',
    position: { left: x, top: y, width, height }, line: noLine });
  box.text = value;
  box.text.style = { typeface: font, fontSize: `${size}pt`, color, bold,
    verticalAlignment: 'middle', alignment: 'left', wrap: 'none',
    insets: { left: 0, right: 0, top: 0, bottom: 0 } };
  return box;
}
function page(section, title, subtitle) {
  const slide = deck.slides.add();
  slide.background.fill = paper;
  const index = deck.slides.items.length;
  text(slide, section, 76, 53, 900, 25, 14, green, true);
  text(slide, title, 76, 93, 1130, 78, 38, ink, true);
  text(slide, subtitle, 76, 173, 1130, 46, 18, muted);
  shape(slide, 76, 663, 1128, 1, rule);
  text(slide, '第 1 组  /  智能阅读器', 76, 675, 700, 24, 11, muted);
  text(slide, mergeEdition ? `1组 · ${String(index).padStart(2, '0')}` : `${String(index).padStart(2, '0')} / 08`,
    1135, 675, 70, 24, 11, muted);
  return slide;
}
function cue(slide, title, seconds, spoken, sources) {
  notes.push({ title, seconds, spoken });
  slide.speakerNotes.text = [`${seconds} 秒｜${title}`, spoken, '', '依据', ...sources];
}
function lines(slide, parts, x, y, w, size = 19, color = muted, step = 43) {
  parts.forEach((part, idx) => text(slide, part, x, y + idx * step, w, step, size, color));
}

{
  const slide = deck.slides.add();
  slide.background.fill = ink;
  shape(slide, 745, 0, 535, 720, mint);
  text(slide, '软件系统分析与设计   /   第 1 组', 76, 88, 630, 38, 17, mint, true);
  text(slide, '智能阅读器', 73, 216, 640, 116, 66, white, true);
  text(slide, '找到资料，回到原文', 78, 341, 630, 61, 29, gold, true);
  lines(slide, ['端侧检索、扫描识别与可核验问答'], 78, 428, 640, 20, mint);
  shape(slide, 79, 582, 58, 3, gold);
  text(slide, '课程项目答辩', 78, 601, 430, 33, 15, mint);

  shape(slide, 824, 140, 370, 448, '#A6BFAE');
  shape(slide, 803, 116, 370, 448, paper);
  text(slide, '阅读笔记  /  示意', 843, 154, 270, 27, 14, green, true);
  shape(slide, 844, 198, 286, 2, rule);
  text(slide, '如何延长续航？', 842, 226, 290, 59, 28, ink, true);
  text(slide, '降低传感节点的唤醒频率', 843, 315, 292, 35, 17);
  shape(slide, 842, 371, 282, 36, '#F2DCA9');
  text(slide, '减少电池的待机消耗', 852, 371, 265, 36, 17, ink, true);
  text(slide, '本地证据  /  供电记录', 843, 455, 280, 37, 15, green);
  cue(slide, '开场', 13, '大家好，这是第 1 组独立开发的智能阅读器。我们围绕一个任务讲清全过程：读者怎样找到资料、看见证据，再回到原文。', ['product/README.md；封面为概念示意，不是实机截图。']);
}

{
  const slide = page('01  /  需求调研与建模', '用户需要找到答案，也需要核对原文', '从课程资料阅读中提炼主用例：导入、检索、定位和批注。');
  const rows = [
    ['01', '资料跨格式', '可同时处理 PDF、Markdown 和纯文本。'],
    ['02', '表达与原文不同', '先找相近内容，再定位到具体来源。'],
    ['03', '扫描件无法选字', '本机识别文字，同时保留原始 PDF 页面。'],
  ];
  rows.forEach(([n, label, desc], idx) => {
    const y = 269 + idx * 110;
    text(slide, n, 79, y, 75, 58, 24, green, true);
    text(slide, label, 179, y, 340, 58, 24, ink, true);
    text(slide, desc, 544, y, 665, 58, 20, muted);
    if (idx < 2) shape(slide, 79, y + 81, 1120, 1, rule);
  });
  cue(slide, '需求', 24, '调研和建模把阅读问题拆成三个可验证的任务。资料分散在不同格式；用户说的词不一定出现在原文；扫描件根本没有可选中文字。因此我们将导入、检索、定位和批注写成主用例，并要求文档版本变化时不能错指旧证据。', ['docs/需求调研/；docs/开发追踪/01-产品开发决策记录.md（RD-01、RD-11）。']);
}

if (mergeEdition) {
  const slide = page('02  /  产品特点', '阅读资料时，可以从搜索结果回到原处', 'Windows 是现场演示主线；Android 提供独立的本地阅读入口。');
  shape(slide, 77, 268, 1126, 77, ink);
  text(slide, '怎样让传感节点更久不用换电池？', 106, 274, 1060, 63, 24, white, true);
  text(slide, '跨文档语义检索', 79, 389, 540, 59, 27, green, true);
  lines(slide, ['输入问题，从多份资料定位相关段落。', '在原文中核对结果并添加批注。'], 79, 456, 545, 18, muted, 46);
  shape(slide, 636, 387, 1, 170, rule);
  text(slide, '扫描 PDF 阅读', 674, 389, 530, 59, 27, green, true);
  lines(slide, ['扫描文字在本机识别、可搜索。', '切换原页，核对原始排版。'], 674, 456, 530, 18, muted, 46);
  cue(slide, '产品特点', 29, '第 1 组把跨文件找证据作为重点。现场会用两份合成记录搜索怎样延长续航，查看不同来源段落；再用扫描 PDF 识别并定位到原页。识别文字和原始版面可分开查看，精确框选是另一项能力。', ['product/demo/reader-lab-battery.md；product/demo/一期重点演示.md。']);
}

if (mergeEdition) {
  const slide = page('03  /  技术栈与架构决策', '技术选型服务于端侧优先', '处理文档的能力放在客户端；同步与问答由服务端负责。');
  shape(slide, 76, 246, 1127, 47, ink);
  text(slide, '层级', 94, 249, 184, 40, 16, white, true);
  text(slide, '技术选型', 301, 249, 610, 40, 16, white, true);
  text(slide, '作用', 925, 249, 250, 40, 16, white, true);
  const stacks = [
    ['Windows', 'Kotlin / JVM 21 · Swing · jpackage', '原生双击启动'],
    ['Android', 'Kotlin · Android SDK · SAF · WorkManager', '本地导入与持久任务'],
    ['解析与检索', 'PDFBox · Tesseract · SQLite · E5 / ONNX Runtime', '端侧识别与全文、向量索引'],
    ['服务端', 'Java 21 · Spring Boot · PostgreSQL · Flyway', '同步、问答和任务审计'],
    ['通信', 'REST / JSON · SSE · 最终结果轮询', '业务通信和问答流式返回'],
  ];
  stacks.forEach(([label, stack, role], index) => {
    const y = 299 + 57 * index;
    if (index % 2 === 0) shape(slide, 76, y, 1127, 52, pale);
    text(slide, label, 94, y, 190, 52, 16, green, true);
    text(slide, stack, 301, y, 610, 52, 16, ink);
    text(slide, role, 925, y, 271, 52, 15, muted);
  });
  text(slide, '取舍：复用端侧业务规则，按桌面和手机分别适配；服务端一期保留单应用。', 80, 598, 1115, 40, 17, muted);
  cue(slide, '技术选型', 30, 'Windows 用 Kotlin 和 Swing，随包带 Java 运行时；Android 用原生 Kotlin，使用系统文件选择和持久任务。端侧用 PDFBox、Tesseract、SQLite 与 E5 模型。服务端用 Spring Boot 和 PostgreSQL，由 Flyway 管迁移；业务用 REST，回答用 SSE，收不到流时轮询。', ['product/client/windowsApp/build.gradle.kts；product/client/androidApp/build.gradle.kts；product/server/pom.xml；product/README.md。']);
}

if (mergeEdition) {
  const slide = page('04  /  架构视图与构件职责', '构件视图明确数据的位置与职责', '本地保存、索引和定位；受控问答不需要读取整个文库。');
  shape(slide, 76, 261, 670, 330, pale);
  shape(slide, 764, 261, 439, 330, ink);
  text(slide, '客户端  /  按文档版本归属', 106, 278, 620, 61, 25, ink, true);
  text(slide, '服务端  /  单应用边界', 793, 278, 385, 61, 24, white, true);
  lines(slide, ['导入与解析：原文件、文本和识别结果', '端侧检索：全文与向量索引，保留来源', '阅读与批注：按版本定位并核验引用'], 106, 357, 621, 17, muted, 54);
  lines(slide, ['身份与同步', 'AI 问答网关', '持久任务与无内容审计'], 794, 357, 380, 19, mint, 54);
  cue(slide, '架构视图', 26, '本地构件保存原文、识别结果和索引；检索结果带文档版本和位置，避免把旧版证据指到新内容。服务器的三个逻辑单元在同一应用，问答只收经确认的摘录，无权读取本地全文或向量索引。', ['docs/架构设计/；docs/构件设计/阶段成果-V1.0/45-智能阅读器构件设计说明书-V1.0.md；product/README.md。']);
}

if (mergeEdition) {
  const slide = page('05  /  数据设计与实现例证', '扫描识别结果和原页可以独立核对', '本机存文档与索引，服务端只存最少的结构化状态。');
  text(slide, '数据边界', 77, 265, 535, 59, 27, green, true);
  lines(slide, ['SQLite：版本、段落锚点、索引和批注。', 'PostgreSQL：账号、同步、任务和审计。', '文件本体与本地索引不进入同步载荷。'], 78, 343, 559, 17, muted, 46);
  shape(slide, 636, 270, 1, 246, rule);
  text(slide, '实现与验证', 673, 265, 532, 59, 27, green, true);
  lines(slide, ['已实走跨文档语义检索与扫描页回查。', '既有 Windows 基线：120 通过，5 跳过。', '真实模型调用和原页精确框选另验。'], 674, 343, 529, 17, muted, 46);
  shape(slide, 77, 539, 1125, 61, mint);
  text(slide, '现场例证：语义检索定位来源；扫描件文字核对原始 PDF。', 101, 545, 1080, 49, 18, ink, true);
  cue(slide, '数据与实现', 39, '数据设计体现在哪里？本机 SQLite 保存文档版本、段落位置和阅读数据，服务端 PostgreSQL 保存账号、同步和任务审计状态。现场用本地检索定位到扫描 PDF 的页，再切到原件核对。已有 Windows 基线 120 项通过、5 项跳过。这个数字不代表真实供应商、账户公网部署或扫描原页精确框选已验收。', ['docs/开发追踪/02-一期演示验收记录.md；product/server/src/main/resources/db/migration；c73c2a9 后 Windows 基线：125 项，0 失败，5 跳过。']);
}

if (!mergeEdition) {
{
  const slide = page('02  /  架构设计', '原文和索引留在设备上', '问答需要生成时，服务端只接收用户确认的少量证据。');
  shape(slide, 76, 263, 657, 331, pale);
  shape(slide, 759, 263, 445, 331, ink);
  text(slide, '客户端', 109, 284, 570, 66, 29, ink, true);
  text(slide, '服务端', 791, 284, 370, 66, 29, white, true);
  lines(slide, ['保存原文并完成解析、扫描识别', '建立全文和语义索引，在本地筛证', '回到原文并核验引用'], 110, 363, 570, 20, muted, 53);
  lines(slide, ['身份与同步', '问答网关', '持久任务与无内容审计'], 792, 363, 390, 20, mint, 53);
  cue(slide, '架构', 28, '这个用例决定了端侧优先。扫描识别、索引、检索都在客户端完成，没网仍能阅读。服务端承担身份同步、问答网关和持久任务，三者是逻辑边界，不分别部署成微服务。确认后才发送少量证据，结果的引用仍由本机核验。', ['docs/架构设计/；product/README.md；docs/开发追踪/01-产品开发决策记录.md。']);
}

{
  const slide = page('03  /  构件设计', '一条证据可追溯到文档版本和位置', '接口保留来源、版本和位置；旧版本的引用不会静默定位到新正文。');
  const cols = [
    ['导入与索引', ['解析源文件', '建立版本化索引']],
    ['端侧检索', ['排序相关段落', '保留来源与位置']],
    ['阅读与核验', ['原文定位与批注', '检查引用版本']],
  ];
  cols.forEach(([head, desc], idx) => {
    const x = 78 + 383 * idx;
    shape(slide, x, 277, 352, 3, idx === 1 ? green : rule);
    text(slide, `0${idx + 1}`, x, 306, 320, 39, 18, green, true);
    text(slide, head, x, 358, 352, 56, 26, ink, true);
    lines(slide, desc, x, 435, 350, 20, muted, 47);
  });
  cue(slide, '构件', 24, '构件设计把责任落到接口。导入构件记录版本，检索构件只返回有来源的位置，阅读构件负责展示与批注。引用回来时按同一版本校验；解析失败或版本过期会明确提示，而不是把用户带到一个看似正确的位置。', ['docs/构件设计/阶段成果-V1.0/45-智能阅读器构件设计说明书-V1.0.md；构件接口责任与数据边界矩阵。']);
}

{
  const slide = page('04  /  实现亮点', '同一个问题，可以跨两份资料查证', '现场先看跨文档语义检索，再用扫描件展示识别与原页核对。');
  shape(slide, 76, 268, 1127, 80, ink);
  text(slide, '怎样让传感节点更久不用换电池？', 106, 276, 1050, 63, 24, white, true);
  text(slide, '跨文档语义检索', 79, 384, 540, 63, 27, green, true);
  lines(slide, ['输入自然语言，比较两份合成资料。', '按结果导航，回到对应来源段落。'], 79, 458, 545, 18, muted, 45);
  shape(slide, 636, 385, 1, 170, rule);
  text(slide, '扫描原页与识别文字', 674, 384, 530, 63, 27, green, true);
  lines(slide, ['搜索识别结果并跳转至对应页。', '切换到原页，核对原始版面。'], 674, 458, 530, 18, muted, 45);
  cue(slide, '实现', 31, '现场用两份合成记录提问：怎样让传感节点更久不用换电池？端侧语义索引会找出相关段落，可以切换结果看不同来源。随后打开扫描 PDF，搜索 OCR 识别出的词，再切换到原页检查版面。最后看问答的证据授权和引用入口。', ['product/demo/reader-lab-battery.md；product/demo/reader-lab-thermal.md；product/demo/一期重点演示.md。']);
}

{
  const slide = page('05  /  验证与边界', '已验证本地阅读链路，真实问答单列验收', '验证命令、追踪矩阵和现场操作对应，测试通过不等于所有场景已覆盖。');
  text(slide, '120', 77, 252, 366, 145, 86, green, true);
  text(slide, '项 Windows 测试通过', 83, 403, 470, 57, 24, ink, true);
  text(slide, '另有 5 项跳过，0 项失败。', 83, 464, 460, 51, 18, muted);
  shape(slide, 585, 276, 1, 273, rule);
  text(slide, '另行验证', 630, 285, 540, 54, 25, ink, true);
  lines(slide, ['真实供应方的问答联通与计费', 'OCR 文字和扫描原页的精确坐标对齐'], 630, 380, 570, 18, muted, 54);
  cue(slide, '验证', 25, '已交付的 Windows 版本 120 项通过，另有 5 项跳过，便携包也完成了启动检查。这里把已验证能力和目标拆开：本地检索和扫描页回查已有证据，真实供应商联通和扫描原页的精确框选另行验证。', ['Git c73c2a9 之后的 Windows 全量测试记录：125 项，5 跳过，0 失败；docs/开发追踪/02-一期演示验收记录.md。']);
}

{
  const slide = page('06  /  两组独立实现', '用同一阅读任务比较两组的实现', '比较导入入口、检索结果和原文定位；各组以自己的实机或视频为准。');
  shape(slide, 76, 273, 715, 300, ink);
  shape(slide, 814, 273, 389, 300, pale);
  text(slide, '第 1 组', 106, 292, 640, 67, 30, white, true);
  text(slide, '智能阅读器', 107, 373, 630, 55, 23, mint, true);
  lines(slide, ['Windows Kotlin / Swing 现场演示', '重点观察检索结果能否回到来源原文'], 107, 446, 640, 17, mint, 42);
  text(slide, '第 2 组', 841, 300, 324, 54, 23, ink, true);
  text(slide, '智能笔记助手', 841, 371, 333, 49, 21, ink, true);
  lines(slide, ['独立 Flutter 客户端', '效果以其独立演示为准'], 841, 448, 330, 16, muted, 42);
  cue(slide, '对比', 16, '两组分别独立开发。我们主要展示第 1 组的 Windows 阅读流程；第 2 组独立采用 Flutter 客户端。对比时用相同任务观察结果，二组效果以它自己的演示为准。', ['第 2 组沟通包：06.源代码/ 与 07.演示视频和照片/；二组材料仅用于展示，无代码或视觉样式复用。']);
}
}

{
  const slide = page(mergeEdition ? '06  /  AI 使用说明' : '07  /  AI 使用说明', 'AI 辅助开发，引用由应用核验', '区分项目开发中的 AI 辅助与产品中面向读者的问答。');
  text(slide, '开发中的 AI', 78, 271, 510, 62, 29, ink, true);
  lines(slide, ['协助编写、排查代码和整理汇报。', '以仓库差异、测试和实机记录为准。'], 79, 358, 540, 19, muted, 52);
  text(slide, '产品中的 AI', 650, 271, 549, 62, 29, ink, true);
  lines(slide, ['本地选证，用户同意后才提交。', '客户端核验引用；真实供应方另验。'], 651, 358, 551, 19, muted, 52);
  shape(slide, 77, 517, 1127, 69, mint);
  text(slide, '接下来：跨文档检索与扫描 PDF 现场演示', 103, 528, 1060, 48, 20, ink, true);
  cue(slide, 'AI 使用说明', 19, '最后说明 AI 的两种用途。开发中它辅助代码、排查和材料整理，结论以测试和实机为准。产品里则先在本机选证据，由用户确认后发送，回来的引用还要在本机校验。下面看现场操作。', ['本次开发和材料过程；docs/开发追踪/01-产品开发决策记录.md（RD-04、RD-06、RD-12）。']);
}

if (notes.reduce((total, note) => total + note.seconds, 0) !== 180) throw new Error('Speaker timing is not 180 seconds');
const pptx = await PresentationFile.exportPptx(deck);
await pptx.save(path.join(out, mergeEdition ? '智能阅读器-第1组答辩-可拼接.pptx' : '智能阅读器-第1组答辩-新版.pptx'));
const script = ['# 智能阅读器 · 第 1 组 3 分钟讲稿', '',
  mergeEdition ? '本稿只含第 1 组内容，按参考稿的章节顺序组织，可由汇报人自行插入二组页。全程 180 秒，现场演示另计 3–5 分钟，问答交流 2–4 分钟。' : '只讲第 1 组主线；第 7 页用相同任务简短对比。全程 180 秒，现场演示另计 3–5 分钟。', '',
  ...notes.flatMap((note, index) => [`## ${index + 1}. ${note.title}｜${note.seconds} 秒`, '', note.spoken, '']),
  '现场提问重点：端侧为何保留原文与索引；如何防止引用跨版本误定位；识别出文字为什么不等于原页能精确框选。', ''].join('\n');
await fs.writeFile(path.join(out, mergeEdition ? '智能阅读器-第1组答辩-可拼接讲稿.md' : '智能阅读器-第1组答辩-3分钟讲稿.md'), script, 'utf8');
const preview = await deck.export({ format: 'png', montage: true, scale: 0.7 });
await fs.writeFile(path.join(out, 'montage.png'), new Uint8Array(await preview.arrayBuffer()));
