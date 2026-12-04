package com.pdfreader.ui

import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.Bitmap
import android.graphics.PointF
import androidx.core.content.ContextCompat
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import android.content.res.ColorStateList
import android.util.TypedValue
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import android.graphics.Typeface
import android.widget.LinearLayout
import android.widget.ProgressBar
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.pdfreader.R
import com.pdfreader.core.PdfDocument
import com.pdfreader.data.AnnotationStore
import com.pdfreader.data.BookmarkStore
import com.pdfreader.data.CoverCache
import com.pdfreader.data.DictionaryEntry
import com.pdfreader.data.DictionaryLookupResult
import com.pdfreader.data.DictionaryRepository
import com.pdfreader.data.DictionarySource
import com.pdfreader.data.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

class ReaderActivity : AppCompatActivity() {

    private lateinit var container: FrameLayout
    private lateinit var topBar: View
    private lateinit var bottomBar: View
    private lateinit var pageIndicator: TextView
    private lateinit var btnBack: ImageButton
    private lateinit var btnPrev: ImageButton
    private lateinit var btnNext: ImageButton
    private lateinit var btnMode: ImageButton
    private lateinit var btnDark: ImageButton
    private lateinit var btnBookmark: ImageButton
    private lateinit var btnAnnotations: ImageButton
    private lateinit var btnPen: ImageButton
    private lateinit var btnToc: ImageButton
    private lateinit var tocOverlay: View
    private lateinit var tocPanel: View
    private lateinit var tocList: RecyclerView
    private lateinit var tocEmpty: TextView

    private var isDrawingMode = false
    private var isSavingDrawing = false
    private var isTocOpen = false
    private var outlineItems: List<PdfDocument.OutlineItem> = emptyList()
    private var outlineLoaded = false
    private var inkDrawingView: InkDrawingView? = null
    private var selectedPenColorIndex = 0
    private var selectedPenSizeIndex = 1
    private var savedBookmarkPage: Int? = null


    private var pdfDocument: PdfDocument? = null
    private var tempFile: File? = null
    private val bookmarkStore by lazy { BookmarkStore(this) }
    private val settingsStore by lazy { SettingsStore(this) }
    private val annotationStore by lazy { AnnotationStore(this) }
    private val dictionaryRepository by lazy { DictionaryRepository(this) }

    private var verticalView: PdfVerticalView? = null
    private var bookView: PdfBookView? = null
    private var currentMode = SettingsStore.DISPLAY_MODE_VERTICAL
    private var uiVisible = true
    private var documentTitle: String = ""
    private var hasCustomTitle: Boolean = false
    private var documentReady = false
    private var selectionPopup: PopupWindow? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        applyTheme()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_reader)

        container = findViewById(R.id.container)
        topBar = findViewById(R.id.topBar)
        bottomBar = findViewById(R.id.bottomBar)
        pageIndicator = findViewById(R.id.pageIndicator)
        btnBack = findViewById(R.id.btnBack)
        btnPrev = findViewById(R.id.btnPrev)
        btnNext = findViewById(R.id.btnNext)
        btnMode = findViewById(R.id.btnMode)
        btnDark = findViewById(R.id.btnDark)
        btnBookmark = findViewById(R.id.btnBookmark)
        btnAnnotations = findViewById(R.id.btnAnnotations)
        btnPen = findViewById(R.id.btnPen)
        btnToc = findViewById(R.id.btnToc)
        tocOverlay = findViewById(R.id.tocOverlay)
        tocPanel = findViewById(R.id.tocPanel)
        tocList = findViewById(R.id.tocList)
        tocEmpty = findViewById(R.id.tocEmpty)
        tocList.layoutManager = LinearLayoutManager(this)

        updateDarkModeIcon()

        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isTocOpen) {
                    closeTocPanel()
                } else if (isDrawingMode) {
                    saveDrawingAndExit()
                } else if (selectionPopup != null) {
                    clearSelectionOverlays()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })

        val uri = intent.data ?: run { finish(); return }

        // Get display name from ContentResolver for the title
        documentTitle = getFileName(uri) ?: "PDF"

        lifecycleScope.launch {
            copyUriToFile(uri)?.let { file ->
                tempFile = file
                openDocument(file.absolutePath)
                loadBookmark(uri)
                documentReady = true
                // Pre-warm cover thumbnail and outline (table of contents) in background
                launch { CoverCache.getOrCreateCover(this@ReaderActivity, uri.toString()) }
                launch {
                    outlineItems = pdfDocument?.getOutline().orEmpty()
                    outlineLoaded = true
                    if (isTocOpen) {
                        populateTocList()
                    }
                }
            } ?: run {
                finish()
            }
        }

        setupControls()
    }

    private fun applyTheme() {
        val dark = SettingsStore(this).darkMode
        setTheme(if (dark) R.style.Theme_PdfReader_Dark_NoActionBar else R.style.Theme_PdfReader_NoActionBar)
    }

    private suspend fun copyUriToFile(uri: Uri): File? = withContext(Dispatchers.IO) {
        try {
            val file = CoverCache.getPersistedPdfFile(this@ReaderActivity, uri.toString())

            // Reuse persisted file to preserve saved highlights and ink annotations
            if (file.exists() && file.length() > 0) return@withContext file

            // Migrate legacy cached file if present so existing annotations are not lost
            val legacyName = getFileName(uri) ?: "document.pdf"
            val legacyFile = File(cacheDir, legacyName)
            if (legacyFile.exists() && legacyFile.length() > 0) {
                try {
                    legacyFile.copyTo(file, overwrite = true)
                    legacyFile.delete()
                    if (file.exists() && file.length() > 0) return@withContext file
                } catch (_: Exception) {}
            }

            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(file).use { output ->
                    input.copyTo(output)
                }
            }
            if (file.exists() && file.length() > 0) file else null
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    private fun getFileName(uri: Uri): String? {
        var name: String? = null
        try {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) name = cursor.getString(idx)
                }
            }
        } catch (_: Exception) {}
        return name
    }

    private suspend fun openDocument(path: String) {
        val saved = bookmarkStore.load(intent.data.toString())
        currentMode = saved?.displayMode ?: settingsStore.defaultDisplayMode

        val doc = PdfDocument(path)
        val ok = doc.open(precachePageSizes = currentMode == SettingsStore.DISPLAY_MODE_VERTICAL)
        if (!ok) return
        pdfDocument = doc
        doc.setDarkMode(settingsStore.darkMode)

        // Preserve user-renamed title if set; otherwise try PDF metadata title -> filename
        if (saved?.customTitle == true && saved.title.isNotBlank()) {
            documentTitle = saved.title
            hasCustomTitle = true
        } else {
            val metaTitle = doc.getTitle()
            if (metaTitle.isNotBlank()) {
                documentTitle = metaTitle
            }
        }

        setupReader(currentMode)
        updatePageIndicator()
    }

    private fun loadBookmark(uri: Uri) {
        val saved = bookmarkStore.load(uri.toString())
        saved?.let { bm ->
            savedBookmarkPage = bm.pageNumber
            applyPageToCurrentView(bm.pageNumber)
        }
    }

    private fun setupReader(mode: Int, initialPage: Int = 0) {
        verticalView?.cleanup()
        bookView?.cleanup()
        container.removeAllViews()
        verticalView = null
        bookView = null

        val doc = pdfDocument ?: return
        val pageCount = doc.pageCount
        val targetPage = initialPage.coerceIn(0, (pageCount - 1).coerceAtLeast(0))
        val isDark = settingsStore.darkMode

        val onTap = {
            toggleUi()
        }

        if (mode == SettingsStore.DISPLAY_MODE_BOOK) {
            currentMode = SettingsStore.DISPLAY_MODE_BOOK
            val view = PdfBookView(this)
            view.isDarkMode = isDark
            view.pageCount = pageCount
            view.getPageSize = { page -> doc.getPageSize(page) }
            view.getPageSizeAsync = { page -> doc.getPageSizeAsync(page) }
            view.renderPage = { page, w, h, zoom, reused -> doc.renderPage(page, w, h, zoom, reused) }
            view.getSelectionQuads = { page, ax, ay, bx, by, mode -> doc.getSelectionQuads(page, ax, ay, bx, by, mode) }
            view.copySelectionText = { page, ax, ay, bx, by, mode -> doc.copySelectionText(page, ax, ay, bx, by, mode) }
            view.listener = object : PdfBookView.Listener {
                override fun onPageChanged(page: Int) = updatePageIndicator(page)
                override fun onPageTap() = onTap()
                override fun onSelectionDragStarted() = dismissSelectionPopup()
                override fun onSelectionFinished(page: Int, quads: FloatArray, text: String) {
                    showSelectionActions(page, quads, text)
                }
                override fun onSelectionCleared() = dismissSelectionPopup()
            }
            container.addView(view)
            bookView = view
            view.setPage(targetPage)
        } else {
            currentMode = SettingsStore.DISPLAY_MODE_VERTICAL
            val view = PdfVerticalView(this)
            view.isDarkMode = isDark
            view.pageCount = pageCount
            view.maxPageWidth = doc.maxWidth
            view.getPageSize = { page -> doc.getPageSize(page) }
            view.renderPage = { page, w, h, zoom, reused -> doc.renderPage(page, w, h, zoom, reused) }
            view.getSelectionQuads = { page, ax, ay, bx, by, selMode -> doc.getSelectionQuads(page, ax, ay, bx, by, selMode) }
            view.copySelectionText = { page, ax, ay, bx, by, selMode -> doc.copySelectionText(page, ax, ay, bx, by, selMode) }
            view.listener = object : PdfVerticalView.Listener {
                override fun onPageVisible(page: Int) = updatePageIndicator(page)
                override fun onPageTap() = onTap()
                override fun onSelectionDragStarted() = dismissSelectionPopup()
                override fun onSelectionFinished(page: Int, quads: FloatArray, text: String) {
                    showSelectionActions(page, quads, text)
                }
                override fun onSelectionCleared() = dismissSelectionPopup()
            }
            container.addView(view)
            verticalView = view
            view.post { view.scrollToPage(targetPage) }
        }

        updateReadingModeIcon()
        updatePageIndicator(targetPage)
    }

    private fun applyPageToCurrentView(page: Int) {
        val pageCount = pdfDocument?.pageCount ?: return
        val targetPage = page.coerceIn(0, (pageCount - 1).coerceAtLeast(0))
        if (currentMode == SettingsStore.DISPLAY_MODE_BOOK) {
            bookView?.setPage(targetPage)
        } else {
            verticalView?.post { verticalView?.scrollToPage(targetPage) }
        }
        updatePageIndicator(targetPage)
    }

    private fun getCurrentReaderPage(): Int {
        val pageCount = (pdfDocument?.pageCount ?: 1).coerceAtLeast(1)
        val rawPage = if (currentMode == SettingsStore.DISPLAY_MODE_BOOK) {
            bookView?.currentPage ?: 0
        } else {
            verticalView?.getCurrentPage() ?: 0
        }
        return rawPage.coerceIn(0, pageCount - 1)
    }

    private fun setupControls() {
        btnBack.setOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }

        btnPrev.setOnClickListener {
            if (currentMode == SettingsStore.DISPLAY_MODE_BOOK) {
                bookView?.goToPage((bookView?.currentPage ?: 0) - 1)
            } else {
                val vp = verticalView?.getCurrentPage() ?: 0
                verticalView?.scrollToPage((vp - 1).coerceAtLeast(0))
            }
        }

        btnNext.setOnClickListener {
            if (currentMode == SettingsStore.DISPLAY_MODE_BOOK) {
                bookView?.goToPage((bookView?.currentPage ?: 0) + 1)
            } else {
                val vp = verticalView?.getCurrentPage() ?: 0
                val pc = pdfDocument?.pageCount ?: 1
                verticalView?.scrollToPage((vp + 1).coerceAtMost(pc - 1))
            }
        }

        pageIndicator.setOnClickListener {
            if (!documentReady) return@setOnClickListener
            showGoToPageDialog()
        }

        btnMode.setOnClickListener {
            if (!documentReady) return@setOnClickListener
            val currentPage = getCurrentReaderPage()
            val newMode = if (currentMode == SettingsStore.DISPLAY_MODE_VERTICAL)
                SettingsStore.DISPLAY_MODE_BOOK else SettingsStore.DISPLAY_MODE_VERTICAL
            lifecycleScope.launch {
                if (newMode == SettingsStore.DISPLAY_MODE_VERTICAL) {
                    pdfDocument?.ensurePageSizesCached()
                }
                currentMode = newMode
                setupReader(newMode, currentPage)
                saveBookmark(currentPage)
                val modeLabel = if (newMode == SettingsStore.DISPLAY_MODE_BOOK) R.string.mode_book else R.string.mode_vertical
                Toast.makeText(this@ReaderActivity, modeLabel, Toast.LENGTH_SHORT).show()
            }
        }

        btnDark.setOnClickListener {
            val newDark = !settingsStore.darkMode
            settingsStore.darkMode = newDark
            saveBookmark()
            val targetNightMode = if (newDark) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
            if (AppCompatDelegate.getDefaultNightMode() != targetNightMode) {
                AppCompatDelegate.setDefaultNightMode(targetNightMode)
            } else {
                recreate()
            }
        }

        btnBookmark.setOnClickListener {
            if (!documentReady) return@setOnClickListener
            val page = getCurrentReaderPage()
            saveBookmark(page)
            savedBookmarkPage = page
            updateBookmarkIcon(page)
            Toast.makeText(this, R.string.bookmark_saved, Toast.LENGTH_SHORT).show()
        }

        btnToc.setOnClickListener {
            if (!documentReady) return@setOnClickListener
            toggleTocPanel()
        }

        tocOverlay.setOnClickListener {
            closeTocPanel()
        }

        btnAnnotations.setOnClickListener {
            if (!documentReady) return@setOnClickListener
            if (isTocOpen) closeTocPanel(animate = false)
            showAnnotationsPanel()
        }

        btnPen.setOnClickListener {
            if (!documentReady) return@setOnClickListener
            if (isTocOpen) closeTocPanel(animate = false)
            enterDrawingMode()
        }
    }

    private fun toggleTocPanel() {
        if (isTocOpen) {
            closeTocPanel()
        } else {
            openTocPanel()
        }
    }

    private fun openTocPanel() {
        if (isTocOpen) return
        isTocOpen = true
        clearSelectionOverlays()

        // Keep topBar visible and highlight btnToc while TOC panel is open
        if (!uiVisible) {
            setBarsVisible(true, animate = false)
        }
        btnToc.setBackgroundResource(R.drawable.bg_toc_btn_active)

        if (!outlineLoaded) {
            lifecycleScope.launch {
                outlineItems = pdfDocument?.getOutline().orEmpty()
                outlineLoaded = true
                if (isTocOpen) populateTocList()
            }
        }
        populateTocList()

        tocOverlay.animate().cancel()
        tocPanel.animate().cancel()
        tocOverlay.alpha = 0f
        tocPanel.translationY = -14f * resources.displayMetrics.density
        tocOverlay.visibility = View.VISIBLE
        tocOverlay.animate().alpha(1f).setDuration(160).withEndAction(null).start()
        tocPanel.animate().translationY(0f).setDuration(180).start()
    }

    private fun closeTocPanel(animate: Boolean = true) {
        if (!isTocOpen) return
        isTocOpen = false

        val tv = TypedValue()
        if (theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)) {
            btnToc.setBackgroundResource(tv.resourceId)
        } else {
            btnToc.background = null
        }

        tocOverlay.animate().cancel()
        tocPanel.animate().cancel()
        if (!animate) {
            tocOverlay.visibility = View.GONE
            tocOverlay.alpha = 0f
            return
        }
        tocOverlay.animate()
            .alpha(0f)
            .setDuration(130)
            .withEndAction {
                tocOverlay.visibility = View.GONE
            }
            .start()
    }

    private fun findActiveOutlineIndex(currentPage: Int): Int {
        var activeIdx = -1
        for (i in outlineItems.indices) {
            val p = outlineItems[i].page
            if (p in 0..currentPage) {
                activeIdx = i
            } else if (p > currentPage) {
                break
            }
        }
        return activeIdx
    }

    private fun populateTocList() {
        if (outlineItems.isEmpty()) {
            tocList.visibility = View.GONE
            tocEmpty.visibility = View.VISIBLE
            return
        }
        tocEmpty.visibility = View.GONE
        tocList.visibility = View.VISIBLE

        val activeIndex = findActiveOutlineIndex(getCurrentReaderPage())
        tocList.adapter = TocAdapter(outlineItems, activeIndex) { item ->
            if (item.page >= 0) {
                applyPageToCurrentView(item.page)
                saveBookmark(item.page)
                closeTocPanel()
            }
        }

        if (activeIndex >= 0) {
            val offsetPx = (48 * resources.displayMetrics.density).toInt()
            (tocList.layoutManager as? LinearLayoutManager)
                ?.scrollToPositionWithOffset(activeIndex, offsetPx)
        }
    }

    private inner class TocAdapter(
        private val items: List<PdfDocument.OutlineItem>,
        private val activeIndex: Int,
        private val onItemClick: (PdfDocument.OutlineItem) -> Unit
    ) : RecyclerView.Adapter<TocAdapter.VH>() {

        private val density = resources.displayMetrics.density
        private val baseStartPad = (14 * density).toInt()
        private val indentStep = (18 * density).toInt()
        private val endPad = (14 * density).toInt()
        private val verticalPad = (10 * density).toInt()

        inner class VH(view: View) : RecyclerView.ViewHolder(view) {
            val row: View = view.findViewById(R.id.tocRow)
            val title: TextView = view.findViewById(R.id.tocTitle)
            val page: TextView = view.findViewById(R.id.tocPage)
        }

        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_toc, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            val isActive = position == activeIndex
            val startPad = baseStartPad + item.level.coerceIn(0, 4) * indentStep

            holder.row.setBackgroundResource(
                if (isActive) R.drawable.bg_toc_item_active else R.drawable.bg_toc_item_ripple
            )
            holder.row.setPaddingRelative(startPad, verticalPad, endPad, verticalPad)

            holder.title.text = item.title
            holder.title.setTypeface(null, if (isActive) Typeface.BOLD else Typeface.NORMAL)

            if (item.page >= 0) {
                holder.page.text = (item.page + 1).toString()
                holder.page.visibility = View.VISIBLE
            } else {
                holder.page.visibility = View.GONE
            }

            holder.row.isEnabled = item.page >= 0
            holder.row.alpha = if (item.page >= 0) 1f else 0.55f
            holder.row.setOnClickListener { onItemClick(item) }
        }
    }

    private fun showGoToPageDialog() {
        val pageCount = pdfDocument?.pageCount ?: return
        if (pageCount <= 0) return

        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            val current = (getCurrentReaderPage() + 1).toString()
            setText(current)
            setSelection(current.length)
            hint = getString(R.string.go_to_page_hint, pageCount)
        }

        val horizontal = (resources.displayMetrics.density * 24).toInt()
        val vertical = (resources.displayMetrics.density * 12).toInt()
        input.setPadding(horizontal, vertical, horizontal, vertical)

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.go_to_page_title)
            .setView(input)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.go_to_page_confirm, null)
            .create()

        dialog.setOnShowListener {
            val positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            positive.setOnClickListener {
                val targetOneBased = input.text?.toString()?.trim()?.toIntOrNull()
                if (targetOneBased == null || targetOneBased < 1 || targetOneBased > pageCount) {
                    input.error = getString(R.string.go_to_page_invalid)
                    return@setOnClickListener
                }
                val targetPage = targetOneBased - 1
                applyPageToCurrentView(targetPage)
                saveBookmark(targetPage)
                dialog.dismiss()
            }
        }

        dialog.show()
    }

    private fun toggleUi() {
        setBarsVisible(!uiVisible, animate = true)
    }

    private fun setBarsVisible(visible: Boolean, animate: Boolean = true) {
        uiVisible = visible
        topBar.animate().cancel()
        bottomBar.animate().cancel()
        if (!animate) {
            val vis = if (visible) View.VISIBLE else View.GONE
            topBar.alpha = if (visible) 1f else 0f
            bottomBar.alpha = if (visible) 1f else 0f
            topBar.visibility = vis
            bottomBar.visibility = vis
            return
        }
        if (visible) {
            topBar.visibility = View.VISIBLE
            bottomBar.visibility = View.VISIBLE
            topBar.animate().alpha(1f).setDuration(150).withEndAction(null).start()
            bottomBar.animate().alpha(1f).setDuration(150).withEndAction(null).start()
        } else {
            topBar.animate().alpha(0f).setDuration(150).withEndAction {
                topBar.visibility = View.GONE
            }.start()
            bottomBar.animate().alpha(0f).setDuration(150).withEndAction {
                bottomBar.visibility = View.GONE
            }.start()
        }
    }

    private fun updateDarkModeIcon() {
        val isDark = settingsStore.darkMode
        btnDark.setImageResource(if (isDark) R.drawable.ic_light_mode else R.drawable.ic_dark_mode)
    }

    private fun updateReadingModeIcon() {
        val isBook = currentMode == SettingsStore.DISPLAY_MODE_BOOK
        btnMode.setImageResource(if (isBook) R.drawable.ic_mode_vertical else R.drawable.ic_mode_book)
        btnMode.contentDescription = getString(
            if (isBook) R.string.switch_to_vertical_mode else R.string.switch_to_book_mode
        )
    }

    private fun updateBookmarkIcon(currentPage: Int) {
        val isBookmarked = savedBookmarkPage == currentPage
        btnBookmark.setImageResource(
            if (isBookmarked) R.drawable.ic_bookmark else R.drawable.ic_bookmark_outline
        )
        val tintAttr = if (isBookmarked) com.google.android.material.R.attr.colorPrimary else com.google.android.material.R.attr.colorOnSurface
        val tv = TypedValue()
        if (theme.resolveAttribute(tintAttr, tv, true)) {
            btnBookmark.imageTintList = ColorStateList.valueOf(tv.data)
        }
    }

    private fun showSelectionActions(page: Int, quads: FloatArray, text: String) {
        if (quads.isEmpty()) {
            clearSelectionOverlays()
            return
        }
        dismissSelectionPopup()

        val toolbarView = LayoutInflater.from(this).inflate(R.layout.selection_toolbar, null)
        val popup = PopupWindow(
            toolbarView,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            false // non-focusable so touches reach selection handles smoothly
        )
        // Keep isOutsideTouchable = false so touching the start/end handles drags them
        // instead of prematurely dismissing the popup and clearing the selection.
        popup.isOutsideTouchable = false
        popup.elevation = 12f * resources.displayMetrics.density

        val btnDefine = toolbarView.findViewById<View>(R.id.btnDefine)
        val dividerDefine = toolbarView.findViewById<View>(R.id.dividerDefine)
        val showDefine = DictionaryRepository.isSingleWord(text)
        btnDefine.visibility = if (showDefine) View.VISIBLE else View.GONE
        dividerDefine.visibility = if (showDefine) View.VISIBLE else View.GONE

        btnDefine.setOnClickListener {
            dismissSelectionPopup()
            showDictionarySheet(page, quads, text)
        }
        toolbarView.findViewById<View>(R.id.btnCopy).setOnClickListener {
            copyToClipboard(text)
            clearSelectionOverlays()
        }
        toolbarView.findViewById<View>(R.id.btnHighlight).setOnClickListener {
            applyHighlight(page, quads, text)
            clearSelectionOverlays()
        }

        selectionPopup = popup

        // Position the popup above the selection bounds
        val bounds = if (currentMode == SettingsStore.DISPLAY_MODE_BOOK) {
            bookView?.getSelectionScreenBounds()
        } else {
            verticalView?.getSelectionScreenBounds()
        }

        toolbarView.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val popupW = toolbarView.measuredWidth
        val popupH = toolbarView.measuredHeight
        val density = resources.displayMetrics.density
        val margin = (10 * density).toInt()
        val handleClearance = (26 * density).toInt()

        if (bounds != null) {
            val anchorView = (bookView ?: verticalView) as View
            val loc = IntArray(2)
            anchorView.getLocationOnScreen(loc)

            val centerX = loc[0] + ((bounds.left + bounds.right) / 2f).toInt()
            val topY = loc[1] + bounds.top.toInt()

            var x = centerX - popupW / 2
            var y = topY - popupH - margin

            val screenW = resources.displayMetrics.widthPixels
            x = x.coerceIn(margin, (screenW - popupW - margin).coerceAtLeast(margin))
            if (y < margin) {
                // Place cleanly below the teardrop handles when selection is near top of screen
                y = loc[1] + bounds.bottom.toInt() + handleClearance
            }

            popup.showAtLocation(anchorView, Gravity.NO_GRAVITY, x, y)
        } else {
            popup.showAtLocation(container, Gravity.TOP or Gravity.CENTER_HORIZONTAL, 0, margin + (56 * density).toInt())
        }
    }

    private fun showDictionarySheet(page: Int, quads: FloatArray, selectedText: String) {
        val word = DictionaryRepository.normalizeWord(selectedText)
        if (word.isBlank()) {
            clearSelectionOverlays()
            return
        }

        val dialog = BottomSheetDialog(this)
        val view = LayoutInflater.from(this).inflate(R.layout.sheet_dictionary, null)
        dialog.setContentView(view)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true

        val dictWord = view.findViewById<TextView>(R.id.dictWord)
        val dictLemma = view.findViewById<TextView>(R.id.dictLemma)
        val dictLangToggle = view.findViewById<TextView>(R.id.dictLangToggle)
        val dictMetaRow = view.findViewById<View>(R.id.dictMetaRow)
        val dictPos = view.findViewById<TextView>(R.id.dictPos)
        val dictPhonetic = view.findViewById<TextView>(R.id.dictPhonetic)
        val dictSource = view.findViewById<TextView>(R.id.dictSource)
        val dictInflectionNote = view.findViewById<TextView>(R.id.dictInflectionNote)
        val dictLoading = view.findViewById<View>(R.id.dictLoading)
        val dictErrorContainer = view.findViewById<View>(R.id.dictErrorContainer)
        val dictErrorText = view.findViewById<TextView>(R.id.dictErrorText)
        val dictRetryBtn = view.findViewById<View>(R.id.dictRetryBtn)
        val dictScroll = view.findViewById<View>(R.id.dictScroll)
        val dictSensesContainer = view.findViewById<LinearLayout>(R.id.dictSensesContainer)
        val dictBtnCopy = view.findViewById<View>(R.id.dictBtnCopy)
        val dictBtnHighlight = view.findViewById<View>(R.id.dictBtnHighlight)
        val dictOfflineStatus = view.findViewById<TextView>(R.id.dictOfflineStatus)
        val dictOfflineAction = view.findViewById<TextView>(R.id.dictOfflineAction)
        val dictOfflineProgress = view.findViewById<ProgressBar>(R.id.dictOfflineProgress)

        dictWord.text = word

        var currentPref = settingsStore.dictionaryLanguage
        var activeResolvedLang = if (currentPref == SettingsStore.DICT_LANG_EN) {
            SettingsStore.DICT_LANG_EN
        } else {
            SettingsStore.DICT_LANG_PT
        }
        var lookupJob: Job? = null
        var downloadJob: Job? = null

        fun updateLangLabel() {
            dictLangToggle.text = when (currentPref) {
                SettingsStore.DICT_LANG_PT -> getString(R.string.dict_lang_pt)
                SettingsStore.DICT_LANG_EN -> getString(R.string.dict_lang_en)
                else -> getString(R.string.dict_lang_auto)
            }
        }

        fun updateOfflineFooter() {
            val lang = activeResolvedLang
            val langLabel = lang.uppercase()
            val installed = dictionaryRepository.offlineManager.isInstalled(lang)
            if (downloadJob?.isActive == true) {
                dictOfflineAction.visibility = View.GONE
                dictOfflineProgress.visibility = View.VISIBLE
                return
            }
            dictOfflineProgress.visibility = View.GONE
            dictOfflineAction.visibility = View.VISIBLE
            if (installed) {
                val sizeMb = dictionaryRepository.offlineManager.getInstalledSizeMb(lang) ?: 0f
                dictOfflineStatus.text = getString(R.string.dict_offline_installed, langLabel, sizeMb)
                dictOfflineAction.text = getString(R.string.dict_offline_remove)
            } else {
                dictOfflineStatus.text = getString(R.string.dict_offline_available, langLabel)
                dictOfflineAction.text = getString(R.string.dict_offline_download)
            }
        }

        fun renderEntry(entry: DictionaryEntry) {
            activeResolvedLang = entry.language
            updateOfflineFooter()

            dictLoading.visibility = View.GONE
            dictErrorContainer.visibility = View.GONE
            dictScroll.visibility = View.VISIBLE

            if (!entry.lemma.equals(entry.query, ignoreCase = true)) {
                dictLemma.text = "→ ${entry.lemma}"
                dictLemma.visibility = View.VISIBLE
            } else {
                dictLemma.visibility = View.GONE
            }

            val hasPos = !entry.partOfSpeech.isNullOrBlank()
            val hasPhonetic = !entry.phonetic.isNullOrBlank()
            dictPos.text = entry.partOfSpeech.orEmpty()
            dictPos.visibility = if (hasPos) View.VISIBLE else View.GONE
            dictPhonetic.text = entry.phonetic.orEmpty()
            dictPhonetic.visibility = if (hasPhonetic) View.VISIBLE else View.GONE
            dictSource.text = when (entry.source) {
                DictionarySource.OFFLINE -> getString(R.string.dict_source_offline)
                DictionarySource.CACHE -> getString(R.string.dict_source_cache)
                DictionarySource.ONLINE -> getString(R.string.dict_source_online)
            }
            dictMetaRow.visibility = View.VISIBLE

            if (!entry.inflectionNote.isNullOrBlank()) {
                dictInflectionNote.text = entry.inflectionNote
                dictInflectionNote.visibility = View.VISIBLE
            } else {
                dictInflectionNote.visibility = View.GONE
            }

            dictSensesContainer.removeAllViews()
            val density = resources.displayMetrics.density
            val onSurfaceTv = TypedValue()
            theme.resolveAttribute(com.google.android.material.R.attr.colorOnSurface, onSurfaceTv, true)
            val onSurfaceVarTv = TypedValue()
            theme.resolveAttribute(com.google.android.material.R.attr.colorOnSurfaceVariant, onSurfaceVarTv, true)

            entry.senses.forEachIndexed { idx, sense ->
                val defTv = TextView(this).apply {
                    text = "${idx + 1}. ${sense.definition}"
                    textSize = 15f
                    setTextColor(onSurfaceTv.data)
                    setLineSpacing(3f * density, 1f)
                    setPadding(0, if (idx == 0) 0 else (10 * density).toInt(), 0, 0)
                }
                dictSensesContainer.addView(defTv)

                if (!sense.example.isNullOrBlank()) {
                    val exTv = TextView(this).apply {
                        text = "“${sense.example}”"
                        textSize = 13.5f
                        setTypeface(null, Typeface.ITALIC)
                        setTextColor(onSurfaceVarTv.data)
                        setPadding((14 * density).toInt(), (3 * density).toInt(), 0, 0)
                    }
                    dictSensesContainer.addView(exTv)
                }
            }
        }

        fun performLookup() {
            lookupJob?.cancel()
            dictLoading.visibility = View.VISIBLE
            dictScroll.visibility = View.GONE
            dictErrorContainer.visibility = View.GONE
            dictMetaRow.visibility = View.GONE
            dictLemma.visibility = View.GONE
            dictInflectionNote.visibility = View.GONE

            lookupJob = lifecycleScope.launch {
                val contextSample = try {
                    // Sample a small block of text on the current page to improve Auto PT/EN detection
                    val size = pdfDocument?.getPageSize(page)
                    if (size != null) {
                        pdfDocument?.copySelectionText(page, 0f, 0f, size.first, size.second * 0.35f, PdfDocument.SELECT_LINES)
                            ?.take(400) ?: ""
                    } else ""
                } catch (_: Exception) { "" }

                when (val result = dictionaryRepository.lookup(word, currentPref, contextSample)) {
                    is DictionaryLookupResult.Found -> renderEntry(result.entry)
                    is DictionaryLookupResult.NoConnection -> {
                        dictLoading.visibility = View.GONE
                        dictErrorContainer.visibility = View.VISIBLE
                        dictErrorText.text = getString(R.string.dictionary_no_connection)
                        dictRetryBtn.visibility = View.VISIBLE
                        updateOfflineFooter()
                    }
                    is DictionaryLookupResult.NotFound -> {
                        dictLoading.visibility = View.GONE
                        dictErrorContainer.visibility = View.VISIBLE
                        dictErrorText.text = getString(R.string.dictionary_not_found, word)
                        dictRetryBtn.visibility = View.GONE
                        if (result.triedLanguages.isNotEmpty()) {
                            activeResolvedLang = result.triedLanguages.first()
                        }
                        updateOfflineFooter()
                    }
                }
            }
        }

        dictLangToggle.setOnClickListener {
            currentPref = when (currentPref) {
                SettingsStore.DICT_LANG_AUTO -> SettingsStore.DICT_LANG_PT
                SettingsStore.DICT_LANG_PT -> SettingsStore.DICT_LANG_EN
                else -> SettingsStore.DICT_LANG_AUTO
            }
            settingsStore.dictionaryLanguage = currentPref
            if (currentPref != SettingsStore.DICT_LANG_AUTO) {
                activeResolvedLang = currentPref
            }
            updateLangLabel()
            updateOfflineFooter()
            performLookup()
        }

        dictRetryBtn.setOnClickListener { performLookup() }

        dictBtnCopy.setOnClickListener {
            copyToClipboard(selectedText)
            dialog.dismiss()
        }

        dictBtnHighlight.setOnClickListener {
            applyHighlight(page, quads, selectedText)
            dialog.dismiss()
        }

        dictOfflineAction.setOnClickListener {
            val lang = activeResolvedLang
            val langLabel = lang.uppercase()
            if (dictionaryRepository.offlineManager.isInstalled(lang)) {
                dictionaryRepository.offlineManager.deletePack(lang)
                Toast.makeText(this, R.string.dict_offline_removed, Toast.LENGTH_SHORT).show()
                updateOfflineFooter()
            } else {
                downloadJob?.cancel()
                dictOfflineProgress.progress = 0
                dictOfflineProgress.visibility = View.VISIBLE
                dictOfflineAction.visibility = View.GONE
                dictOfflineStatus.text = getString(R.string.dict_offline_downloading, langLabel, 0)
                downloadJob = lifecycleScope.launch {
                    val res = dictionaryRepository.offlineManager.downloadPack(lang) { pct ->
                        runOnUiThread {
                            dictOfflineProgress.progress = pct
                            dictOfflineStatus.text = getString(R.string.dict_offline_downloading, langLabel, pct)
                        }
                    }
                    if (res.isSuccess) {
                        Toast.makeText(
                            this@ReaderActivity,
                            getString(R.string.dict_offline_downloaded, langLabel),
                            Toast.LENGTH_SHORT
                        ).show()
                        updateOfflineFooter()
                        performLookup()
                    } else {
                        Toast.makeText(
                            this@ReaderActivity,
                            getString(R.string.dict_offline_download_failed, langLabel),
                            Toast.LENGTH_SHORT
                        ).show()
                        updateOfflineFooter()
                    }
                }
            }
        }

        dialog.setOnDismissListener {
            lookupJob?.cancel()
            downloadJob?.cancel()
            clearSelectionOverlays()
        }

        updateLangLabel()
        updateOfflineFooter()
        dialog.show()
        performLookup()
    }

    private fun dismissSelectionPopup() {
        try { selectionPopup?.dismiss() } catch (_: Exception) {}
        selectionPopup = null
    }

    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(ClipboardManager::class.java)
        if (clipboard != null) {
            val clip = ClipData.newPlainText("pdf-selection", text)
            clipboard.setPrimaryClip(clip)
            Toast.makeText(this, R.string.selection_copied, Toast.LENGTH_SHORT).show()
        }
    }

    private fun applyHighlight(page: Int, quads: FloatArray, text: String = "") {
        val doc = pdfDocument ?: return
        val uri = intent.data?.toString() ?: return
        val highlightColor = ContextCompat.getColor(this, R.color.highlight_color)
        val opacity = 0.35f
        lifecycleScope.launch {
            val ok = doc.addMarkupAnnotation(page, PdfDocument.ANNOT_HIGHLIGHT, quads, highlightColor, opacity)
            if (ok) {
                // Save the PDF to persist the annotation
                doc.saveDocument()
                // Store metadata for the annotations panel
                val snippet = text.take(150).ifBlank { "Highlight" }
                annotationStore.addAnnotation(uri, AnnotationStore.AnnotationEntry(
                    page = page,
                    type = PdfDocument.ANNOT_HIGHLIGHT,
                    textSnippet = snippet,
                    quads = quads
                ))
                if (currentMode == SettingsStore.DISPLAY_MODE_BOOK) {
                    bookView?.invalidatePage(page)
                } else {
                    verticalView?.invalidatePage(page)
                }
            }
        }
    }

    private fun showAnnotationsPanel() {
        val uri = intent.data?.toString() ?: return
        val dialog = BottomSheetDialog(this)
        val view = LayoutInflater.from(this).inflate(R.layout.sheet_annotations, null)
        dialog.setContentView(view)

        val bookmarkSection = view.findViewById<View>(R.id.bookmarkSection)
        val bookmarkItem = view.findViewById<View>(R.id.bookmarkItem)
        val bookmarkText = view.findViewById<TextView>(R.id.bookmarkText)
        val highlightsHeader = view.findViewById<View>(R.id.highlightsHeader)
        val highlightsList = view.findViewById<RecyclerView>(R.id.highlightsList)
        val emptyState = view.findViewById<View>(R.id.emptyState)

        // Bookmark section
        val bookmark = bookmarkStore.load(uri)
        if (bookmark != null) {
            bookmarkSection.visibility = View.VISIBLE
            bookmarkText.text = getString(R.string.annotations_page_format, bookmark.pageNumber + 1)
            bookmarkItem.setOnClickListener {
                applyPageToCurrentView(bookmark.pageNumber)
                dialog.dismiss()
            }
        }

        // Highlights section
        val annotations = annotationStore.loadAnnotations(uri)
        if (annotations.isNotEmpty()) {
            highlightsHeader.visibility = View.VISIBLE
            val adapter = AnnotationAdapter(
                annotations.toMutableList(),
                { entry ->
                    applyPageToCurrentView(entry.page)
                    dialog.dismiss()
                }
            )
            highlightsList.layoutManager = LinearLayoutManager(this)
            highlightsList.adapter = adapter
            ItemTouchHelper(SwipeToDeleteCallback(adapter, dialog, uri)).attachToRecyclerView(highlightsList)
        } else if (bookmark == null) {
            emptyState.visibility = View.VISIBLE
        }

        dialog.show()
    }

    private fun confirmDeleteHighlight(onConfirm: () -> Unit, onCancel: () -> Unit) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.delete_highlight_title)
            .setMessage(R.string.delete_highlight_message)
            .setNegativeButton(android.R.string.cancel) { dialog, _ ->
                dialog.dismiss()
                onCancel()
            }
            .setOnCancelListener {
                onCancel()
            }
            .setPositiveButton(R.string.delete_highlight_confirm) { dialog, _ ->
                dialog.dismiss()
                onConfirm()
            }
            .show()
    }

    private fun deleteHighlight(
        uri: String,
        index: Int,
        entry: AnnotationStore.AnnotationEntry,
        onSuccess: () -> Unit,
        onFailure: () -> Unit
    ) {
        val doc = pdfDocument ?: return
        lifecycleScope.launch {
            val deleted = if (entry.type == PdfDocument.ANNOT_INK) {
                doc.deleteInkAnnotation(entry.page, entry.inkPoints)
            } else {
                doc.deleteMarkupAnnotation(entry.page, entry.type, entry.quads)
            }
            val saved = deleted && doc.saveDocument()
            if (deleted && saved) {
                annotationStore.removeAnnotation(uri, index)
                if (currentMode == SettingsStore.DISPLAY_MODE_BOOK) {
                    bookView?.invalidatePage(entry.page)
                } else {
                    verticalView?.invalidatePage(entry.page)
                }
                onSuccess()
            } else {
                Toast.makeText(
                    this@ReaderActivity,
                    R.string.delete_highlight_failed,
                    Toast.LENGTH_SHORT
                ).show()
                onFailure()
            }
        }
    }

    private inner class AnnotationAdapter(
        private val items: MutableList<AnnotationStore.AnnotationEntry>,
        private val onClick: (AnnotationStore.AnnotationEntry) -> Unit
    ) : RecyclerView.Adapter<AnnotationAdapter.VH>() {

        inner class VH(view: View) : RecyclerView.ViewHolder(view) {
            val page: TextView = view.findViewById(R.id.annotPage)
            val text: TextView = view.findViewById(R.id.annotText)
        }

        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_annotation, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val entry = items[position]
            holder.page.text = getString(R.string.annotations_page_format, entry.page + 1)
            holder.text.text = if (entry.type == PdfDocument.ANNOT_INK) {
                getString(R.string.ink_annotation_label)
            } else {
                entry.textSnippet
            }
            holder.itemView.setOnClickListener { onClick(entry) }
        }

        override fun getItemCount() = items.size

        fun removeAt(position: Int): AnnotationStore.AnnotationEntry? {
            if (position !in items.indices) return null
            val removed = items.removeAt(position)
            notifyItemRemoved(position)
            return removed
        }

        fun restoreItem(position: Int, entry: AnnotationStore.AnnotationEntry) {
            val insertAt = position.coerceIn(0, items.size)
            items.add(insertAt, entry)
            notifyItemInserted(insertAt)
        }

        fun getItem(position: Int): AnnotationStore.AnnotationEntry? = items.getOrNull(position)
    }

    private inner class SwipeToDeleteCallback(
        private val adapter: AnnotationAdapter,
        private val dialog: BottomSheetDialog,
        private val uri: String
    ) : ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.LEFT) {

        override fun onMove(
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder,
            target: RecyclerView.ViewHolder
        ): Boolean = false

        override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
            val position = viewHolder.bindingAdapterPosition
            if (position == RecyclerView.NO_POSITION) return
            val entry = adapter.getItem(position) ?: return
            val removed = adapter.removeAt(position) ?: return
            confirmDeleteHighlight(
                onConfirm = {
                    deleteHighlight(
                        uri = uri,
                        index = position,
                        entry = entry,
                        onSuccess = {
                            dialog.dismiss()
                            showAnnotationsPanel()
                        },
                        onFailure = {
                            adapter.restoreItem(position, removed)
                        }
                    )
                },
                onCancel = {
                    adapter.restoreItem(position, removed)
                }
            )
        }

        override fun onChildDraw(
            c: android.graphics.Canvas,
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder,
            dX: Float,
            dY: Float,
            actionState: Int,
            isCurrentlyActive: Boolean
        ) {
            val itemView = viewHolder.itemView
            val background = ColorDrawable(ContextCompat.getColor(this@ReaderActivity, R.color.swipe_delete_red))
            val icon = ContextCompat.getDrawable(this@ReaderActivity, android.R.drawable.ic_menu_delete) ?: return
            val iconMargin = (itemView.height - icon.intrinsicHeight) / 2
            val iconTop = itemView.top + iconMargin
            val iconBottom = iconTop + icon.intrinsicHeight

            if (dX < 0) {
                background.setBounds(itemView.right + dX.toInt(), itemView.top, itemView.right, itemView.bottom)
                background.draw(c)
                val iconLeft = itemView.right - iconMargin - icon.intrinsicWidth
                val iconRight = itemView.right - iconMargin
                icon.setBounds(iconLeft, iconTop, iconRight, iconBottom)
                icon.draw(c)
            }

            super.onChildDraw(c, recyclerView, viewHolder, dX, dY, actionState, isCurrentlyActive)
        }
    }

    private fun clearSelectionOverlays() {
        dismissSelectionPopup()
        bookView?.clearSelection(notifyListener = false)
        verticalView?.clearSelection(notifyListener = false)
    }

    private fun updatePageIndicator(page: Int = -1) {
        val pc = pdfDocument?.pageCount ?: 0
        val cp = if (page >= 0) page else (bookView?.currentPage ?: verticalView?.getCurrentPage() ?: 0)
        pageIndicator.text = getString(R.string.page_indicator_format, cp + 1, pc)
        updateBookmarkIcon(cp)
    }

    private fun saveBookmark(pageOverride: Int? = null) {
        if (!documentReady) return
        val uri = intent.data?.toString() ?: return
        try {
            val currentPage = (pageOverride ?: when (currentMode) {
                SettingsStore.DISPLAY_MODE_BOOK -> bookView?.currentPage ?: 0
                else -> verticalView?.getCurrentPage() ?: 0
            }).coerceAtLeast(0)
            val bm = BookmarkStore.Bookmark(
                uri = uri,
                title = documentTitle,
                pageNumber = currentPage,
                scrollY = 0f,
                displayMode = currentMode,
                totalPages = pdfDocument?.pageCount ?: 1,
                customTitle = hasCustomTitle
            )
            bookmarkStore.save(bm)
        } catch (_: Exception) {
            // Prevent crash in edge cases
        }
    }

    override fun onPause() {
        super.onPause()
        saveBookmark()
    }

    override fun onDestroy() {
        super.onDestroy()
        dismissSelectionPopup()
        // Cancel all render coroutines first
        try { verticalView?.cleanup() } catch (_: Exception) {}
        try { bookView?.cleanup() } catch (_: Exception) {}
        // Close document on background thread to avoid blocking Main
        val doc = pdfDocument
        val file = tempFile
        pdfDocument = null
        documentReady = false
        if (doc != null || file != null) {
            Thread {
                try { doc?.close() } catch (_: Exception) {}
                // Don't delete temp file — it contains saved annotations
            }.start()
        }
    }

    private fun enterDrawingMode() {
        if (isDrawingMode) return
        isDrawingMode = true
        isSavingDrawing = false

        clearSelectionOverlays()

        // Hide UI bars smoothly so the entire page (including the top) is unobstructed
        setBarsVisible(false, animate = false)

        // Disable single-finger scrolling on reader views; 2-finger zoom/pan is forwarded by InkDrawingView
        verticalView?.touchEnabled = false
        bookView?.touchEnabled = false

        val colorValues = getInkColorValues()
        val sizeValues = listOf(1.5f, 3.5f, 7.0f)
        val initialColor = colorValues.getOrElse(selectedPenColorIndex) { colorValues[0] }
        val initialSize = sizeValues.getOrElse(selectedPenSizeIndex) { sizeValues[1] }

        // Create and add the InkDrawingView overlay
        val drawView = InkDrawingView(this).apply {
            penColor = initialColor
            penSize = initialSize
            isEraserMode = false
            isDarkMode = settingsStore.darkMode
            pageNumber = getCurrentReaderPage()
            pageTransformProvider = {
                if (currentMode == SettingsStore.DISPLAY_MODE_BOOK) {
                    bookView?.getPageTransform(pageNumber)?.let { t ->
                        InkDrawingView.PageTransform(t.offsetX, t.offsetY, t.scale, t.pageWidth, t.pageHeight)
                    }
                } else {
                    verticalView?.getPageTransform(pageNumber)?.let { t ->
                        InkDrawingView.PageTransform(t.offsetX, t.offsetY, t.scale, t.pageWidth, t.pageHeight)
                    }
                }
            }
            onMultiTouchTransform = { scaleFactor, focusX, focusY, panDx, panDy ->
                if (currentMode == SettingsStore.DISPLAY_MODE_BOOK) {
                    bookView?.applyExternalTransform(scaleFactor, focusX, focusY, panDx, panDy)
                } else {
                    verticalView?.applyExternalTransform(scaleFactor, focusX, focusY, panDx, panDy)
                }
            }
            onMultiTouchEnd = {
                if (currentMode == SettingsStore.DISPLAY_MODE_BOOK) {
                    bookView?.endExternalTransform()
                } else {
                    verticalView?.endExternalTransform()
                }
            }
        }

        container.addView(drawView)
        inkDrawingView = drawView

        // Load existing ink annotations from PDF in background
        lifecycleScope.launch {
            val doc = pdfDocument ?: return@launch
            val page = drawView.pageNumber
            val flatData = doc.getInkAnnotations(page)
            if (flatData != null && flatData.isNotEmpty()) {
                val parsed = parseStrokes(flatData)
                if (isDrawingMode && inkDrawingView == drawView) {
                    drawView.setInitialStrokes(parsed)
                    // Clear ink annotations from PDF memory so they are not rendered under our editable overlay
                    doc.clearInkAnnotations(page)
                    if (currentMode == SettingsStore.DISPLAY_MODE_BOOK) {
                        bookView?.invalidatePage(page)
                    } else {
                        verticalView?.invalidatePage(page)
                    }
                }
            }
        }

        // Configure toolbar
        setupPenToolbar()
    }

    private fun exitDrawingMode() {
        if (!isDrawingMode) return
        isDrawingMode = false
        isSavingDrawing = false

        // Remove InkDrawingView overlay
        inkDrawingView?.let {
            container.removeView(it)
        }
        inkDrawingView = null

        // Re-enable touch on reader views
        verticalView?.touchEnabled = true
        bookView?.touchEnabled = true

        // Hide pen toolbar
        findViewById<View>(R.id.penToolbar).visibility = View.GONE

        // Keep top/bottom bars hidden so the topBar does not cover freshly drawn strokes near the top.
        // A single tap anywhere brings the bars back smoothly.
        setBarsVisible(false, animate = false)
    }

    private fun getInkColorValues(): List<Int> = listOf(
        ContextCompat.getColor(this, R.color.ink_black),
        ContextCompat.getColor(this, R.color.ink_red),
        ContextCompat.getColor(this, R.color.ink_blue),
        ContextCompat.getColor(this, R.color.ink_green),
        ContextCompat.getColor(this, R.color.ink_orange),
        ContextCompat.getColor(this, R.color.ink_purple)
    )

    private fun setupPenToolbar() {
        val toolbar = findViewById<View>(R.id.penToolbar)
        toolbar.visibility = View.VISIBLE

        val colorBlack = toolbar.findViewById<FrameLayout>(R.id.colorBlack)
        val colorRed = toolbar.findViewById<FrameLayout>(R.id.colorRed)
        val colorBlue = toolbar.findViewById<FrameLayout>(R.id.colorBlue)
        val colorGreen = toolbar.findViewById<FrameLayout>(R.id.colorGreen)
        val colorOrange = toolbar.findViewById<FrameLayout>(R.id.colorOrange)
        val colorPurple = toolbar.findViewById<FrameLayout>(R.id.colorPurple)

        val dotViews = listOf(
            toolbar.findViewById<View>(R.id.dotBlack),
            toolbar.findViewById<View>(R.id.dotRed),
            toolbar.findViewById<View>(R.id.dotBlue),
            toolbar.findViewById<View>(R.id.dotGreen),
            toolbar.findViewById<View>(R.id.dotOrange),
            toolbar.findViewById<View>(R.id.dotPurple)
        )

        val sizeThin = toolbar.findViewById<ImageButton>(R.id.sizeThin)
        val sizeMedium = toolbar.findViewById<ImageButton>(R.id.sizeMedium)
        val sizeThick = toolbar.findViewById<ImageButton>(R.id.sizeThick)

        val btnUndo = toolbar.findViewById<ImageButton>(R.id.btnUndo)
        val btnRedo = toolbar.findViewById<ImageButton>(R.id.btnRedo)
        val btnEraser = toolbar.findViewById<ImageButton>(R.id.btnEraser)
        val btnDone = toolbar.findViewById<ImageButton>(R.id.btnDone)

        val isDark = settingsStore.darkMode
        val colors = listOf(colorBlack, colorRed, colorBlue, colorGreen, colorOrange, colorPurple)
        val colorValues = getInkColorValues()

        // Tint each color dot with its WYSIWYG display color (adapts for Dark Mode)
        for (i in dotViews.indices) {
            val displayColor = InkDrawingView.toDisplayColor(colorValues[i], isDark)
            dotViews[i].backgroundTintList = ColorStateList.valueOf(displayColor)
        }

        val sizes = listOf(sizeThin, sizeMedium, sizeThick)
        val sizeValues = listOf(1.5f, 3.5f, 7.0f) // in PDF points
        val sizeDotDp = listOf(6, 11, 16)

        fun updateSizeDotDrawables(pdfColor: Int) {
            val displayColor = InkDrawingView.toDisplayColor(pdfColor, isDark)
            val density = resources.displayMetrics.density
            val sizePx = (36 * density).toInt().coerceAtLeast(1)
            for (i in sizes.indices) {
                val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
                val canvas = android.graphics.Canvas(bitmap)
                val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    color = displayColor
                    style = android.graphics.Paint.Style.FILL
                }
                canvas.drawCircle(sizePx / 2f, sizePx / 2f, (sizeDotDp[i] / 2f) * density, p)
                sizes[i].setImageDrawable(android.graphics.drawable.BitmapDrawable(resources, bitmap))
            }
        }

        fun updateSelectedColor(index: Int) {
            for (i in colors.indices) {
                colors[i].setBackgroundResource(if (i == index) R.drawable.bg_color_dot_selected else 0)
            }
        }

        fun updateSelectedSize(index: Int) {
            for (i in sizes.indices) {
                sizes[i].setBackgroundResource(if (i == index) R.drawable.bg_color_dot_selected else 0)
            }
        }

        fun updateHistoryButtons() {
            val canUndo = inkDrawingView?.canUndo() == true
            val canRedo = inkDrawingView?.canRedo() == true
            btnUndo.isEnabled = canUndo
            btnUndo.alpha = if (canUndo) 1f else 0.32f
            btnRedo.isEnabled = canRedo
            btnRedo.alpha = if (canRedo) 1f else 0.32f
        }

        inkDrawingView?.onHistoryChanged = { updateHistoryButtons() }
        updateHistoryButtons()

        for (i in colors.indices) {
            val layout = colors[i]
            val value = colorValues[i]
            layout.setOnClickListener {
                selectedPenColorIndex = i
                inkDrawingView?.penColor = value
                inkDrawingView?.isEraserMode = false
                btnEraser.isSelected = false
                btnEraser.setBackgroundResource(0)
                updateSelectedColor(i)
                updateSelectedSize(selectedPenSizeIndex)
                updateSizeDotDrawables(value)
            }
        }

        for (i in sizes.indices) {
            val btn = sizes[i]
            val value = sizeValues[i]
            btn.setOnClickListener {
                selectedPenSizeIndex = i
                inkDrawingView?.penSize = value
                inkDrawingView?.isEraserMode = false
                btnEraser.isSelected = false
                btnEraser.setBackgroundResource(0)
                updateSelectedColor(selectedPenColorIndex)
                updateSelectedSize(i)
            }
        }

        // Apply remembered color & size
        btnEraser.isSelected = false
        btnEraser.setBackgroundResource(0)
        updateSelectedColor(selectedPenColorIndex)
        updateSelectedSize(selectedPenSizeIndex)
        updateSizeDotDrawables(colorValues[selectedPenColorIndex])

        btnUndo.setOnClickListener {
            inkDrawingView?.undo()
        }

        btnRedo.setOnClickListener {
            inkDrawingView?.redo()
        }

        btnEraser.setOnClickListener {
            val eraserOn = !(inkDrawingView?.isEraserMode ?: false)
            inkDrawingView?.isEraserMode = eraserOn
            btnEraser.isSelected = eraserOn
            btnEraser.setBackgroundResource(if (eraserOn) R.drawable.bg_tool_active else 0)

            if (eraserOn) {
                for (c in colors) c.background = null
                for (s in sizes) s.background = null
            } else {
                // Restore previously chosen color & size instead of resetting to black/medium
                inkDrawingView?.penColor = colorValues[selectedPenColorIndex]
                inkDrawingView?.penSize = sizeValues[selectedPenSizeIndex]
                updateSelectedColor(selectedPenColorIndex)
                updateSelectedSize(selectedPenSizeIndex)
            }
        }

        btnDone.setOnClickListener {
            saveDrawingAndExit()
        }
    }

    private fun saveDrawingAndExit() {
        if (isSavingDrawing) return
        val drawView = inkDrawingView ?: run {
            exitDrawingMode()
            return
        }
        isSavingDrawing = true

        val strokes = drawView.getStrokes().toList()
        val page = drawView.pageNumber

        lifecycleScope.launch {
            val doc = pdfDocument
            if (doc == null) {
                exitDrawingMode()
                return@launch
            }

            // Clear existing ink annotations on this page first
            doc.clearInkAnnotations(page)

            var allOk = true
            if (strokes.isNotEmpty()) {
                // Group strokes by color and width to write them
                val groups = strokes.groupBy { Pair(it.color, it.width) }
                for ((key, strokeGroup) in groups) {
                    val color = key.first
                    val width = key.second
                    val totalPointsCount = strokeGroup.sumOf { it.points.size }
                    if (totalPointsCount == 0) continue

                    val pointsArray = FloatArray(totalPointsCount * 2)
                    val strokeLengthsArray = IntArray(strokeGroup.size)

                    var pIdx = 0
                    for (sIdx in strokeGroup.indices) {
                        val stroke = strokeGroup[sIdx]
                        strokeLengthsArray[sIdx] = stroke.points.size
                        for (pt in stroke.points) {
                            pointsArray[pIdx * 2] = pt.x
                            pointsArray[pIdx * 2 + 1] = pt.y
                            pIdx++
                        }
                    }

                    val ok = doc.addInkAnnotation(
                        pageNumber = page,
                        points = pointsArray,
                        strokeLengths = strokeLengthsArray,
                        color = color,
                        opacity = 1.0f,
                        strokeWidth = width
                    )
                    if (!ok) {
                        allOk = false
                    }
                }
            }

            val saved = if (allOk) doc.saveDocument() else false
            if (!allOk || !saved) {
                Toast.makeText(this@ReaderActivity, R.string.ink_save_failed, Toast.LENGTH_SHORT).show()
            }

            // Keep InkDrawingView visible until the updated page bitmap finishes rendering to avoid flicker
            var finished = false
            val finishOnce = {
                if (!finished) {
                    finished = true
                    exitDrawingMode()
                }
            }
            if (currentMode == SettingsStore.DISPLAY_MODE_BOOK) {
                bookView?.invalidatePage(page, finishOnce) ?: finishOnce()
            } else {
                verticalView?.invalidatePage(page, finishOnce) ?: finishOnce()
            }
            // Fallback in case the page wasn't currently visible/rendered
            delay(600)
            finishOnce()
        }
    }

    private fun parseStrokes(flatData: FloatArray): List<InkDrawingView.Stroke> {
        val list = mutableListOf<InkDrawingView.Stroke>()
        var idx = 0
        while (idx + 4 < flatData.size) {
            val count = flatData[idx].toInt()
            val r = flatData[idx + 1]
            val g = flatData[idx + 2]
            val b = flatData[idx + 3]
            val width = flatData[idx + 4]
            idx += 5

            val color = Color.rgb((r * 255).toInt(), (g * 255).toInt(), (b * 255).toInt())
            val stroke = InkDrawingView.Stroke(color = color, width = width)
            for (p in 0 until count) {
                if (idx + 1 < flatData.size) {
                    val x = flatData[idx]
                    val y = flatData[idx + 1]
                    stroke.points.add(android.graphics.PointF(x, y))
                    idx += 2
                }
            }
            list.add(stroke)
        }
        return list
    }
}

