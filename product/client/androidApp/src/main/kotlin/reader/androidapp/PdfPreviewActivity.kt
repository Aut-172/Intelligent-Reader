package reader.androidapp

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors

class PdfPreviewActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val indexWorker = Executors.newSingleThreadExecutor()
    private lateinit var message: TextView
    private lateinit var image: PdfLocationImageView
    private lateinit var scroll: ScrollView
    private lateinit var locationInput: EditText
    private lateinit var locationButton: Button
    private lateinit var previousLocation: Button
    private lateinit var locationStatus: TextView
    private lateinit var searchButton: Button
    private lateinit var searchStatus: TextView
    private lateinit var searchResults: LinearLayout
    private lateinit var previous: Button
    private lateinit var next: Button
    private lateinit var pageInput: EditText
    private lateinit var goToPage: Button
    private lateinit var bookmarkButton: Button
    private lateinit var bookmarkStatus: TextView
    private lateinit var bookmarkList: LinearLayout
    private lateinit var textButton: Button
    private lateinit var textStatus: TextView
    private lateinit var choose: Button
    private lateinit var importButton: Button
    private lateinit var savedList: LinearLayout
    private lateinit var indexBuild: Button
    private lateinit var indexDisable: Button
    private lateinit var indexQuery: EditText
    private lateinit var indexSearch: Button
    private lateinit var indexStatus: TextView
    private lateinit var indexResults: LinearLayout
    private lateinit var store: TrustedPdfStore
    private var selected: Uri? = null
    private var savedId: String? = null
    private var bitmap: Bitmap? = null
    private var page = 0
    private var pageCount = 0
    private var requestedPage: Int? = null
    private var generation = 0
    private var importing = false
    private var pageWidth = 0
    private var pageHeight = 0
    private var locationGeneration = 0
    private var locating = false
    private var locationQuery = ""
    private var locationMatches: List<List<RectF>> = emptyList()
    private var locationIndex = 0
    private var locationTruncated = false
    private var searchGeneration = 0
    private var searching = false
    private var pendingSearchPage: Int? = null
    @Volatile private var indexGeneration = 0
    private var indexing = false
    private var indexSearching = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = TrustedPdfStore(applicationContext)
        worker.execute { store.cleanupAbandoned() }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 16, 16, 24)
        }
        content.addView(TextView(this).apply {
            text = "可信本地 PDF · 逐页预览或显式导入私有副本；不 OCR、不支持任意第三方 PDF"
            textSize = 18f
        })
        choose = Button(this).apply {
            text = "选择本机 PDF…"
            setOnClickListener { pickPdf() }
        }
        content.addView(choose)
        importButton = Button(this).apply {
            text = "导入当前 PDF 的私有副本（最多 25 MiB）"
            setOnClickListener { importCurrent() }
        }
        content.addView(importButton)
        content.addView(TextView(this).apply { text = "已导入的本机 PDF（仅私有副本）" })
        savedList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(savedList)
        message = TextView(this).apply { text = "请选择可信文件；预览不复制，导入需再次点击。"; textSize = 17f }
        content.addView(message)
        previous = Button(this).apply { text = "上一页"; setOnClickListener { show(page - 1) } }
        next = Button(this).apply { text = "下一页"; setOnClickListener { show(page + 1) } }
        content.addView(previous)
        content.addView(next)
        val pageRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        pageInput = EditText(this).apply {
            hint = "页码"
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine(true)
        }
        pageRow.addView(pageInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        goToPage = Button(this).apply {
            text = "跳转到页"
            setOnClickListener {
                if (!isNavigationAvailable()) return@setOnClickListener
                val index = pdfPageIndex(pageInput.text.toString(), pageCount)
                if (index == null) {
                    message.text = "请输入 1–$pageCount 的页码；当前页未改变"
                } else {
                    show(index)
                }
            }
        }
        pageRow.addView(goToPage)
        content.addView(pageRow)
        bookmarkButton = Button(this).apply {
            text = "收藏本页"
            setOnClickListener {
                val id = savedId ?: return@setOnClickListener
                if (!isNavigationAvailable() || bitmap == null) return@setOnClickListener
                val saved = if (page in store.bookmarkedPages(id)) store.removeBookmark(id, page)
                    else store.addBookmark(id, page)
                bookmarkStatus.text = if (saved) "书签已更新" else "最多收藏 20 页；书签未改变"
                updateNavigation()
            }
        }
        content.addView(bookmarkButton)
        bookmarkStatus = TextView(this)
        content.addView(bookmarkStatus)
        bookmarkList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(bookmarkList)
        textButton = Button(this).apply {
            text = "读取本页文字（按需）"
            setOnClickListener { readCurrentPageText() }
        }
        content.addView(textButton)
        textStatus = TextView(this)
        content.addView(textStatus)
        val locationRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        locationInput = EditText(this).apply {
            hint = "查找原生文字（不 OCR）"
            setSingleLine(true)
            filters = arrayOf(android.text.InputFilter.LengthFilter(PdfPagePreview.MAX_LOCATION_QUERY))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) { clearLocation(); clearSearch(); updateNavigation() }
                override fun afterTextChanged(text: Editable?) = Unit
            })
        }
        locationRow.addView(locationInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        locationButton = Button(this).apply {
            text = "本页定位"
            setOnClickListener { locateCurrentPage() }
        }
        locationRow.addView(locationButton)
        searchButton = Button(this).apply {
            text = "全文查找"
            setOnClickListener { searchDocument() }
        }
        locationRow.addView(searchButton)
        content.addView(locationRow)
        previousLocation = Button(this).apply {
            text = "上一处匹配"
            setOnClickListener {
                if (locationMatches.isEmpty() || !isNavigationAvailable() || locating) return@setOnClickListener
                locationIndex = (locationIndex - 1 + locationMatches.size) % locationMatches.size
                showLocation()
            }
        }
        content.addView(previousLocation)
        locationStatus = TextView(this).apply {
            if (Build.VERSION.SDK_INT < 35) text = "本机页内定位需要 Android 15（API 35）；图片预览仍可使用"
        }
        content.addView(locationStatus)
        searchStatus = TextView(this)
        content.addView(searchStatus)
        searchResults = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(searchResults)
        content.addView(TextView(this).apply { text = "私有副本文字索引（仅按需，不 OCR；每页最多索引前 16384 字符）" })
        indexBuild = Button(this).apply {
            text = "建立或重建私有索引"
            setOnClickListener { buildIndex() }
        }
        content.addView(indexBuild)
        indexDisable = Button(this).apply {
            text = "停用并删除索引"
            setOnClickListener { disableIndex() }
        }
        content.addView(indexDisable)
        val indexRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        indexQuery = EditText(this).apply {
            hint = "查找已索引文字"
            setSingleLine(true)
            filters = arrayOf(android.text.InputFilter.LengthFilter(PdfTextIndex.MAX_QUERY_CHARS))
        }
        indexRow.addView(indexQuery, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        indexSearch = Button(this).apply {
            text = "查找索引"
            setOnClickListener { searchIndex() }
        }
        indexRow.addView(indexSearch)
        content.addView(indexRow)
        indexStatus = TextView(this).apply { text = "仅导入后的私有 PDF 可按需建立索引" }
        content.addView(indexStatus)
        indexResults = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(indexResults)
        image = PdfLocationImageView(this).apply { adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER }
        content.addView(image, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        scroll = ScrollView(this).apply { addView(content) }
        setContentView(scroll)
        updateNavigation()
        refreshSaved()
        savedId = savedInstanceState?.getString("pdf_saved_id")
        selected = if (savedId != null) store.open(savedId!!) else savedInstanceState?.getParcelable("pdf_uri") ?: intent.data
        page = restoredPdfPage(savedInstanceState?.getInt("pdf_page"), savedId?.let(store::readingPage) ?: 0)
        selected?.let { show(page, fallbackToFirst = true) }
    }

    private fun refreshSaved() {
        savedList.removeAllViews()
        val ids = store.entries()
        val labels = pdfShelfLabels(ids, store::displayName)
        if (ids.isEmpty()) savedList.addView(TextView(this).apply { text = "暂无已导入 PDF" })
        ids.forEach { id ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(Button(this).apply {
                text = "打开 ${labels.getValue(id)}"
                setOnClickListener {
                    if (importing) return@setOnClickListener
                    val uri = store.open(id)
                    if (uri == null) {
                        message.text = "私有副本不可读；未打开"
                        refreshSaved()
                    } else {
                        resetIndexUi()
                        clearSearch()
                        savedId = id
                        selected = uri
                        page = store.readingPage(id)
                        pageCount = 0
                        bookmarkStatus.text = ""
                        show(page, fallbackToFirst = true)
                    }
                }
            })
            row.addView(Button(this).apply {
                text = "移除"
                setOnClickListener {
                    if (importing) return@setOnClickListener
                    if (store.remove(id)) {
                        if (savedId == id) resetIndexUi()
                        indexWorker.execute { PdfTextIndex(applicationContext).use { it.delete(id) } }
                        if (savedId == id) {
                            clearSearch()
                            savedId = null
                            selected = null
                            generation++
                            requestedPage = null
                            clearImage()
                            textStatus.text = ""
                            pageCount = 0
                            bookmarkStatus.text = ""
                            updateNavigation()
                        }
                        message.text = "已移除私有 PDF 副本"
                        refreshSaved()
                    } else message.text = "移除失败；副本未改变"
                }
            })
            savedList.addView(row)
        }
    }

    private fun importCurrent() {
        val uri = selected ?: return
        if (importing || savedId != null || pageCount == 0) return
        importing = true
        textStatus.text = ""
        updateNavigation()
        message.text = "正在复制并在隔离进程校验 PDF…"
        val request = ++generation
        worker.execute {
            val result = runCatching { store.importFromSaf(uri) }
            runOnUiThread {
                if (isDestroyed || request != generation) return@runOnUiThread
                importing = false
                val id = result.getOrNull()
                if (id == null) {
                    message.text = (result.exceptionOrNull() as? PdfPreviewFailure)?.message
                        ?: "PDF 复制或校验失败；未添加到私有列表"
                    updateNavigation()
                } else {
                    resetIndexUi()
                    clearSearch()
                    savedId = id
                    selected = store.open(id)
                    page = 0
                    pageCount = 0
                    bookmarkStatus.text = ""
                    refreshSaved()
                    show(0)
                }
            }
        }
    }

    private fun pickPdf() {
        if (importing) return
        val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/pdf"
            putExtra(Intent.EXTRA_LOCAL_ONLY, true)
        }
        try {
            startActivityForResult(picker, PICK_PDF)
        } catch (_: ActivityNotFoundException) {
            message.text = "系统文件选择器不可用；未预览"
        }
    }

    @Deprecated("Android activity result callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PICK_PDF) return
        if (resultCode != RESULT_OK || data?.data == null) {
            message.text = "未选择 PDF；预览未改变"
            return
        }
        val uri = data.data ?: return
        if (!TrustedPdfStore.isTrustedLocalPdfUri(uri)) {
            message.text = "仅接受系统本机存储、下载或媒体提供方；未预览"
            return
        }
        selected = uri
        resetIndexUi()
        clearSearch()
        savedId = null
        page = 0
        pageCount = 0
        clearImage()
        textStatus.text = ""
        bookmarkStatus.text = ""
        show(0)
    }

    private fun readCurrentPageText() {
        if (importing || requestedPage != null || bitmap == null || pageCount == 0) return
        if (Build.VERSION.SDK_INT < 35) {
            textStatus.text = "本机文字不可用：需要 Android 15（API 35）及以上；图片预览不受影响"
            return
        }
        val uri = selected ?: return
        val index = page
        val request = generation
        textButton.isEnabled = false
        textStatus.text = "正在读取第 ${index + 1} 页的本机文字…"
        worker.execute {
            val result = try {
                Result.success(PdfPagePreview(this).text(uri, index))
            } catch (failure: Exception) {
                Result.failure(failure)
            } catch (_: OutOfMemoryError) {
                Result.failure(PdfPreviewFailure("内存不足；本页文字不可用"))
            }
            runOnUiThread {
                if (isDestroyed || request != generation || index != page || selected != uri || bitmap == null) return@runOnUiThread
                val extracted = result.getOrNull()
                textStatus.text = when {
                    extracted == null -> (result.exceptionOrNull() as? PdfPreviewFailure)?.message ?: "本页文字不可用；预览仍可使用"
                    extracted.text.isBlank() -> "本页没有可提取的文字（不使用 OCR）"
                    else -> "第 ${index + 1} 页文字${if (extracted.truncated) "（仅前 ${PdfPagePreview.MAX_TEXT_CHARS} 字符）" else ""}：\n${extracted.text}"
                }
                updateNavigation()
            }
        }
    }

    private fun locateCurrentPage() {
        if (Build.VERSION.SDK_INT < 35 || importing || requestedPage != null || bitmap == null || locating) return
        val query = locationInput.text.toString().trim()
        try {
            validatePdfLocationQuery(query)
        } catch (failure: PdfPreviewFailure) {
            locationStatus.text = failure.message
            return
        }
        if (query == locationQuery && locationMatches.isNotEmpty()) {
            locationIndex = (locationIndex + 1) % locationMatches.size
            showLocation()
            return
        }
        clearLocation()
        val uri = selected ?: return
        val index = page
        val request = generation
        val locationRequest = ++locationGeneration
        val width = pageWidth
        val height = pageHeight
        locating = true
        locationButton.isEnabled = false
        locationStatus.text = "正在定位第 ${index + 1} 页…"
        worker.execute {
            val result = try {
                Result.success(PdfPagePreview(this).locate(uri, index, query, width, height))
            } catch (failure: Exception) {
                Result.failure(failure)
            } catch (_: OutOfMemoryError) {
                Result.failure(PdfPreviewFailure("内存不足；本页定位不可用"))
            }
            runOnUiThread {
                if (isDestroyed || request != generation || locationRequest != locationGeneration || index != page || selected != uri || bitmap == null) return@runOnUiThread
                locating = false
                val found = result.getOrNull()
                if (found == null) {
                    locationStatus.text = (result.exceptionOrNull() as? PdfPreviewFailure)?.message ?: "本页定位不可用；预览仍可使用"
                } else {
                    locationQuery = query
                    locationMatches = found.matches
                    locationTruncated = found.truncated
                    locationIndex = 0
                    if (found.matches.isEmpty()) locationStatus.text = "本页无匹配的原生文字（不 OCR）" else showLocation()
                }
                updateNavigation()
            }
        }
    }

    private fun searchDocument() {
        if (Build.VERSION.SDK_INT < 35 || importing || searching || requestedPage != null || bitmap == null) return
        val query = locationInput.text.toString().trim()
        try {
            validatePdfLocationQuery(query)
        } catch (failure: PdfPreviewFailure) {
            searchStatus.text = failure.message
            return
        }
        val uri = selected ?: return
        clearSearch()
        val request = searchGeneration
        searching = true
        searchStatus.text = "正在隔离进程查找原生文字…"
        updateNavigation()
        worker.execute {
            val result = try {
                Result.success(PdfPagePreview(this).search(uri, query))
            } catch (failure: Exception) {
                Result.failure(failure)
            } catch (_: OutOfMemoryError) {
                Result.failure(PdfPreviewFailure("内存不足；全文查找不可用"))
            }
            runOnUiThread {
                if (isDestroyed || request != searchGeneration || selected != uri) return@runOnUiThread
                searching = false
                val hits = result.getOrNull()
                if (hits == null) {
                    searchStatus.text = (result.exceptionOrNull() as? PdfPreviewFailure)?.message ?: "全文查找不可用；预览仍可使用"
                } else if (hits.pageCount != pageCount) {
                    searchStatus.text = "文件页数已改变；请重新打开 PDF"
                } else {
                    searchStatus.text = "已查 ${hits.scannedPages} / ${hits.pageCount} 页，命中 ${hits.pages.size} 页" +
                        if (hits.truncated) "（限时或达到 $MAX_DOCUMENT_HITS 页上限；未扫描页不代表无匹配）" else "（已查完整份文件）"
                    hits.pages.forEach { index ->
                        searchResults.addView(Button(this).apply {
                            text = "匹配 · 第 ${index + 1} 页"
                            setOnClickListener {
                                if (!isNavigationAvailable()) return@setOnClickListener
                                if (page == index) locateCurrentPage() else {
                                    show(index)
                                    pendingSearchPage = index
                                }
                            }
                        })
                    }
                }
                updateNavigation()
            }
        }
    }

    private fun clearSearch() {
        searchGeneration++
        searching = false
        pendingSearchPage = null
        searchStatus.text = if (Build.VERSION.SDK_INT < 35) "本机全文查找需要 Android 15（API 35）；图片预览仍可使用" else ""
        searchResults.removeAllViews()
    }

    private fun resetIndexUi() {
        indexGeneration++
        indexing = false
        indexSearching = false
        indexResults.removeAllViews()
        indexStatus.text = "仅导入后的私有 PDF 可按需建立索引"
        updateNavigation()
    }

    private fun buildIndex() {
        val id = savedId ?: return
        val uri = store.open(id) ?: return
        if (Build.VERSION.SDK_INT < 35 || indexing || indexSearching || importing || pageCount == 0 || selected != uri) return
        val count = pageCount
        val request = ++indexGeneration
        indexing = true
        indexResults.removeAllViews()
        indexStatus.text = "正在为私有副本建立本机索引；可点击停用取消…"
        updateNavigation()
        indexWorker.execute {
            val cancelled = { request != indexGeneration || Thread.currentThread().isInterrupted }
            val result = runCatching {
                val sha256 = pdfIndexPrivateSha256(uri, cancelled)
                val started = SystemClock.elapsedRealtime()
                val extractor = PdfIndexExtraction(applicationContext)
                val pages = sequence {
                    for (index in 0 until count) {
                        if (cancelled() || SystemClock.elapsedRealtime() - started > MAX_INDEX_BUILD_MILLIS) {
                            throw PdfPreviewFailure("索引已取消或超过限时；未发布不完整索引")
                        }
                        val extracted = extractor.extractPage(uri, index)
                        if (extracted.pageCount != count || extracted.pageIndex != index) {
                            throw PdfPreviewFailure("PDF 页数已改变；未发布索引")
                        }
                        yield(extracted.text)
                        if ((index + 1) % 10 == 0 || index + 1 == count) runOnUiThread {
                            if (!isDestroyed && request == indexGeneration && savedId == id) {
                                indexStatus.text = "正在索引 ${index + 1} / $count 页…"
                            }
                        }
                    }
                    if (store.open(id) != uri || pdfIndexPrivateSha256(uri, cancelled) != sha256) {
                        throw PdfPreviewFailure("PDF 内容已改变；未发布旧版本索引")
                    }
                }
                PdfTextIndex(applicationContext).use { index ->
                    val published = index.replace(id, sha256, count, pages, cancelled)
                    if (published && (store.open(id) != uri || pdfIndexPrivateSha256(uri, cancelled) != sha256)) {
                        index.delete(id)
                        throw PdfPreviewFailure("PDF 内容已改变；旧版本索引已删除")
                    }
                    published
                }
            }
            runOnUiThread {
                if (isDestroyed || request != indexGeneration || savedId != id || selected != uri) return@runOnUiThread
                indexing = false
                indexStatus.text = when {
                    result.getOrNull() == true -> "已建立 $count 页私有索引；仅包含原生文字，不 OCR"
                    result.getOrNull() == false -> "索引已取消；未发布不完整索引"
                    else -> (result.exceptionOrNull() as? PdfPreviewFailure)?.message ?: "索引建立失败；预览不受影响"
                }
                updateNavigation()
            }
        }
    }

    private fun disableIndex() {
        val id = savedId ?: return
        indexGeneration++
        indexing = false
        indexSearching = false
        indexResults.removeAllViews()
        indexStatus.text = "正在停用并删除私有索引…"
        updateNavigation()
        val request = indexGeneration
        indexWorker.execute {
            val result = runCatching { PdfTextIndex(applicationContext).use { it.delete(id) } }
            runOnUiThread {
                if (isDestroyed || request != indexGeneration || savedId != id) return@runOnUiThread
                indexStatus.text = if (result.isSuccess) "索引已停用并删除；PDF 副本保留" else "索引删除失败；请重试"
            }
        }
    }

    private fun searchIndex() {
        val id = savedId ?: return
        val uri = store.open(id) ?: return
        if (Build.VERSION.SDK_INT < 35 || indexing || indexSearching || importing || pageCount == 0 || selected != uri) return
        val query = indexQuery.text.toString().trim()
        if (query.isBlank() || query.length > PdfTextIndex.MAX_QUERY_CHARS || query.any { Character.isISOControl(it) }) {
            indexStatus.text = "请输入 1–${PdfTextIndex.MAX_QUERY_CHARS} 字符的原生文字"
            return
        }
        val request = ++indexGeneration
        indexSearching = true
        indexResults.removeAllViews()
        indexStatus.text = "正在查找当前私有副本的精确版本…"
        updateNavigation()
        indexWorker.execute {
            val cancelled = { request != indexGeneration || Thread.currentThread().isInterrupted }
            val result = runCatching {
                val sha256 = pdfIndexPrivateSha256(uri, cancelled)
                val hits = PdfTextIndex(applicationContext).use { it.search(id, sha256, query, MAX_INDEX_UI_HITS) }
                if (store.open(id) != uri || pdfIndexPrivateSha256(uri, cancelled) != sha256) {
                    throw PdfPreviewFailure("PDF 内容已改变；请重建索引")
                }
                sha256 to hits
            }
            runOnUiThread {
                if (isDestroyed || request != indexGeneration || savedId != id || selected != uri) return@runOnUiThread
                indexSearching = false
                val found = result.getOrNull()
                indexStatus.text = when {
                    found != null -> "命中 ${found.second.size} 页${if (found.second.size == MAX_INDEX_UI_HITS) "（最多显示 $MAX_INDEX_UI_HITS 页）" else ""}；无命中也可能尚未建立索引"
                    else -> (result.exceptionOrNull() as? PdfPreviewFailure)?.message ?: "索引查找失败；请重试"
                }
                if (found != null && indexQuery.text.toString().trim() == query) {
                    found.second.filter { it.pageIndex in 0 until pageCount }.forEach { hit ->
                        indexResults.addView(Button(this).apply {
                            text = "第 ${hit.pageIndex + 1} 页 · ${hit.snippet}"
                            setOnClickListener { openIndexedHit(id, uri, found.first, hit.pageIndex) }
                        })
                    }
                }
                updateNavigation()
            }
        }
    }

    private fun openIndexedHit(id: String, uri: Uri, sha256: String, index: Int) {
        if (!isNavigationAvailable() || savedId != id || selected != uri || index !in 0 until pageCount) return
        val request = indexGeneration
        indexWorker.execute {
            val current = runCatching { store.open(id) == uri && pdfIndexPrivateSha256(uri) == sha256 }.getOrDefault(false)
            runOnUiThread {
                if (isDestroyed || request != indexGeneration || savedId != id || selected != uri) return@runOnUiThread
                if (current && isNavigationAvailable()) show(index)
                else {
                    indexResults.removeAllViews()
                    indexStatus.text = "PDF 内容已改变；请重建索引"
                }
            }
        }
    }

    private fun showLocation() {
        val bounds = locationMatches[locationIndex]
        image.showLocation(bounds)
        locationStatus.text = "本页匹配 ${locationIndex + 1} / ${locationMatches.size}${if (locationTruncated) "（结果已截断）" else ""}；再次点击定位跳到下一处，可点击上一处匹配返回"
        image.post {
            if (bitmap != null && locationMatches.getOrNull(locationIndex) === bounds) {
                scroll.smoothScrollTo(0, (image.top + image.locationTop(bounds.first()) - scroll.height / 2).toInt().coerceAtLeast(0))
            }
        }
    }

    private fun clearLocation() {
        locationGeneration++
        locating = false
        locationQuery = ""
        locationMatches = emptyList()
        locationIndex = 0
        locationTruncated = false
        image.clearLocation()
        locationStatus.text = if (Build.VERSION.SDK_INT < 35) "本机页内定位需要 Android 15（API 35）；图片预览仍可使用" else ""
    }

    private fun show(index: Int, fallbackToFirst: Boolean = false) {
        if (importing) return
        val uri = selected ?: return
        if (pageCount != 0 && index !in 0 until pageCount) return
        val request = ++generation
        pendingSearchPage = null
        requestedPage = index
        clearImage()
        textStatus.text = ""
        bookmarkStatus.text = ""
        previous.isEnabled = false
        next.isEnabled = false
        pageInput.isEnabled = false
        goToPage.isEnabled = false
        locationButton.isEnabled = false
        previousLocation.isEnabled = false
        locationInput.isEnabled = false
        bookmarkButton.isEnabled = false
        bookmarkList.removeAllViews()
        message.text = "正在本机渲染第 ${index + 1} 页…"
        worker.execute {
            val result = try {
                Result.success(PdfPagePreview(this).render(uri, index))
            } catch (failure: Exception) {
                Result.failure(failure)
            } catch (_: OutOfMemoryError) {
                Result.failure(PdfPreviewFailure("内存不足；无法预览此页"))
            }
            runOnUiThread {
                val rendered = result.getOrNull()
                if (isDestroyed || request != generation) {
                    rendered?.bitmap?.recycle()
                    return@runOnUiThread
                }
                if (rendered == null) {
                    requestedPage = null
                    if (fallbackToFirst && index != 0) {
                        show(0)
                        return@runOnUiThread
                    }
                    message.text = when (val failure = result.exceptionOrNull()) {
                        is PdfPreviewFailure -> failure.message
                        is SecurityException -> "没有读取权限或 PDF 受保护；请重新选择可信本地文件"
                        is IllegalArgumentException -> "文件描述符不可定位或 PDF 无效；未复制文件"
                        else -> "PDF 无法读取、描述符不可定位或文件已损坏；未复制文件"
                    }
                } else {
                    clearImage()
                    bitmap = rendered.bitmap
                    pageWidth = rendered.pageWidth
                    pageHeight = rendered.pageHeight
                    image.setPageSize(pageWidth, pageHeight, rendered.bitmap.width, rendered.bitmap.height)
                    image.setImageBitmap(rendered.bitmap)
                    page = rendered.index
                    pageCount = rendered.pageCount
                    requestedPage = null
                    savedId?.let { store.saveReadingPage(it, page) }
                    message.text = "第 ${page + 1} / $pageCount 页 · ${if (savedId == null) "临时预览" else "私有 PDF 副本"}"
                }
                updateNavigation()
                if (rendered != null && pendingSearchPage == page) {
                    pendingSearchPage = null
                    locateCurrentPage()
                }
            }
        }
    }

    private fun updateNavigation() {
        choose.isEnabled = !importing
        previous.isEnabled = !importing && pageCount > 0 && page > 0
        next.isEnabled = !importing && pageCount > 0 && page + 1 < pageCount
        goToPage.isEnabled = isNavigationAvailable()
        pageInput.isEnabled = isNavigationAvailable()
        pageInput.hint = if (pageCount > 0) "页码（1–$pageCount）" else "页码"
        importButton.isEnabled = !importing && selected != null && savedId == null && pageCount > 0
        textButton.isEnabled = !importing && requestedPage == null && bitmap != null
        locationButton.isEnabled = Build.VERSION.SDK_INT >= 35 && !importing && !locating && requestedPage == null && bitmap != null
        searchButton.isEnabled = Build.VERSION.SDK_INT >= 35 && !importing && !searching && requestedPage == null && bitmap != null
        previousLocation.isEnabled = !locating && isNavigationAvailable() && bitmap != null && locationMatches.isNotEmpty()
        locationInput.isEnabled = Build.VERSION.SDK_INT >= 35 && !importing && requestedPage == null && bitmap != null
        bookmarkButton.isEnabled = savedId != null && isNavigationAvailable() && bitmap != null
        val indexAvailable = Build.VERSION.SDK_INT >= 35 && !importing && savedId != null && selected != null && pageCount > 0
        indexBuild.isEnabled = indexAvailable && !indexing && !indexSearching
        indexDisable.isEnabled = savedId != null && !importing
        indexQuery.isEnabled = indexAvailable && !indexing && !indexSearching
        indexSearch.isEnabled = indexAvailable && !indexing && !indexSearching
        refreshBookmarks()
    }

    private fun refreshBookmarks() {
        bookmarkList.removeAllViews()
        val id = savedId
        if (id == null || pageCount == 0 || bitmap == null) {
            bookmarkButton.text = "收藏本页"
            return
        }
        val pages = store.bookmarkedPages(id).filter { it < pageCount }
        bookmarkButton.text = if (page in pages) "取消本页书签" else "收藏本页"
        pages.forEach { index ->
            bookmarkList.addView(Button(this).apply {
                text = "书签 · 第 ${index + 1} 页"
                isEnabled = isNavigationAvailable()
                setOnClickListener { if (isNavigationAvailable()) show(index) }
            })
        }
    }

    private fun isNavigationAvailable(): Boolean = !importing && selected != null && pageCount > 0 && requestedPage == null

    private fun clearImage() {
        clearLocation()
        image.setImageDrawable(null)
        bitmap?.recycle()
        bitmap = null
        pageWidth = 0
        pageHeight = 0
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putParcelable("pdf_uri", selected)
        outState.putString("pdf_saved_id", savedId)
        outState.putInt("pdf_page", requestedPage ?: page)
    }

    override fun onDestroy() {
        generation++
        searchGeneration++
        indexGeneration++
        worker.shutdownNow()
        indexWorker.shutdown()
        clearImage()
        super.onDestroy()
    }

    companion object {
        private const val PICK_PDF = 1
        private const val MAX_INDEX_UI_HITS = 20
        private const val MAX_INDEX_BUILD_MILLIS = 120_000L
    }
}

internal fun restoredPdfPage(savedPage: Int?, storedPage: Int): Int =
    (savedPage ?: storedPage).takeIf { it in 0 until PdfPagePreview.MAX_PAGES } ?: 0

internal fun pdfPageIndex(input: String, pageCount: Int): Int? =
    input.trim().toIntOrNull()?.takeIf { it in 1..pageCount }?.minus(1)
