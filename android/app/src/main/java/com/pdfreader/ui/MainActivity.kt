package com.pdfreader.ui

import android.content.Intent
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.pdfreader.R
import com.pdfreader.data.BookmarkStore
import com.pdfreader.data.CoverCache
import com.pdfreader.data.SettingsStore
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var recyclerView: RecyclerView
    private lateinit var fabOpen: FloatingActionButton
    private lateinit var emptyView: TextView
    private lateinit var btnViewMode: ImageButton
    private lateinit var recentAdapter: RecentAdapter
    private var swipeTouchHelper: ItemTouchHelper? = null

    private val bookmarkStore by lazy { BookmarkStore(this) }
    private val settingsStore by lazy { SettingsStore(this) }
    private var recentList = mutableListOf<BookmarkStore.Bookmark>()
    private var libraryViewMode = SettingsStore.LIBRARY_VIEW_GRID

    private val openPdfLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let {
            // Take persistent permission so we can reopen later from the list
            try {
                contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {}
            openReader(it)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        applyTheme()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        recyclerView = findViewById(R.id.recyclerView)
        fabOpen = findViewById(R.id.fabOpen)
        emptyView = findViewById(R.id.emptyView)
        btnViewMode = findViewById(R.id.btnViewMode)

        libraryViewMode = settingsStore.libraryViewMode
        recentAdapter = RecentAdapter()
        applyLibraryViewMode()

        btnViewMode.setOnClickListener {
            libraryViewMode = if (libraryViewMode == SettingsStore.LIBRARY_VIEW_GRID) {
                SettingsStore.LIBRARY_VIEW_LIST
            } else {
                SettingsStore.LIBRARY_VIEW_GRID
            }
            settingsStore.libraryViewMode = libraryViewMode
            applyLibraryViewMode()
        }

        fabOpen.setOnClickListener {
            openPdfLauncher.launch(arrayOf("application/pdf"))
        }

        // Handle incoming PDF share / open
        if (intent.action == Intent.ACTION_VIEW && intent.data != null) {
            openReader(intent.data!!)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshList()
    }

    private fun applyTheme() {
        val dark = SettingsStore(this).darkMode
        setTheme(if (dark) R.style.Theme_PdfReader_Dark else R.style.Theme_PdfReader)
    }

    private fun computeGridSpanCount(): Int {
        val widthDp = resources.configuration.screenWidthDp
        return (widthDp / 170).coerceIn(2, 4)
    }

    private fun applyLibraryViewMode() {
        val isGrid = libraryViewMode == SettingsStore.LIBRARY_VIEW_GRID
        val density = resources.displayMetrics.density
        val padTop = (8 * density).toInt()
        val padBottom = (88 * density).toInt()

        btnViewMode.setImageResource(if (isGrid) R.drawable.ic_view_list else R.drawable.ic_view_grid)
        btnViewMode.contentDescription = getString(
            if (isGrid) R.string.switch_to_list_view else R.string.switch_to_grid_view
        )

        // Detach swipe-to-delete in grid mode, attach cleanly in list mode
        swipeTouchHelper?.attachToRecyclerView(null)
        swipeTouchHelper = null

        if (isGrid) {
            val sidePad = (10 * density).toInt()
            recyclerView.setPadding(sidePad, padTop, sidePad, padBottom)
            recyclerView.layoutManager = GridLayoutManager(this, computeGridSpanCount())
        } else {
            recyclerView.setPadding(0, padTop, 0, padBottom)
            recyclerView.layoutManager = LinearLayoutManager(this)
            val helper = ItemTouchHelper(RecentSwipeCallback(recentAdapter))
            helper.attachToRecyclerView(recyclerView)
            swipeTouchHelper = helper
        }

        // Re-bind adapter so ViewHolders inflate cleanly for the new view mode
        recyclerView.adapter = recentAdapter
    }

    private fun refreshList() {
        recentList.clear()
        recentList.addAll(bookmarkStore.getRecent())
        recentAdapter.notifyDataSetChanged()
        updateEmptyState()
    }

    private fun updateEmptyState() {
        val empty = recentList.isEmpty()
        emptyView.visibility = if (empty) View.VISIBLE else View.GONE
        recyclerView.visibility = if (empty) View.GONE else View.VISIBLE
    }

    private fun resolveDisplayTitle(bm: BookmarkStore.Bookmark): String {
        return if (bm.title.isNotBlank()) {
            bm.title.removeSuffix(".pdf")
        } else {
            try {
                val decoded = java.net.URLDecoder.decode(bm.uri, "UTF-8")
                decoded.substringAfterLast("/").removeSuffix(".pdf").ifBlank { "PDF" }
            } catch (_: Exception) { "PDF" }
        }
    }

    private fun showItemMenu(anchor: View, position: Int) {
        val item = recentList.getOrNull(position) ?: return
        val popup = PopupMenu(this, anchor)
        popup.menuInflater.inflate(R.menu.menu_recent_item, popup.menu)
        popup.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                R.id.action_rename -> {
                    showRenameDialog(position, item)
                    true
                }
                R.id.action_remove -> {
                    confirmRemoveRecent(onConfirm = { removeRecentAt(position) })
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun showRenameDialog(position: Int, item: BookmarkStore.Bookmark) {
        val currentTitle = resolveDisplayTitle(item)
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setText(currentTitle)
            setSelection(0, currentTitle.length)
            hint = getString(R.string.rename_document_hint)
            maxLines = 2
        }

        val density = resources.displayMetrics.density
        val container = FrameLayout(this).apply {
            val hPad = (24 * density).toInt()
            val vPad = (8 * density).toInt()
            setPadding(hPad, vPad, hPad, vPad)
            addView(input)
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.rename_document_title)
            .setView(container)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.rename_document_confirm, null)
            .create()

        dialog.setOnShowListener {
            val positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            positive.setOnClickListener {
                val newTitle = input.text?.toString()?.trim().orEmpty()
                if (newTitle.isEmpty()) {
                    input.error = getString(R.string.rename_document_empty)
                    return@setOnClickListener
                }
                val updated = bookmarkStore.rename(item.uri, newTitle)
                if (updated != null && position in recentList.indices && recentList[position].uri == item.uri) {
                    recentList[position] = updated
                    recentAdapter.notifyItemChanged(position)
                    Toast.makeText(this, R.string.rename_document_saved, Toast.LENGTH_SHORT).show()
                }
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun confirmRemoveRecent(onConfirm: () -> Unit, onCancel: () -> Unit = {}) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.remove_recent_title)
            .setMessage(R.string.remove_recent_message)
            .setNegativeButton(android.R.string.cancel) { dialog, _ ->
                dialog.dismiss()
                onCancel()
            }
            .setOnCancelListener { onCancel() }
            .setPositiveButton(R.string.remove_recent_confirm) { dialog, _ ->
                dialog.dismiss()
                onConfirm()
            }
            .show()
    }

    private fun removeRecentAt(position: Int) {
        val item = recentList.getOrNull(position) ?: return
        bookmarkStore.remove(item.uri)
        CoverCache.deleteCover(this, item.uri)
        recentList.removeAt(position)
        recentAdapter.notifyItemRemoved(position)
        updateEmptyState()
    }

    private fun openReader(uri: Uri) {
        val intent = Intent(this, ReaderActivity::class.java).apply {
            data = uri
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(intent)
    }

    inner class RecentAdapter : RecyclerView.Adapter<RecentAdapter.VH>() {

        private val coverCornerRadiusPx = 10f * resources.displayMetrics.density

        inner class VH(itemView: View) : RecyclerView.ViewHolder(itemView) {
            val coverFrame: FrameLayout = itemView.findViewById(R.id.itemCoverFrame)
            val cover: ImageView = itemView.findViewById(R.id.itemCover)
            val coverFallback: ImageView = itemView.findViewById(R.id.itemCoverFallback)
            val title: TextView = itemView.findViewById(R.id.itemTitle)
            val subtitle: TextView = itemView.findViewById(R.id.itemSubtitle)
            val progress: TextView = itemView.findViewById(R.id.itemProgress)
            val progressBar: ProgressBar = itemView.findViewById(R.id.itemProgressBar)
            val moreBtn: ImageButton = itemView.findViewById(R.id.itemMore)

            var boundUri: String? = null
            var coverJob: Job? = null

            init {
                coverFrame.outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, coverCornerRadiusPx)
                    }
                }
                coverFrame.clipToOutline = true
            }
        }

        override fun getItemViewType(position: Int): Int = libraryViewMode

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val layoutId = if (viewType == SettingsStore.LIBRARY_VIEW_GRID) {
                R.layout.item_recent_grid
            } else {
                R.layout.item_recent
            }
            val v = LayoutInflater.from(parent.context).inflate(layoutId, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = recentList.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val bm = recentList[position]
            holder.boundUri = bm.uri
            holder.coverJob?.cancel()

            holder.title.text = resolveDisplayTitle(bm)

            val modeStr = if (bm.displayMode == SettingsStore.DISPLAY_MODE_BOOK) {
                getString(R.string.mode_book)
            } else {
                getString(R.string.mode_vertical)
            }
            holder.subtitle.text = if (bm.totalPages > 1) {
                getString(R.string.page_total_mode_format, bm.pageNumber + 1, bm.totalPages, modeStr)
            } else {
                getString(R.string.page_mode_format, bm.pageNumber + 1, modeStr)
            }

            val progressPercent = if (bm.totalPages > 0) {
                ((bm.pageNumber + 1).toFloat() / bm.totalPages * 100f).toInt().coerceIn(0, 100)
            } else 0
            holder.progressBar.progress = progressPercent
            holder.progress.text = getString(R.string.progress_format, progressPercent)

            // Load PDF page-0 cover thumbnail (memory -> disk -> PdfRenderer)
            val cachedCover = CoverCache.getFromMemory(bm.uri)
            if (cachedCover != null) {
                holder.cover.setImageBitmap(cachedCover)
                holder.cover.alpha = 1f
                holder.cover.visibility = View.VISIBLE
                holder.coverFallback.visibility = View.GONE
            } else {
                holder.cover.setImageDrawable(null)
                holder.cover.visibility = View.INVISIBLE
                holder.coverFallback.visibility = View.VISIBLE
                holder.coverJob = lifecycleScope.launch {
                    val bmp = CoverCache.getOrCreateCover(this@MainActivity, bm.uri)
                    if (holder.boundUri == bm.uri && bmp != null && !bmp.isRecycled) {
                        holder.cover.setImageBitmap(bmp)
                        holder.cover.alpha = 0f
                        holder.cover.visibility = View.VISIBLE
                        holder.cover.animate().alpha(1f).setDuration(140).start()
                        holder.coverFallback.visibility = View.GONE
                    }
                }
            }

            holder.itemView.setOnClickListener {
                openReader(Uri.parse(bm.uri))
            }
            holder.itemView.setOnLongClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    showItemMenu(holder.moreBtn, pos)
                }
                true
            }
            holder.moreBtn.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    showItemMenu(holder.moreBtn, pos)
                }
            }
        }

        override fun onViewRecycled(holder: VH) {
            super.onViewRecycled(holder)
            holder.coverJob?.cancel()
            holder.coverJob = null
            holder.boundUri = null
        }

        fun removeAt(position: Int): BookmarkStore.Bookmark? {
            if (position !in recentList.indices) return null
            val removed = recentList.removeAt(position)
            notifyItemRemoved(position)
            updateEmptyState()
            return removed
        }

        fun restoreAt(position: Int, item: BookmarkStore.Bookmark) {
            val insertAt = position.coerceIn(0, recentList.size)
            recentList.add(insertAt, item)
            notifyItemInserted(insertAt)
            updateEmptyState()
        }
    }

    private inner class RecentSwipeCallback(
        private val adapter: RecentAdapter
    ) : ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.LEFT) {

        override fun onMove(
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder,
            target: RecyclerView.ViewHolder
        ): Boolean = false

        override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
            val position = viewHolder.bindingAdapterPosition
            if (position == RecyclerView.NO_POSITION) return
            val item = recentList.getOrNull(position) ?: return
            adapter.removeAt(position)
            confirmRemoveRecent(
                onConfirm = {
                    bookmarkStore.remove(item.uri)
                    CoverCache.deleteCover(this@MainActivity, item.uri)
                },
                onCancel = { adapter.restoreAt(position, item) }
            )
        }

        override fun onChildDraw(
            c: Canvas,
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder,
            dX: Float,
            dY: Float,
            actionState: Int,
            isCurrentlyActive: Boolean
        ) {
            val itemView = viewHolder.itemView
            if (dX < 0) {
                val background = ColorDrawable(ContextCompat.getColor(this@MainActivity, R.color.swipe_delete_red))
                background.setBounds(itemView.right + dX.toInt(), itemView.top, itemView.right, itemView.bottom)
                background.draw(c)

                val icon = ContextCompat.getDrawable(this@MainActivity, android.R.drawable.ic_menu_delete)
                if (icon != null) {
                    val margin = (itemView.height - icon.intrinsicHeight) / 2
                    val top = itemView.top + margin
                    val bottom = top + icon.intrinsicHeight
                    val left = itemView.right - margin - icon.intrinsicWidth
                    val right = itemView.right - margin
                    icon.setBounds(left, top, right, bottom)
                    icon.draw(c)
                }
            }
            super.onChildDraw(c, recyclerView, viewHolder, dX, dY, actionState, isCurrentlyActive)
        }
    }
}
