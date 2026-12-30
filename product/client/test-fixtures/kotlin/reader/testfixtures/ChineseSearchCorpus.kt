package reader.testfixtures

internal data class ChineseSearchQuery(val label: String, val needle: String, val expected: Set<Pair<String, Int>>)

internal object ChineseSearchCorpus {
    val documents = mapOf(
        "reader" to listOf("离线检索只访问本地文档。", "跳转原文时应保留引用锚点。", "导出笔记不附带文档全文。"),
        "sync" to listOf("设备撤权后停止同步。", "阅读进度在本机保存；冲突需要确认。", "同步重基不会改变本机笔记。"),
        "glossary" to listOf("全文索引支持中文分词实验。", "UTF-8 文件保留 Café 字符。", "📖 𠀀字用于补充平面用例。"),
        "pdf" to listOf("PDF 页面预览在设备端完成。", "扫描件需要文字识别。", "引用锚点必须绑定文档版本。"),
        "distractor" to listOf("离线备份与全文索引是不同能力。", "不把公开说明当成操作授权。", "阅读记录不能替代原文。")
    )

    val queries = listOf(
        ChineseSearchQuery("跨文档同词", "引用锚点", setOf("reader" to 1, "pdf" to 2)),
        ChineseSearchQuery("索引重复命中", "全文索引", setOf("glossary" to 0, "distractor" to 0)),
        ChineseSearchQuery("有干扰词的精确短语", "离线检索", setOf("reader" to 0)),
        ChineseSearchQuery("段中位置", "冲突需要确认", setOf("sync" to 1)),
        ChineseSearchQuery("混合拉丁与中文", "PDF 页面预览", setOf("pdf" to 0)),
        ChineseSearchQuery("带重音的词", "Café", setOf("glossary" to 1)),
        ChineseSearchQuery("补充平面与中文", "𠀀字", setOf("glossary" to 2)),
        ChineseSearchQuery("同文档多个段落", "同步", setOf("sync" to 0, "sync" to 2)),
        ChineseSearchQuery("无命中", "知识图谱", emptySet())
    )
}
