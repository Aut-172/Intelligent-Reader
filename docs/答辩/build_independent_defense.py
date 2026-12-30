from pathlib import Path

from pptx import Presentation
from pptx.dml.color import RGBColor
from pptx.enum.shapes import MSO_SHAPE
from pptx.enum.text import MSO_ANCHOR, PP_ALIGN
from pptx.util import Inches, Pt


OUT = Path(__file__).with_name("智能阅读器-独立答辩-3分钟.pptx")
FONT = "Microsoft YaHei"
NAVY = RGBColor(17, 32, 54)
BLUE = RGBColor(32, 88, 126)
TEAL = RGBColor(22, 150, 149)
PALE = RGBColor(238, 246, 248)
WHITE = RGBColor(255, 255, 255)
MUTED = RGBColor(84, 103, 119)
AMBER = RGBColor(174, 105, 29)
deck = Presentation()
deck.slide_width, deck.slide_height = Inches(13.333), Inches(7.5)


def box(slide, x, y, width, height, color, rounded=False):
    shape = slide.shapes.add_shape(
        MSO_SHAPE.ROUNDED_RECTANGLE if rounded else MSO_SHAPE.RECTANGLE,
        Inches(x), Inches(y), Inches(width), Inches(height),
    )
    shape.fill.solid()
    shape.fill.fore_color.rgb = color
    shape.line.fill.background()


def label(slide, value, x, y, width, height, size, color=NAVY, bold=False,
          align=PP_ALIGN.LEFT):
    frame = slide.shapes.add_textbox(
        Inches(x), Inches(y), Inches(width), Inches(height)
    ).text_frame
    frame.clear()
    frame.word_wrap = True
    frame.margin_left = frame.margin_right = Inches(.04)
    frame.margin_top = frame.margin_bottom = Inches(.02)
    frame.vertical_anchor = MSO_ANCHOR.MIDDLE
    for index, line in enumerate(value.split("\n")):
        paragraph = frame.paragraphs[0] if index == 0 else frame.add_paragraph()
        paragraph.text = line
        paragraph.alignment = align
        paragraph.space_after = Pt(4)
        for run in paragraph.runs:
            run.font.name = FONT
            run.font.size = Pt(size)
            run.font.bold = bold
            run.font.color.rgb = color


def page(title, section, number, source, cue):
    slide = deck.slides.add_slide(deck.slide_layouts[6])
    box(slide, 0, 0, 13.333, 7.5, WHITE)
    box(slide, 0, 0, .16, 7.5, TEAL)
    label(slide, section, .5, .30, 11.8, .35, 11, TEAL, True)
    label(slide, title, .5, .75, 12.1, .65, 28, NAVY, True)
    box(slide, .5, 6.92, 12.3, .02, PALE)
    label(slide, source, .5, 7.0, 11.3, .30, 9, MUTED)
    label(slide, f"{number:02d} / 08", 11.85, 7.0, .95, .30, 10, BLUE, True,
          PP_ALIGN.RIGHT)
    slide.notes_slide.notes_text_frame.text = f"讲述提示\n{cue}\n\n依据\n{source}"
    return slide


def card(slide, x, width, heading, body, color=TEAL, size=18, height=4.65):
    box(slide, x, 1.72, width, height, PALE, True)
    box(slide, x, 1.72, .07, height, color)
    label(slide, heading, x + .23, 1.88, width - .46, .45, 19, color, True)
    label(slide, body, x + .23, 2.41, width - .48, height - .83, size)


slide = deck.slides.add_slide(deck.slide_layouts[6])
box(slide, 0, 0, 13.333, 7.5, NAVY)
box(slide, .7, .7, .1, 6.05, TEAL)
label(slide, "软件系统分析与设计 · 独立答辩", 1.1, 1.05, 10.9, .48, 18,
      RGBColor(157, 224, 220))
label(slide, "智能阅读器", 1.1, 2.05, 10.8, .85, 43, WHITE, True)
label(slide, "需求 → 架构 → 构件 → 实现 → 验证", 1.1, 3.12, 10.9, .7, 25, WHITE)
label(slide, "1 组独立实现 · 3 分钟陈述", 1.1, 5.8, 10.8, .5, 17,
      RGBColor(157, 224, 220))
slide.notes_slide.notes_text_frame.text = (
    "讲述提示\n只汇报 1 组独立开发。第七页与 2 组并排，仅展示技术路径，"
    "不合并成果。\n\n依据\n1 组 product/README.md；2 组沟通包 ZIP。"
)

slide = page("需求：把‘能读’变成‘可回到证据’", "01 / NEED", 2,
    "依据：需求模型 V0.1；product/README.md；构件增补 49",
    "多格式导入、原文回跳、笔记续读构成用户链路。旧版命中不能冒充当前证据；识别失败不伪造结果。")
card(slide, .55, 3.86, "输入与阅读", "本机导入 TXT / Markdown / PDF\n阅读、续读、按段笔记")
card(slide, 4.72, 3.86, "检索与定位", "当前版本全文检索\n结果回到原文段落\n旧锚点标记失效")
card(slide, 8.89, 3.86, "边界与质量", "原文、索引优先留在设备\n外发须有授权边界\n失败不伪造识别结果")

slide = page("架构：端侧持有内容，服务端受控协作", "02 / ARCHITECTURE", 3,
    "依据：架构说明书 36 V1.1；product/README.md",
    "Windows 与 Android 负责导入、索引和阅读；Spring Boot 负责身份同步、AI 与无内容审计。同步与外发有独立授权边界。")
card(slide, .58, 5.72, "客户端 / 本地信任域",
     "Windows Kotlin / Swing + Android\n原文快照 · SQLite · 索引 · 阅读状态\n解析、检索、笔记优先离线", size=17)
card(slide, 7.03, 5.72, "服务端 / 授权协作域",
     "Spring Boot 单应用逻辑单元\n身份同步 · AI 任务 · 无内容审计\nREST/JSON、SSE 与结果轮询", BLUE, 17)
box(slide, 6.40, 2.75, .48, .10, TEAL)
label(slide, "仅授权数据 / 显式同步", 4.78, 5.55, 3.8, .45, 15, AMBER, True,
      PP_ALIGN.CENTER)

slide = page("构件：责任、数据与失败路径对应", "03 / COMPONENTS", 4,
    "依据：构件增补 49；架构证据索引 34A",
    "文档构件做版本化索引；阅读构件维护锚点和笔记；协作构件维护队列与引用核验。构件图不是全量功能已验收的证明。")
card(slide, .55, 3.86, "文档构件", "导入 → 解析 → 版本化索引\n失败保留降级状态\n旧版本不参与现行检索", size=17)
card(slide, 4.72, 3.86, "阅读构件", "阅读位置与按段笔记\n引用绑定文档版本\n导出由用户显式触发", size=17)
card(slide, 8.89, 3.86, "协作构件", "同步队列 / 游标 / 幂等\n问答与引用核验\n停用时保留本机资料", size=17)

slide = page("实现：从代码入口回到用户动作", "04 / IMPLEMENTATION", 5,
    "依据：product/README.md；product/demo/README.md；构件增补 49",
    "Windows 便携演示走导入、检索回跳、续读笔记与导出。Android 和服务端说明代码落点，不说成今天全链路联调已通过。")
card(slide, .57, 5.80, "Windows 演示主线",
     "便携启动 → 导入本地资料\n检索 → 跳回原文段落\n保存续读 / 笔记 → Markdown 导出", size=18)
card(slide, 6.94, 5.80, "双端与服务增量",
     "Android SAF 导入、续读与 PDF 预览\n共享 Kotlin 文本分块\n服务端同步 / AI / 审计逻辑单元", BLUE, 17)
label(slide, "现场可展示什么，就只讲已呈现的动作。", .76, 6.42, 11.8, .31, 13,
      AMBER, True)

slide = page("验证：证据有层级，未验收边界明说", "05 / VERIFICATION", 6,
    "依据：架构证据索引 34A；构件增补 49；非本次重跑记录",
    "本页只引用仓库既有 PV 记录，不等于本机重跑。真实弱网和复杂扫描件仍待验收；扫描原页精准框选暂不保证。")
card(slide, .55, 5.84, "已有仓库证据（非本次重跑）",
     "单元 / 构建 / 模拟器及部分真机记录\nWindows 本地库、检索与同步专项\n服务端合同和数据库专项", size=17)
card(slide, 6.94, 5.84, "仍需现场与后续验收",
     "真实弱网、恢复与双端冲突\n扫描页 OCR 的复杂文档效果\n原页精准框选暂不保证", AMBER, 18)
label(slide, "不宣称本次真实调用、端到端或全量验收通过。", .76, 6.42,
      11.8, .31, 13, AMBER, True)

slide = page("并排对照：两组独立开发，不合并成果", "06 / COMPARISON", 7,
    "依据：1 组 product/README.md；2 组 ZIP 源码与演示视频目录",
    "1 组主讲 Windows 阅读链路；2 组 ZIP 可核对 Flutter 客户端、Spring Boot 服务端与视频。没有替 2 组运行或评价效果，也没有成果转移。")
card(slide, .55, 5.84, "1 组 · 智能阅读器",
     "Windows：Kotlin / Swing 便携演示\nAndroid：原生客户端增量\n服务端：Spring Boot 逻辑单元\n展示重点：阅读与原文回跳", size=17)
card(slide, 6.94, 5.84, "2 组 · 智能笔记助手",
     "客户端：Flutter（ZIP 含 ios/Runner）\n服务端：Spring Boot 独立实现\n效果以 2 组视频 / 实机为准\n不将其成果归入 1 组", BLUE, 17)

slide = page("AI 使用说明与责任边界", "07 / DISCLOSURE", 8,
    "依据：本次制作过程；1 组资料与 2 组沟通包",
    "AI 辅助整理、排版和写讲稿；不替代功能验证。代码归属和结果由原始材料及现场负责。谢谢。")
card(slide, .56, 12.20, "辅助范围 / 人工负责",
     "AI 用于整理既有材料、拟定表达与制作本 PPT / 逐页稿。\n代码归属、功能状态与演示边界以各组材料及现场核验为准。\n未据此宣称真实模型调用、跨组复用或未执行的测试通过。", size=19)

deck.save(OUT)
print(OUT)
