package reader.androidapp

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputFilter
import android.text.Spannable
import android.text.SpannableString
import android.text.Selection
import android.text.TextWatcher
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.ViewGroup
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.lifecycle.Observer
import androidx.lifecycle.LiveData
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.util.concurrent.Executors
import reader.core.TextBlock

class MainActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var library: LocalLibrary
    private lateinit var anchors: ReaderAnchorStore
    private var progressLabPanel: ProgressLabPanel? = null
    private lateinit var scheduler: WorkManager
    private lateinit var importWork: LiveData<List<WorkInfo>>
    private lateinit var exportWork: LiveData<List<WorkInfo>>
    private lateinit var importQueue: LinearLayout
    private lateinit var exportQueue: LinearLayout
    private lateinit var readingDraftQueue: LinearLayout
    private val importObserver = Observer<List<WorkInfo>> { refreshShelf() }
    private val exportObserver = Observer<List<WorkInfo>> { refreshShelf() }
    private lateinit var status: TextView
    private lateinit var shelf: LinearLayout
    private lateinit var shelfFilter: EditText
    private var shelfDocuments: List<LocalDocument> = emptyList()
    private var shelfRefreshGeneration = 0
    private lateinit var title: TextView
    private lateinit var pages: LinearLayout
    private lateinit var pageLabel: TextView
    private lateinit var selection: TextView
    private lateinit var contentScroll: ScrollView
    private lateinit var shelfSection: LinearLayout
    private lateinit var readingSection: LinearLayout
    private lateinit var searchSection: LinearLayout
    private lateinit var toolsSection: LinearLayout
    private lateinit var shelfTab: Button
    private lateinit var readingTab: Button
    private lateinit var searchTab: Button
    private lateinit var noteList: LinearLayout
    private lateinit var noteIndex: LinearLayout
    private lateinit var outline: LinearLayout
    private lateinit var hits: LinearLayout
    private lateinit var query: EditText
    private lateinit var searchScope: Button
    private var searchLibrary = false
    private var searchGeneration = 0
    private lateinit var noteInput: EditText
    private var current: LocalDocument? = null
    private var blocks: List<TextBlock> = emptyList()
    private var notes: List<LocalNote> = emptyList()
    private var selectedNotes: List<EditableNote> = emptyList()
    private var selectedOrdinal: Int? = null
    private var selectedReaderText: String = ""
    private var noteGeneration = 0
    private var noteIndexGeneration = 0
    private var outlineGeneration = 0
    private var openGeneration = 0
    private var openingDocument = false
    private var page = 0
    private var pendingExportTaskId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingExportTaskId = savedInstanceState?.getString(EXPORT_TASK_ID)
        library = LocalLibrary(applicationContext)
        anchors = ReaderAnchorStore(applicationContext)
        scheduler = WorkManager.getInstance(applicationContext)
        importWork = scheduler.getWorkInfosByTagLiveData(IMPORT_WORK_TAG)
        exportWork = scheduler.getWorkInfosByTagLiveData(EXPORT_WORK_TAG)
        window.statusBarColor = getColor(R.color.paper)
        window.navigationBarColor = getColor(R.color.surface)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(28))
        }
        content.addView(heading("智能阅读器"))
        status = label("内容仅保存在本机。选择文件开始阅读。")
        content.addView(status)

        shelfSection = column(content)
        shelfSection.addView(heading("我的书架"))
        shelfSection.addView(button("导入 TXT / Markdown") { pickFile() })
        shelfSection.addView(button("本地 PDF（预览或显式导入）") {
            startActivity(Intent(this, PdfPreviewActivity::class.java))
        })
        shelfSection.addView(sectionTitle("文档库 · 接着读"))
        shelfFilter = EditText(this).apply {
            hint = "按标题筛选本地 TXT / Markdown"
            setSingleLine(true)
            filters = arrayOf(InputFilter.LengthFilter(160))
            setText(savedInstanceState?.getString(SHELF_FILTER).orEmpty())
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(value: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(value: CharSequence?, start: Int, before: Int, count: Int) {
                    renderShelf()
                }
                override fun afterTextChanged(value: Editable?) = Unit
            })
        }
        styleInput(shelfFilter)
        shelfSection.addView(shelfFilter)
        shelf = column(shelfSection)
        shelfSection.addView(button("本机任务与进度 · 展开 / 收起") {
            toolsSection.visibility = if (toolsSection.visibility == View.GONE) View.VISIBLE else View.GONE
        })
        toolsSection = column(shelfSection).apply { visibility = View.GONE }
        toolsSection.addView(sectionTitle("本地导入任务"))
        importQueue = column(toolsSection)
        toolsSection.addView(sectionTitle("笔记导出任务"))
        exportQueue = column(toolsSection)
        toolsSection.addView(sectionTitle("阅读进度本机草稿（未绑定，不会联网）"))
        toolsSection.addView(button("查看本机待发草稿") { refreshReadingDrafts() })
        if (BuildConfig.ENABLE_SYNC_LAB) {
            progressLabPanel = ProgressLabPanel(this, ProgressLabCoordinator(applicationContext), {
                val document = current
                val ordinal = selectedOrdinal
                if (openingDocument || document == null || ordinal == null) null else document to ordinal
            }, ::refreshShelf).also { panel -> toolsSection.addView(panel.view()) }
        }
        readingDraftQueue = column(toolsSection)

        readingSection = column(content)
        title = heading("阅读 · 从书架选择文档")
        readingSection.addView(title)
        pageLabel = label("")
        readingSection.addView(pageLabel)
        selection = label("选择段落查看完整内容并添加笔记").apply {
            textSize = 20f
            typeface = Typeface.create("serif", Typeface.NORMAL)
            setTextColor(getColor(R.color.ink))
            setLineSpacing(dp(7).toFloat(), 1.15f)
            setPadding(dp(20), dp(24), dp(20), dp(24))
            background = panelBackground()
            setTextIsSelectable(true)
            customSelectionActionModeCallback = object : ActionMode.Callback {
                override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                    menu.add(Menu.NONE, ANNOTATE_SELECTION, Menu.NONE, "添加批注")
                        .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
                    return true
                }
                override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false
                override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                    if (item.itemId != ANNOTATE_SELECTION) return false
                    val start = Selection.getSelectionStart(selection.text)
                    val end = Selection.getSelectionEnd(selection.text)
                    val excerpt = selectedExcerpt(selectedReaderText, start, end)
                    val document = current
                    val ordinal = selectedOrdinal
                    if (excerpt == null || document == null || ordinal == null || openingDocument) {
                        status.text = "请重新选中正文中的文字"
                    } else {
                        annotateSelection(document, ExcerptAnchor(document.fingerprint, ordinal, start, excerpt))
                    }
                    mode.finish()
                    return true
                }
                override fun onDestroyActionMode(mode: ActionMode) = Unit
            }
        }
        readingSection.addView(selection)
        readingSection.addView(label("长按正文选择原文并添加批注；点选下方卡片继续阅读"))
        readingSection.addView(sectionTitle("继续阅读"))
        val navigation = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        readingSection.addView(navigation)
        navigation.addView(button("上一组") { showPage(page - 1) }, weightedButton())
        navigation.addView(button("下一组") { showPage(page + 1) }, weightedButton())
        pages = column(readingSection)
        readingSection.addView(button("查看当前文档目录（最多 30 个标题）") { showOutline() })
        outline = column(readingSection)
        readingSection.addView(button("将当前位置加入本机待发草稿") { stageSelectedReadingDraft() })
        readingSection.addView(button("查看当前文档笔记（最近 20 条）") { loadNoteIndex() })
        noteIndex = column(readingSection)
        readingSection.addView(sectionTitle("此处的笔记与批注"))
        noteList = column(readingSection)
        noteInput = EditText(this).apply { hint = "写下本地笔记（最多 4000 字）" }
        styleInput(noteInput)
        readingSection.addView(noteInput)
        readingSection.addView(button("保存笔记") { saveNote() })
        readingSection.addView(button("导出当前文档笔记…") { chooseExportDestination() })

        searchSection = column(content)
        searchSection.addView(heading("查找阅读线索"))
        searchSection.addView(label("离线搜索当前文档或本机文档库"))
        query = EditText(this).apply {
            hint = "搜索 TXT / Markdown（最多 100 字）"
            setSingleLine(true)
        }
        styleInput(query)
        searchSection.addView(query)
        searchScope = button("范围：当前文档（点按切换）") {
            searchLibrary = !searchLibrary
            searchGeneration++
            searchScope.text = if (searchLibrary) "范围：文档库（最近 20 篇，点按切换）" else "范围：当前文档（点按切换）"
            hits.removeAllViews()
        }
        searchSection.addView(searchScope)
        searchSection.addView(button("搜索") { search() })
        hits = column(searchSection)

        contentScroll = ScrollView(this).apply { addView(content) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.paper))
            addView(contentScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        val tabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setBackgroundColor(getColor(R.color.surface))
        }
        shelfTab = button("书架") { showSection(shelfSection) }
        readingTab = button("阅读") { showSection(readingSection) }
        searchTab = button("搜索") { showSection(searchSection) }
        tabs.addView(shelfTab, weightedButton())
        tabs.addView(readingTab, weightedButton())
        tabs.addView(searchTab, weightedButton())
        root.addView(tabs)
        setContentView(root)
        showSection(shelfSection)
    }

    override fun onStart() {
        super.onStart()
        importWork.observeForever(importObserver)
        exportWork.observeForever(exportObserver)
        perform({
            library.collectUnreferencedSnapshots()
            library.importTasks().filter { it.error == null }.forEach { scheduler.enqueueImport(it.id) }
            library.exportTasks().filter { it.state == EXPORT_READY }.forEach { scheduler.enqueueExport(it.id) }
        }) {
            refreshShelf()
            refreshReadingDrafts()
        }
    }

    override fun onStop() {
        importWork.removeObserver(importObserver)
        exportWork.removeObserver(exportObserver)
        super.onStop()
    }

    private fun pickFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("text/*", "application/x-markdown", "application/octet-stream"))
        }
        startActivityForResult(intent, PICK_DOCUMENT)
    }

    @Deprecated("Android activity result callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == CREATE_NOTE_EXPORT) {
            finishNoteExport(if (resultCode == RESULT_OK) data?.data else null)
            return
        }
        if (requestCode != PICK_DOCUMENT) return
        if (resultCode != RESULT_OK || data?.data == null) {
            status.text = "未选择文件；文档库未改变"
            return
        }
        val uri = data.data ?: return
        status.text = "正在复制到本机；请稍候…"
        perform({
            val id = library.stageImport(uri)
            runCatching { scheduler.enqueueImport(id) }.isSuccess
        }) { scheduled ->
            status.text = if (scheduled) "副本已保存，解析后显示在文档库"
                else "副本已保存；请重新打开应用恢复后台调度"
            refreshShelf()
        }
    }

    private fun chooseExportDestination() {
        val document = current ?: run { status.text = "请先打开文档"; return }
        if (notes.isEmpty()) { status.text = "当前文档没有可导出的笔记"; return }
        if (pendingExportTaskId != null) return
        status.text = "正在暂存笔记快照…"
        perform({ library.stageExport(document.id) }) { id ->
            refreshShelf()
            launchExportPicker(id)
        }
    }

    private fun launchExportPicker(id: String) {
        if (pendingExportTaskId != null) return
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/markdown"
            putExtra(Intent.EXTRA_TITLE, "reading-notes.md")
        }
        pendingExportTaskId = id
        status.text = "请选择导出位置；若要离线保留，请选择本机目录"
        try {
            startActivityForResult(intent, CREATE_NOTE_EXPORT)
        } catch (_: ActivityNotFoundException) {
            pendingExportTaskId = null
            status.text = "系统文件选择器不可用；快照已保留，可稍后选择位置"
        }
    }

    private fun finishNoteExport(destination: Uri?) {
        val id = pendingExportTaskId
        pendingExportTaskId = null
        if (destination == null || id == null) {
            status.text = "未选择导出位置；快照仍在本机，可稍后选择"
            return
        }
        try {
            contentResolver.takePersistableUriPermission(destination, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (_: SecurityException) {
            status.text = "无法持久保存该位置的写入授权；未写入，目标可能留有空文件。请另选位置"
            refreshShelf()
            return
        }
        status.text = "导出位置已保存，等待后台交付…"
        perform({
            try {
                if (!library.setExportTarget(id, destination)) throw UserFacingFailure("导出任务已改变，未写入目标")
            } catch (failure: Exception) {
                library.releaseUnusedExportGrant(destination)
                throw failure
            }
            runCatching { scheduler.enqueueExport(id) }.isSuccess
        }) { scheduled ->
            status.text = if (scheduled) "笔记快照已排队交付" else "快照和目标已保存；重新打开应用恢复调度"
            refreshShelf()
        }
    }

    private fun refreshShelf() {
        val generation = ++shelfRefreshGeneration
        perform({
            library.exportTasks().filter { it.state == EXPORT_WRITING }.forEach { task ->
                val work = scheduler.getWorkInfosForUniqueWork("$EXPORT_WORK_TAG:${task.id}").get()
                if (work.all { it.state.isFinished }) library.reconcileExport(task.id)
            }
            Triple(library.importTasks(), library.exportTasks(), library.documents())
        }) { (tasks, exports, documents) ->
            if (generation != shelfRefreshGeneration) return@perform
            importQueue.removeAllViews()
            tasks.forEach { task ->
                importQueue.addView(label("${task.title} · ${task.error ?: "等待或正在解析"}"))
                if (task.canRetry) importQueue.addView(button("重试此任务") {
                    perform({ if (library.retryImport(task.id)) scheduler.enqueueImport(task.id, replace = true) }) {
                        refreshShelf()
                    }
                })
                if (task.error != null && !task.canRetry && retryableImportError(task.error)) {
                    importQueue.addView(label(MISSING_IMPORT_SNAPSHOT))
                }
                importQueue.addView(button(if (task.error == null) "取消此任务" else "丢弃此任务") {
                    perform({
                        val discarded = library.discardImport(task.id)
                        if (discarded) scheduler.cancelUniqueWork(importWorkName(task.id))
                        discarded
                    }) { discarded ->
                        status.text = if (discarded) "已丢弃导入任务" else "任务已结束；文档库未改动"
                        refreshShelf()
                    }
                })
            }
            exportQueue.removeAllViews()
            exports.forEach { task ->
                val description = when (task.state) {
                    EXPORT_AWAITING -> "等待选择位置（快照已保留）"
                    EXPORT_READY -> "等待后台交付"
                    EXPORT_WRITING -> "交付中或结果未知；不会自动重试"
                    EXPORT_DELIVERED -> "已交付"
                    else -> "结果未知，目标可能不完整；请检查目标文件，不会自动重试"
                }
                exportQueue.addView(label("${task.count} 条笔记 · $description"))
                if (task.state == EXPORT_AWAITING) exportQueue.addView(button("为此快照选择位置") {
                    launchExportPicker(task.id)
                })
                if (task.state == EXPORT_AWAITING || task.state == EXPORT_DELIVERED || task.state == EXPORT_UNCERTAIN) {
                    exportQueue.addView(button("丢弃此导出任务") {
                        perform({ library.discardExport(task.id) }) { discarded ->
                            status.text = if (discarded) "已丢弃导出快照" else "正在交付，暂不可丢弃"
                            refreshShelf()
                        }
                    })
                }
            }
            shelfDocuments = documents
            renderShelf()
            if (tasks.any { it.error != null } || exports.any { it.state == EXPORT_UNCERTAIN }) {
                toolsSection.visibility = View.VISIBLE
            }
        }
    }

    private fun renderShelf() {
        shelf.removeAllViews()
        val visible = filterShelfTitles(shelfDocuments, shelfFilter.text.toString())
        if (shelfDocuments.isEmpty()) shelf.addView(label("暂无文档"))
        else if (visible.isEmpty()) shelf.addView(label("没有匹配标题"))
        visible.forEach { document ->
            shelf.addView(button(document.title) { open(document) }.apply {
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                contentDescription = "打开 ${document.title}"
            })
        }
    }

    private fun open(document: LocalDocument, target: SearchHit? = null) {
        val generation = ++searchGeneration
        val openRequest = ++openGeneration
        outlineGeneration++
        openingDocument = true
        outline.removeAllViews()
        noteGeneration++
        noteIndexGeneration++
        noteIndex.removeAllViews()
        status.text = "正在打开 ${document.title}…"
        perform({ Triple(library.blocks(document), library.notes(document), library.readingPosition(document)) }, {
            if (openRequest == openGeneration) openingDocument = false
        }) { result ->
            if (openRequest == openGeneration) openingDocument = false
            if (generation != searchGeneration) return@perform
            current = document
            blocks = result.first
            notes = result.second
            selectedNotes = emptyList()
            selectedOrdinal = null
            title.text = document.title
            selection.text = "选择文章内容，长按文字添加批注"
            noteList.removeAllViews()
            hits.removeAllViews()
            query.text.clear()
            val position = restoreBlockIndex(blocks, target?.ordinal ?: result.third)
            showPage((position ?: 0) / PAGE_SIZE)
            if (position != null) {
                if (target != null) read(blocks[position], target) else select(blocks[position])
            } else blocks.firstOrNull()?.let { select(it) }
            showSection(readingSection)
            status.text = "已打开 · 内容仅保存在本机"
        }
    }

    private fun showPage(index: Int) {
        if (blocks.isEmpty()) {
            pages.removeAllViews()
            pageLabel.text = ""
            return
        }
        page = index.coerceIn(0, (blocks.size - 1) / PAGE_SIZE)
        pageLabel.text = "第 ${page + 1} / ${(blocks.size - 1) / PAGE_SIZE + 1} 组"
        pages.removeAllViews()
        blocks.subList(page * PAGE_SIZE, minOf((page + 1) * PAGE_SIZE, blocks.size)).forEach { block ->
            val preview = renderReaderText(block.text, current?.markdown == true).body.replace('\n', ' ').trim().take(180)
            pages.addView(label(preview.ifBlank { block.heading ?: "继续阅读" }).apply {
                textSize = 16f
                setTextColor(getColor(R.color.ink))
                setPadding(dp(16), dp(14), dp(16), dp(14))
                background = panelBackground()
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    setMargins(0, dp(5), 0, dp(5))
                }
                isClickable = true
                isFocusable = true
                contentDescription = "阅读：$preview"
                setOnClickListener {
                read(block)
                scrollToSelection()
                }
            })
        }
    }

    private fun showOutline() {
        if (openingDocument) { status.text = "正在打开文档，请稍候"; return }
        val document = current ?: run { status.text = "请先打开文档"; return }
        val generation = ++outlineGeneration
        val entries = markdownOutline(blocks, document.markdown)
        outline.removeAllViews()
        if (entries.isEmpty()) {
            outline.addView(label("当前文档没有可定位的 Markdown 标题"))
            return
        }
        entries.take(OUTLINE_LIMIT).forEach { entry ->
            outline.addView(button(entry.heading?.take(80) ?: "继续阅读") {
                if (generation != outlineGeneration || current != document || openingDocument) {
                    status.text = "文档已变化，请重新查看目录"
                    return@button
                }
                val index = restoreBlockIndex(blocks, entry.ordinal)
                if (index == null || blocks[index] != entry ||
                    !markdownOutline(blocks, document.markdown).contains(entry)) {
                    status.text = "目录或段落已变化，请重新查看目录"
                    outline.removeAllViews()
                    return@button
                }
                showPage(index / PAGE_SIZE)
                read(blocks[index])
                scrollToSelection()
                status.text = "已定位到标题"
            })
        }
        if (entries.size > OUTLINE_LIMIT) outline.addView(label("仅显示前 $OUTLINE_LIMIT 个标题"))
    }

    private fun read(block: TextBlock, hit: SearchHit? = null, anchor: ExcerptAnchor? = null) {
        val document = current ?: return
        select(block, hit, anchor)
        perform({ library.saveReadingPosition(document, block.ordinal) }) { }
    }

    private fun stageSelectedReadingDraft() {
        if (openingDocument) { status.text = "正在打开文档，请稍候"; return }
        val document = current ?: run { status.text = "请先打开 TXT / Markdown 文档"; return }
        val ordinal = selectedOrdinal ?: run { status.text = "请先选择正文"; return }
        status.text = "正在保存本机草稿…"
        perform({ library.stageReadingDraft(document, ordinal) }) {
            status.text = "已保存本机待绑定草稿；未联网、未发送"
            refreshReadingDrafts()
        }
    }

    private fun refreshReadingDrafts() {
        perform({ library.readingDrafts() }) { drafts ->
            readingDraftQueue.removeAllViews()
            if (drafts.isEmpty()) readingDraftQueue.addView(label("暂无本机草稿"))
            drafts.forEach { draft ->
                readingDraftQueue.addView(label("${draft.title} · 待绑定（仅本机）"))
                readingDraftQueue.addView(button("取消此草稿") {
                    perform({ library.cancelReadingDraft(draft.id) }) { cancelled ->
                        status.text = if (cancelled) "已取消本机草稿" else "草稿已不存在"
                        refreshReadingDrafts()
                    }
                })
            }
        }
    }

    private fun loadNoteIndex() {
        val document = current ?: run { status.text = "请先打开文档"; return }
        val generation = ++noteIndexGeneration
        noteIndex.removeAllViews()
        noteIndex.addView(label("正在读取本机笔记…"))
        perform({ library.recentNotes(document) }, {
            if (generation == noteIndexGeneration) noteIndex.removeAllViews()
        }) { entries ->
            if (generation != noteIndexGeneration || current != document) return@perform
            noteIndex.removeAllViews()
            val valid = entries.filter { restoreBlockIndex(blocks, it.ordinal) != null }
            if (valid.isEmpty()) noteIndex.addView(label("当前文档没有可定位的笔记"))
            valid.forEach { entry ->
                val preview = entry.body.replace(Regex("\\s+"), " ").take(80)
                val quote = anchors.get(entry.id)?.takeIf { anchor ->
                    val block = blocks.firstOrNull { it.ordinal == entry.ordinal }
                    block != null && anchor.range(document.fingerprint, entry.ordinal,
                        renderReaderText(block.text, document.markdown).body) != null
                }?.excerpt?.replace(Regex("\\s+"), " ")?.take(60)
                noteIndex.addView(button("${quote?.let { "“$it” · " } ?: ""}$preview") {
                    openNoteEntry(document, entry)
                })
            }
            if (valid.size != entries.size) noteIndex.addView(label("已跳过 ${entries.size - valid.size} 条无法定位的笔记"))
            status.text = "本机笔记：显示 ${valid.size} 条（最多 20 条）"
        }
    }

    private fun openNoteEntry(document: LocalDocument, entry: EditableNote) {
        if (current != document) { status.text = "文档已切换，请重新查看笔记"; return }
        val generation = ++noteIndexGeneration
        perform({ library.currentNote(document, entry.id) }) { latest ->
            if (generation != noteIndexGeneration || current != document) return@perform
            val index = restoreBlockIndex(blocks, entry.ordinal)
            if (latest != entry || index == null) {
                status.text = "笔记或段落已变化，请重新查看笔记"
                noteIndex.removeAllViews()
                return@perform
            }
            showPage(index / PAGE_SIZE)
            read(blocks[index], anchor = anchors.get(entry.id))
            scrollToSelection()
            status.text = "已定位到笔记"
        }
    }

    private fun invalidateNoteIndex() {
        noteIndexGeneration++
        noteIndex.removeAllViews()
    }

    private fun select(block: TextBlock, hit: SearchHit? = null, anchor: ExcerptAnchor? = null) {
        selectedOrdinal = block.ordinal
        val preview = textSelectionPreview(block.text, hit, DISPLAY_LIMIT)
        val rendered = renderReaderText(preview.body, current?.markdown == true)
        selectedReaderText = rendered.body
        selection.text = SpannableString(rendered.body).apply {
            rendered.spans.forEach { span ->
                if (span.start == span.end) return@forEach
                val style = when (span.style) {
                    ReaderStyle.HEADING, ReaderStyle.BOLD -> StyleSpan(Typeface.BOLD)
                    ReaderStyle.ITALIC, ReaderStyle.QUOTE -> StyleSpan(Typeface.ITALIC)
                    ReaderStyle.CODE -> TypefaceSpan("monospace")
                    ReaderStyle.STRIKE -> StrikethroughSpan()
                    ReaderStyle.LINK -> ForegroundColorSpan(getColor(R.color.accent))
                    ReaderStyle.LIST -> RelativeSizeSpan(1.02f)
                }
                setSpan(style, span.start, span.end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                if (span.style == ReaderStyle.HEADING) {
                    setSpan(RelativeSizeSpan(1.2f), span.start, span.end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            if (preview.highlightStart != null && preview.highlightEnd != null) {
                rendered.sourceRange(preview.highlightStart, preview.highlightEnd)?.let { range ->
                    setSpan(BackgroundColorSpan(getColor(R.color.highlight)), range.first,
                        range.last + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            anchor?.range(current?.fingerprint.orEmpty(), block.ordinal, rendered.body)?.let { range ->
                setSpan(BackgroundColorSpan(getColor(R.color.highlight)), range.first,
                    range.last + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        noteList.removeAllViews()
        noteList.addView(label("正在读取此段落的笔记…"))
        val document = current ?: return
        val ordinal = block.ordinal
        loadSelectedNotes(document, ordinal)
    }

    private fun loadSelectedNotes(document: LocalDocument, ordinal: Int) {
        val generation = ++noteGeneration
        perform({ library.editableNotes(document, ordinal) }) { loaded ->
            if (generation != noteGeneration || current?.id != document.id || selectedOrdinal != ordinal) return@perform
            selectedNotes = loaded
            renderSelectedNotes()
        }
    }

    private fun renderSelectedNotes(editing: EditableNote? = null) {
        noteList.removeAllViews()
        if (selectedNotes.isEmpty()) noteList.addView(label("此处暂无笔记"))
        selectedNotes.forEach { note ->
            val document = current
            val block = blocks.firstOrNull { it.ordinal == note.ordinal }
            val anchor = anchors.get(note.id)
            if (document != null && block != null && anchor?.range(document.fingerprint, note.ordinal,
                    renderReaderText(block.text, document.markdown).body) != null) {
                noteList.addView(label("“${anchor.excerpt}”").apply {
                    setTextColor(getColor(R.color.accent))
                    setPadding(dp(14), dp(10), dp(14), dp(10))
                    background = panelBackground(getColor(R.color.highlight))
                })
            }
            noteList.addView(label("• ${note.body}"))
            if (editing?.id == note.id) {
                val input = EditText(this).apply { setText(note.body); hint = "修改本地笔记（最多 4000 字）" }
                noteList.addView(input)
                val save = button("保存修改") { }
                save.setOnClickListener { saveEditedNote(note, input, save) }
                noteList.addView(save)
                noteList.addView(button("取消修改") {
                    val document = current ?: return@button
                    val ordinal = selectedOrdinal ?: return@button
                    loadSelectedNotes(document, ordinal)
                })
            } else {
                noteList.addView(button("编辑笔记") {
                    noteGeneration++
                    renderSelectedNotes(note)
                })
                val delete = button("删除笔记") { }
                delete.setOnClickListener { confirmDeleteNote(note, delete) }
                noteList.addView(delete)
            }
        }
    }

    private fun confirmDeleteNote(note: EditableNote, delete: Button) {
        val document = current ?: return
        if (selectedOrdinal != note.ordinal) return
        val generation = noteGeneration
        AlertDialog.Builder(this)
            .setTitle("删除本地笔记？")
            .setMessage("${note.body.replace(Regex("\\s+"), " ").take(80)}\n\n" +
                "确认删除这条本地笔记？删除后无法撤销；已有导出快照不受影响。")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除笔记") { _, _ ->
                if (current != document || selectedOrdinal != note.ordinal || generation != noteGeneration) {
                    status.text = "文档或段落已变化，请重新选择笔记"
                    return@setPositiveButton
                }
                delete.isEnabled = false
                status.text = "正在删除笔记…"
                perform({
                    if (library.deleteNote(document, note)) {
                        Triple(true, library.notes(document), library.editableNotes(document, note.ordinal))
                    } else Triple(false, emptyList(), emptyList())
                }, onFailure = {
                    if (current == document && selectedOrdinal == note.ordinal && generation == noteGeneration) {
                        delete.isEnabled = true
                    }
                }) { result ->
                    if (current != document) return@perform
                    if (result.first) {
                        notes = result.second
                        anchors.remove(note.id)
                        invalidateNoteIndex()
                    }
                    if (selectedOrdinal != note.ordinal || generation != noteGeneration) return@perform
                    if (result.first) {
                        selectedNotes = result.third
                        renderSelectedNotes()
                        status.text = "笔记已从本机删除"
                    } else {
                        delete.isEnabled = true
                        status.text = "笔记已被修改或删除；未删除。请重新查看笔记"
                    }
                }
            }
            .show()
    }

    private fun saveEditedNote(note: EditableNote, input: EditText, save: Button) {
        val document = current ?: return
        if (selectedOrdinal != note.ordinal) return
        val body = input.text.toString().trim()
        if (body.isEmpty() || body.length > 4000) { status.text = "笔记须为 1–4000 字"; return }
        save.isEnabled = false
        val generation = noteGeneration
        status.text = "正在保存修改…"
        perform({
            if (library.updateNote(document, note, body)) {
                Triple(true, library.notes(document), library.editableNotes(document, note.ordinal))
            } else Triple(false, emptyList(), emptyList())
        }, onFailure = {
            if (current?.id == document.id && selectedOrdinal == note.ordinal && generation == noteGeneration) {
                save.isEnabled = true
            }
        }) { result ->
            if (current != document) return@perform
            if (result.first) {
                notes = result.second
                invalidateNoteIndex()
            }
            if (selectedOrdinal != note.ordinal || generation != noteGeneration) return@perform
            if (result.first) {
                selectedNotes = result.third
                renderSelectedNotes()
                status.text = "笔记修改已保存到本机"
            } else {
                save.isEnabled = true
                status.text = "笔记已被修改或删除；未覆盖。请复制草稿后取消并重新编辑"
            }
        }
    }

    private fun scrollToSelection() {
        contentScroll.post { scrollToView(selection) }
    }

    private fun search() {
        val needle = query.text.toString().trim()
        if (needle.isEmpty()) { status.text = "请输入搜索词"; return }
        if (needle.length > 100) { status.text = "搜索词最多 100 字"; return }
        val generation = ++searchGeneration
        if (searchLibrary) {
            status.text = "正在离线扫描本地文档…"
            perform({ library.searchDocuments(needle) }) { result ->
                if (generation != searchGeneration) return@perform
                hits.removeAllViews()
                if (result.hits.isEmpty()) hits.addView(label("扫描范围内没有匹配段落"))
                result.hits.forEach { item ->
                    hits.addView(button("${item.document.title} · ${item.hit.excerpt}") {
                        open(item.document, item.hit)
                    })
                }
                status.text = "离线扫描 ${result.scanned} 篇，展示 ${result.hits.size} 个匹配段落（最近 20 篇、最多 8 MiB / 30 条）" +
                    if (result.incomplete) "；受限或跳过文档，结果不完整" else ""
            }
            return
        }
        val document = current ?: run { status.text = "请先打开文档"; return }
        val snapshot = blocks
        status.text = "正在本地搜索…"
        perform({ LocalSearch.find(snapshot.map { SearchBlock(it.ordinal, it.text) }, needle) }) { results ->
            if (generation != searchGeneration || current?.id != document.id) return@perform
            hits.removeAllViews()
            if (results.isEmpty()) hits.addView(label("没有匹配段落"))
            results.forEach { hit ->
                hits.addView(button(hit.excerpt) {
                    val index = blocks.indexOfFirst { it.ordinal == hit.ordinal }
                    if (index >= 0) {
                        showPage(index / PAGE_SIZE)
                        read(blocks[index], hit)
                        showSection(readingSection)
                        scrollToSelection()
                    }
                })
            }
            status.text = "本地搜索：${results.size} 个匹配段落（最多展示 30 个）"
        }
    }

    private fun annotateSelection(document: LocalDocument, anchor: ExcerptAnchor) {
        val input = EditText(this).apply {
            hint = "写下对这段原文的批注（最多 4000 字）"
            minLines = 3
        }
        styleInput(input)
        val dialog = AlertDialog.Builder(this)
            .setTitle("为选中的原文添加批注")
            .setMessage("“${anchor.excerpt}”")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存到本机", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (current != document || selectedOrdinal != anchor.ordinal ||
                    anchor.range(document.fingerprint, anchor.ordinal, selectedReaderText) == null) {
                    status.text = "文档或选区已变化，请重新选择原文"
                    dialog.dismiss()
                    return@setOnClickListener
                }
                val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                if (saveNote(anchor, input.text.toString()) { success ->
                        if (success) dialog.dismiss() else save.isEnabled = true
                    }) save.isEnabled = false
            }
        }
        dialog.show()
    }

    private fun saveNote(anchor: ExcerptAnchor? = null, draft: String = noteInput.text.toString(),
        onComplete: (Boolean) -> Unit = {}): Boolean {
        val document = current ?: run { status.text = "请先打开文档"; return false }
        val ordinal = selectedOrdinal ?: run { status.text = "请先选择正文"; return false }
        val body = draft.trim()
        if (body.isEmpty() || body.length > 4000) { status.text = "笔记须为 1–4000 字"; return false }
        status.text = "正在保存笔记…"
        perform({
            val previousIds = if (anchor == null) emptySet() else library.editableNotes(document, ordinal).map { it.id }.toSet()
            library.addNote(document, ordinal, body)
            val newNote = if (anchor == null) null else library.editableNotes(document, ordinal).singleOrNull { it.id !in previousIds }
            val anchored = anchor == null || (newNote != null && anchors.put(newNote.id, anchor))
            library.notes(document) to anchored
        }, onFailure = { onComplete(false) }) { (saved, anchored) ->
            onComplete(true)
            if (current?.id != document.id) return@perform
            notes = saved
            invalidateNoteIndex()
            if (selectedOrdinal == ordinal) {
                if (anchor == null) noteInput.text.clear()
                blocks.firstOrNull { it.ordinal == ordinal }?.let { select(it) }
            }
            status.text = if (anchored) "笔记已保存到本机" else "笔记已保存，但原文引用未能保存"
        }
        return true
    }

    private fun <T> perform(work: () -> T, onFailure: (() -> Unit)? = null, done: (T) -> Unit) {
        worker.execute {
            try {
                val result = work()
                main.post { if (!isDestroyed) done(result) }
            } catch (failure: Exception) {
                val message = when (failure) {
                    is UserFacingFailure, is IllegalArgumentException -> failure.message ?: "操作失败"
                    else -> "操作失败；本地数据未上传，请重试或重新选择文件"
                }
                main.post {
                    if (!isDestroyed) {
                        status.text = message
                        onFailure?.invoke()
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingExportTaskId?.let { outState.putString(EXPORT_TASK_ID, it) }
        outState.putString(SHELF_FILTER, shelfFilter.text.toString())
    }

    override fun onDestroy() {
        progressLabPanel?.close()
        worker.execute { library.close() }
        worker.shutdown()
        super.onDestroy()
    }

    private fun showSection(section: LinearLayout) {
        shelfSection.visibility = if (section === shelfSection) View.VISIBLE else View.GONE
        readingSection.visibility = if (section === readingSection) View.VISIBLE else View.GONE
        searchSection.visibility = if (section === searchSection) View.VISIBLE else View.GONE
        listOf(shelfTab to shelfSection, readingTab to readingSection, searchTab to searchSection).forEach { (tab, target) ->
            val active = section === target
            tab.isSelected = active
            tab.setTextColor(getColor(if (active) R.color.surface else R.color.ink))
            tab.background = panelBackground(getColor(if (active) R.color.accent else R.color.surface))
        }
        contentScroll.post { contentScroll.scrollTo(0, 0) }
    }

    private fun scrollToView(view: View) {
        val bounds = Rect(0, 0, view.width, view.height)
        contentScroll.offsetDescendantRectToMyCoords(view, bounds)
        contentScroll.smoothScrollTo(0, (bounds.top + contentScroll.scrollY - dp(12)).coerceAtLeast(0))
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun panelBackground(fill: Int = getColor(R.color.surface)) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(12).toFloat()
        setStroke(dp(1), getColor(R.color.border))
    }

    private fun weightedButton() = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
        setMargins(dp(3), dp(3), dp(3), dp(3))
    }

    private fun styleInput(input: EditText) {
        input.textSize = 16f
        input.setTextColor(getColor(R.color.ink))
        input.setHintTextColor(getColor(R.color.muted))
        input.minHeight = dp(52)
        input.setPadding(dp(14), dp(10), dp(14), dp(10))
        input.background = panelBackground()
    }

    private fun heading(text: String) = label(text).apply {
        textSize = 24f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(getColor(R.color.ink))
    }

    private fun sectionTitle(text: String) = label(text).apply {
        textSize = 18f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(getColor(R.color.ink))
    }

    private fun label(text: String) = TextView(this).apply {
        this.text = text
        textSize = 15f
        setTextColor(getColor(R.color.muted))
        setPadding(dp(4), dp(10), dp(4), dp(10))
    }

    private fun button(text: String, action: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        textSize = 16f
        setTextColor(getColor(R.color.ink))
        minHeight = dp(48)
        background = panelBackground()
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(0, dp(4), 0, dp(4))
        }
        setOnClickListener { action() }
    }

    private fun column(parent: LinearLayout) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        parent.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    companion object {
        private const val PICK_DOCUMENT = 1
        private const val CREATE_NOTE_EXPORT = 2
        private const val EXPORT_TASK_ID = "export_task_id"
        private const val SHELF_FILTER = "shelf_filter"
        private const val PAGE_SIZE = 20
        private const val DISPLAY_LIMIT = 12_000
        private const val OUTLINE_LIMIT = 30
        private const val ANNOTATE_SELECTION = 101
    }
}

internal fun filterShelfTitles(documents: List<LocalDocument>, query: String): List<LocalDocument> {
    val titleQuery = query.trim()
    return if (titleQuery.isEmpty()) documents else documents.filter { it.title.contains(titleQuery, ignoreCase = true) }
}

internal fun restoreBlockIndex(blocks: List<TextBlock>, savedOrdinal: Int?): Int? =
    savedOrdinal?.let { ordinal -> blocks.indexOfFirst { it.ordinal == ordinal }.takeIf { it >= 0 } }

internal fun markdownOutline(blocks: List<TextBlock>, markdown: Boolean): List<TextBlock> {
    if (!markdown) return emptyList()
    var previousHeading: String? = null
    return blocks.asSequence().filter { block ->
        val heading = block.heading
        val changed = heading != previousHeading
        previousHeading = heading
        heading != null && changed
    }.take(31).toList()
}
