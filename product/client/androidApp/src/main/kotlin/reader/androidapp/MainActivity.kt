package reader.androidapp

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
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
    private lateinit var scheduler: WorkManager
    private lateinit var importWork: LiveData<List<WorkInfo>>
    private lateinit var exportWork: LiveData<List<WorkInfo>>
    private lateinit var importQueue: LinearLayout
    private lateinit var exportQueue: LinearLayout
    private val importObserver = Observer<List<WorkInfo>> { refreshShelf() }
    private val exportObserver = Observer<List<WorkInfo>> { refreshShelf() }
    private lateinit var status: TextView
    private lateinit var shelf: LinearLayout
    private lateinit var title: TextView
    private lateinit var pages: LinearLayout
    private lateinit var pageLabel: TextView
    private lateinit var selection: TextView
    private lateinit var noteList: LinearLayout
    private lateinit var hits: LinearLayout
    private lateinit var query: EditText
    private lateinit var noteInput: EditText
    private var current: LocalDocument? = null
    private var blocks: List<TextBlock> = emptyList()
    private var notes: List<LocalNote> = emptyList()
    private var selectedOrdinal: Int? = null
    private var page = 0
    private var pendingExportTaskId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingExportTaskId = savedInstanceState?.getString(EXPORT_TASK_ID)
        library = LocalLibrary(applicationContext)
        scheduler = WorkManager.getInstance(applicationContext)
        importWork = scheduler.getWorkInfosByTagLiveData(IMPORT_WORK_TAG)
        exportWork = scheduler.getWorkInfosByTagLiveData(EXPORT_WORK_TAG)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 16, 16, 24)
        }
        content.addView(label("智能阅读器 · 本地文档"))
        content.addView(button("导入 TXT / Markdown") { pickFile() })
        content.addView(button("本地 PDF（预览或显式导入）") {
            startActivity(Intent(this, PdfPreviewActivity::class.java))
        })
        status = label("内容仅保存在本机。选择文件开始阅读。")
        content.addView(status)
        content.addView(label("本地导入任务"))
        importQueue = column(content)
        content.addView(label("笔记导出任务"))
        exportQueue = column(content)
        content.addView(label("文档库"))
        shelf = column(content)
        title = label("")
        content.addView(title)
        query = EditText(this).apply {
            hint = "在当前文档中搜索"
            setSingleLine(true)
        }
        content.addView(query)
        content.addView(button("搜索") { search() })
        hits = column(content)
        pageLabel = label("")
        content.addView(pageLabel)
        val navigation = column(content)
        navigation.addView(button("上一组") { showPage(page - 1) })
        navigation.addView(button("下一组") { showPage(page + 1) })
        pages = column(content)
        selection = label("选择段落查看完整内容并添加笔记")
        content.addView(selection)
        content.addView(label("当前段落的笔记"))
        noteList = column(content)
        noteInput = EditText(this).apply { hint = "写下本地笔记（最多 4000 字）" }
        content.addView(noteInput)
        content.addView(button("保存笔记") { saveNote() })
        content.addView(button("导出当前文档笔记…") { chooseExportDestination() })
        setContentView(ScrollView(this).apply { addView(content) })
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
        perform({
            library.exportTasks().filter { it.state == EXPORT_WRITING }.forEach { task ->
                val work = scheduler.getWorkInfosForUniqueWork("$EXPORT_WORK_TAG:${task.id}").get()
                if (work.all { it.state.isFinished }) library.reconcileExport(task.id)
            }
            Triple(library.importTasks(), library.exportTasks(), library.documents())
        }) { (tasks, exports, documents) ->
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
            shelf.removeAllViews()
            if (documents.isEmpty()) shelf.addView(label("暂无文档"))
            documents.forEach { document ->
                shelf.addView(button(document.title) { open(document) })
            }
        }
    }

    private fun open(document: LocalDocument) {
        status.text = "正在打开 ${document.title}…"
        perform({ Triple(library.blocks(document), library.notes(document), library.readingPosition(document)) }) { result ->
            current = document
            blocks = result.first
            notes = result.second
            selectedOrdinal = null
            title.text = "正在阅读：${document.title}（仅本机）"
            selection.text = "选择段落查看内容并添加笔记"
            noteList.removeAllViews()
            hits.removeAllViews()
            query.text.clear()
            val position = restoreBlockIndex(blocks, result.third)
            showPage((position ?: 0) / PAGE_SIZE)
            if (position != null) select(blocks[position])
            status.text = "已打开；共 ${blocks.size} 段"
        }
    }

    private fun showPage(index: Int) {
        if (blocks.isEmpty()) {
            pages.removeAllViews()
            pageLabel.text = ""
            return
        }
        page = index.coerceIn(0, (blocks.size - 1) / PAGE_SIZE)
        pageLabel.text = "段落 ${page * PAGE_SIZE + 1}–${minOf((page + 1) * PAGE_SIZE, blocks.size)} / ${blocks.size}"
        pages.removeAllViews()
        blocks.subList(page * PAGE_SIZE, minOf((page + 1) * PAGE_SIZE, blocks.size)).forEach { block ->
            val preview = listOfNotNull(block.heading, block.text.replace('\n', ' ').take(80)).joinToString(" · ")
            pages.addView(button("${block.ordinal} · $preview") { read(block) })
        }
    }

    private fun read(block: TextBlock) {
        val document = current ?: return
        select(block)
        perform({ library.saveReadingPosition(document, block.ordinal) }) { }
    }

    private fun select(block: TextBlock) {
        selectedOrdinal = block.ordinal
        selection.text = "段落 ${block.ordinal}${block.heading?.let { " · $it" } ?: ""}\n" +
            block.text.take(DISPLAY_LIMIT) +
            if (block.text.length > DISPLAY_LIMIT) "\n…内容过长，显示前 $DISPLAY_LIMIT 字；搜索仍覆盖全文" else ""
        noteList.removeAllViews()
        val matching = notes.filter { it.ordinal == block.ordinal }
        if (matching.isEmpty()) noteList.addView(label("此段落暂无笔记"))
        matching.forEach { note -> noteList.addView(label("• ${note.body}")) }
    }

    private fun search() {
        val document = current ?: run { status.text = "请先打开文档"; return }
        val needle = query.text.toString().trim()
        if (needle.isEmpty()) { status.text = "请输入搜索词"; return }
        val snapshot = blocks
        status.text = "正在本地搜索…"
        perform({ LocalSearch.find(snapshot.map { SearchBlock(it.ordinal, it.text) }, needle) }) { results ->
            if (current?.id != document.id) return@perform
            hits.removeAllViews()
            if (results.isEmpty()) hits.addView(label("没有匹配段落"))
            results.forEach { hit ->
                hits.addView(button("${hit.ordinal} · ${hit.excerpt}") {
                    val index = blocks.indexOfFirst { it.ordinal == hit.ordinal }
                    if (index >= 0) {
                        showPage(index / PAGE_SIZE)
                        read(blocks[index])
                    }
                })
            }
            status.text = "本地搜索：${results.size} 个匹配段落（最多展示 30 个）"
        }
    }

    private fun saveNote() {
        val document = current ?: run { status.text = "请先打开文档"; return }
        val ordinal = selectedOrdinal ?: run { status.text = "请先选择段落"; return }
        val body = noteInput.text.toString().trim()
        if (body.isEmpty() || body.length > 4000) { status.text = "笔记须为 1–4000 字"; return }
        status.text = "正在保存笔记…"
        perform({
            library.addNote(document, ordinal, body)
            library.notes(document)
        }) { saved ->
            if (current?.id != document.id) return@perform
            notes = saved
            noteInput.text.clear()
            blocks.firstOrNull { it.ordinal == ordinal }?.let { select(it) }
            status.text = "笔记已保存到本机"
        }
    }

    private fun <T> perform(work: () -> T, done: (T) -> Unit) {
        worker.execute {
            try {
                val result = work()
                main.post { if (!isDestroyed) done(result) }
            } catch (failure: Exception) {
                val message = when (failure) {
                    is UserFacingFailure, is IllegalArgumentException -> failure.message ?: "操作失败"
                    else -> "操作失败；本地数据未上传，请重试或重新选择文件"
                }
                main.post { if (!isDestroyed) status.text = message }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingExportTaskId?.let { outState.putString(EXPORT_TASK_ID, it) }
    }

    override fun onDestroy() {
        worker.execute { library.close() }
        worker.shutdown()
        super.onDestroy()
    }

    private fun label(text: String) = TextView(this).apply {
        this.text = text
        textSize = 17f
        setPadding(8, 10, 8, 10)
    }

    private fun button(text: String, action: () -> Unit) = Button(this).apply {
        this.text = text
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
        private const val PAGE_SIZE = 20
        private const val DISPLAY_LIMIT = 12_000
    }
}

internal fun restoreBlockIndex(blocks: List<TextBlock>, savedOrdinal: Int?): Int? =
    savedOrdinal?.let { ordinal -> blocks.indexOfFirst { it.ordinal == ordinal }.takeIf { it >= 0 } }
