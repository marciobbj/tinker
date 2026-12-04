package com.pdfreader.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.ViewGroup
import android.widget.OverScroller
import androidx.core.graphics.withSave
import com.pdfreader.core.PdfDocument
import kotlinx.coroutines.*
import kotlin.math.roundToInt

class PdfVerticalView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : ViewGroup(context, attrs) {

    interface Listener {
        fun onPageVisible(page: Int)
        fun onPageTap()
        fun onSelectionDragStarted()
        fun onSelectionFinished(page: Int, quads: FloatArray, text: String)
        fun onSelectionCleared()
    }

    var listener: Listener? = null
    var pageCount: Int = 0
        set(value) { field = value; if (width > 0) rebuildLayout(width); requestLayout() }
    var maxPageWidth: Float = 0f
        set(value) { field = value; if (width > 0) rebuildLayout(width); requestLayout() }

    var renderPage: (suspend (Int, Int, Int, Float, Bitmap?) -> Bitmap?)? = null
    var getPageSize: ((Int) -> Pair<Float, Float>?)? = null
    var getSelectionQuads: (suspend (Int, Float, Float, Float, Float, Int) -> FloatArray?)? = null
    var copySelectionText: (suspend (Int, Float, Float, Float, Float, Int) -> String)? = null

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pageBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * resources.displayMetrics.density
    }
    private val selectionPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val selectionPath = Path()
    private val holders = mutableMapOf<Int, PageHolder>()
    private val renderJobs = mutableMapOf<Int, Job>()
    private val renderJobTargets = mutableMapOf<Int, Pair<Int, Int>>()
    private val renderJobTokens = mutableMapOf<Int, Int>()
    private val pageRenderedCallbacks = mutableMapOf<Int, MutableList<() -> Unit>>()
    private val bitmapPool = mutableListOf<Bitmap>()
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var nextRenderToken = 1
    private var scroller = OverScroller(context)
    private var maxScrollY = 0
    private val gap = 16
    private val pageBuffer = 1
    private var pageOffsets = IntArray(0)
    private var pageWidths = IntArray(0)
    private var pageHeights = IntArray(0)
    private var contentMaxWidth = 0
    private val minZoom = 1.0f
    private val maxZoom = 2.0f
    private var zoomFactor = 1.0f
    private var panX = 0f
    private var pinchInProgress = false

    private enum class DragHandle { NONE, START, END }

    private var selectionActive = false
    private var draggingHandle = DragHandle.NONE
    private var dragGrabOffsetX = 0f
    private var dragGrabOffsetY = 0f
    private var selectionPage = -1
    private val selectionStart = PointF()
    private val selectionEnd = PointF()
    private var selectionQuads: FloatArray? = null
    private var selectionJob: Job? = null
    private val selectionMode = PdfDocument.SELECT_WORDS

    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(240, 247, 122, 12) // orange_500
        style = Paint.Style.FILL
    }
    private val handleStemPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(240, 247, 122, 12)
        style = Paint.Style.STROKE
    }
    private val handleRadius = 9f // dp, converted in init
    private var handleRadiusPx = 0f
    private var handleHitRadiusPx = 0f

    // Track last visible range to avoid evicting every frame
    private var lastEvictFirst = -1
    private var lastEvictLast = -1

    var isDarkMode: Boolean = false
        set(value) {
            field = value
            setBackgroundColor(canvasBackgroundColor)
            invalidate()
        }

    private val isDarkTheme: Boolean
        get() = isDarkMode || ((resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES)

    private val canvasBackgroundColor: Int
        get() = if (isDarkTheme) Color.rgb(12, 12, 12) else Color.rgb(235, 235, 235)

    private val pageBackgroundColor: Int
        get() = if (isDarkTheme) Color.rgb(20, 20, 20) else Color.WHITE

    private val pageBorderColor: Int
        get() = if (isDarkTheme) Color.rgb(44, 44, 44) else Color.rgb(208, 208, 208)

    private val loadingPlaceholderColor: Int
        get() = if (isDarkTheme) Color.rgb(34, 34, 34) else Color.rgb(220, 220, 220)

    private fun isZoomed(): Boolean = zoomFactor > 1.01f

    private fun clampPanX() {
        val vw = width
        if (vw <= 0) {
            panX = 0f
            return
        }
        val maxPan = ((contentMaxWidth - vw) / 2f).coerceAtLeast(0f)
        panX = panX.coerceIn(-maxPan, maxPan)
    }

    private fun cancelRenderJobs() {
        renderJobs.values.forEach { it.cancel() }
        renderJobs.clear()
        renderJobTargets.clear()
        renderJobTokens.clear()
    }

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            pinchInProgress = true
            if (selectionActive || selectionQuads != null) {
                clearSelection()
            }
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            if (width <= 0 || height <= 0 || pageCount <= 0) return false

            val oldZoom = zoomFactor
            val newZoom = (oldZoom * detector.scaleFactor).coerceIn(minZoom, maxZoom)
            if (kotlin.math.abs(newZoom - oldZoom) < 0.01f) return false

            val oldOffsets = pageOffsets
            val oldHeights = pageHeights
            val anchor = getCurrentPage().coerceIn(0, (pageCount - 1).coerceAtLeast(0))
            val oldTop = if (anchor < oldOffsets.size) oldOffsets[anchor] else scrollY
            val oldHeight = if (anchor < oldHeights.size) oldHeights[anchor].coerceAtLeast(1) else 1
            val ratioWithinPage = (scrollY - oldTop).toFloat() / oldHeight.toFloat()

            zoomFactor = newZoom
            if (!isZoomed()) {
                zoomFactor = 1.0f
                panX = 0f
            }

            rebuildLayout(width, height)

            if (pageOffsets.isNotEmpty()) {
                val idx = anchor.coerceIn(0, pageOffsets.size - 1)
                val newTop = pageOffsets[idx]
                val newHeight = pageHeights[idx].coerceAtLeast(1)
                val newY = (newTop + ratioWithinPage * newHeight).roundToInt()
                scrollTo(0, newY)
            }

            clampPanX()
            invalidate()
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            pinchInProgress = false
            invalidate()
        }
    })

    private val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            parent.requestDisallowInterceptTouchEvent(true)
            if (selectionActive) {
                updateSelection(e2.x, e2.y)
                return true
            }
            if (selectionQuads != null) {
                clearSelection()
            }
            if (isZoomed()) {
                panX -= dx
                clampPanX()
            }
            scrollBy(0, dy.toInt()); return true
        }
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            scroller.fling(0, scrollY, 0, -vy.toInt(), 0, 0, 0, maxScrollY)
            postInvalidateOnAnimation(); return true
        }
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (selectionQuads != null) {
                clearSelection()
                return true
            }
            listener?.onPageTap()
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            startSelection(e.x, e.y)
        }
    })

    init {
        setWillNotDraw(false)
        setBackgroundColor(canvasBackgroundColor)
        selectionPaint.style = Paint.Style.FILL
        val density = resources.displayMetrics.density
        handleRadiusPx = handleRadius * density
        handleHitRadiusPx = 32f * density
        handleStemPaint.strokeWidth = 2f * density
    }

    override fun onMeasure(wSpec: Int, hSpec: Int) =
        setMeasuredDimension(MeasureSpec.getSize(wSpec), MeasureSpec.getSize(hSpec))
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {}

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        recycleAll(); rebuildLayout(w, h)
    }

    private fun rebuildLayout(viewW: Int, viewH: Int = height) {
        if (viewW <= 0 || pageCount <= 0) {
            pageOffsets = IntArray(0)
            pageWidths = IntArray(0)
            pageHeights = IntArray(0)
            contentMaxWidth = 0
            maxScrollY = 0
            return
        }
        pageOffsets = IntArray(pageCount)
        pageWidths = IntArray(pageCount)
        pageHeights = IntArray(pageCount)
        var y = 0
        val fitZoom = if (maxPageWidth > 0) viewW.toFloat() / maxPageWidth else 1.0f
        val zoom = fitZoom * zoomFactor
        var widest = 0
        for (i in 0 until pageCount) {
            pageOffsets[i] = y
            val size = getPageSize?.invoke(i)
            val pw = if (size != null) {
                (size.first * zoom).toInt().coerceAtLeast(1)
            } else {
                (viewW * zoomFactor).roundToInt().coerceAtLeast(1)
            }
            val ph = if (size != null) (size.second * zoom).toInt().coerceAtLeast(1) else viewH.coerceAtLeast(1)
            pageWidths[i] = pw
            pageHeights[i] = ph
            widest = maxOf(widest, pw)
            y += ph + gap
        }
        contentMaxWidth = widest
        clampPanX()
        maxScrollY = (y - viewH).coerceAtLeast(0)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0 || pageOffsets.isEmpty()) return
        val vw = width; val vh = height; val sy = scrollY
        val zoom = (if (maxPageWidth > 0) vw.toFloat() / maxPageWidth else 1.0f) * zoomFactor
        updateSelectionPaint()
        var firstVis = -1; var lastVis = -1
        val start = findFirst(sy)
        for (i in start until pageCount) {
            val pageTop = pageOffsets[i]
            val ph = pageHeights[i]
            if (pageTop > sy + vh) break
            if (pageTop + ph >= sy) {
                if (firstVis < 0) firstVis = i; lastVis = i
                val size = getPageSize?.invoke(i)
                val pw = if (size != null) (size.first * zoom).toInt().coerceAtLeast(1) else pageWidths.getOrNull(i)?.coerceAtLeast(1) ?: vw
                val px = ((vw - pw) / 2f + panX).roundToInt()
                drawPage(canvas, i, px, pageTop, pw, ph)
                drawSelectionOverlay(canvas, i, px, pageTop, zoom)
            }
        }
        if (firstVis >= 0) {
            listener?.onPageVisible(getCurrentPage())
            // Only evict and prefetch when visible range actually changes
            if (firstVis != lastEvictFirst || lastVis != lastEvictLast) {
                lastEvictFirst = firstVis
                lastEvictLast = lastVis
                evict(firstVis, lastVis)
                if (!isZoomed()) {
                    prefetch(firstVis, lastVis, vw, zoom)
                }
            }
        }
        if (scroller.computeScrollOffset()) { scrollTo(0, scroller.currY); postInvalidateOnAnimation() }
    }

    private fun findFirst(sy: Int): Int {
        var lo = 0; var hi = pageCount - 1
        while (lo < hi) { val m = (lo + hi) / 2; if (pageOffsets[m] + pageHeights[m] < sy) lo = m + 1 else hi = m }; return lo
    }

    private fun getReusableBitmap(w: Int, h: Int): Bitmap? {
        val i = bitmapPool.indexOfFirst { it.width == w && it.height == h && !it.isRecycled }
        return if (i >= 0) bitmapPool.removeAt(i) else null
    }

    private fun recycleBitmap(bmp: Bitmap?) {
        if (bmp == null || bmp.isRecycled) return
        if (bitmapPool.size < 6) {
            bitmapPool.add(bmp)
        } else {
            bmp.recycle()
        }
    }

    private fun drawPage(canvas: Canvas, page: Int, x: Int, y: Int, w: Int, h: Int) {
        val holder = holders.getOrPut(page) { PageHolder(w, h) }
        if (holder.w != w || holder.h != h) {
            if (holder.bitmap != null || !pinchInProgress) {
                holder.needsRerender = true
            }
            holder.w = w; holder.h = h
        }

        paint.color = pageBackgroundColor
        canvas.drawRect(x.toFloat(), y.toFloat(), (x + w).toFloat(), (y + h).toFloat(), paint)

        val bmp = holder.bitmap?.takeUnless { it.isRecycled }
        if (bmp != null) {
            canvas.withSave {
                clipRect(x, y, x + w, y + h)
                drawBitmap(bmp, Rect(0, 0, bmp.width, bmp.height), Rect(x, y, x + w, y + h), paint)
            }
        } else {
            paint.color = loadingPlaceholderColor
            canvas.drawRect(x.toFloat(), y.toFloat(), (x + w).toFloat(), (y + h).toFloat(), paint)
        }

        pageBorderPaint.color = pageBorderColor
        canvas.drawRect(x.toFloat(), y.toFloat(), (x + w).toFloat(), (y + h).toFloat(), pageBorderPaint)

        if (!pinchInProgress && (holder.needsRerender || bmp == null)) {
            requestRender(page, w, h)
        }
    }

    // Added method to force refresh all pages when theme changes
    fun refreshAllPages() {
        holders.forEach { (page, _) ->
            holders[page]?.needsRerender = true
        }
        invalidate()
    }

    private fun updateSelectionPaint() {
        selectionPaint.color = if (isDarkTheme) Color.argb(120, 255, 214, 102) else Color.argb(90, 255, 214, 102)
    }

    private fun drawSelectionOverlay(canvas: Canvas, page: Int, pageX: Int, pageY: Int, zoom: Float) {
        val quads = selectionQuads ?: return
        if (selectionPage != page) return
        if (zoom <= 0f) return
        val baseX = pageX.toFloat()
        val baseY = pageY.toFloat()
        val count = quads.size / 8
        if (count <= 0) return

        var firstLeft = 0f
        var firstTop = 0f
        var firstBottom = 0f
        var lastRight = 0f
        var lastTop = 0f
        var lastBottom = 0f

        for (i in 0 until count) {
            val o = i * 8
            val ulx = baseX + quads[o + 0] * zoom
            val uly = baseY + quads[o + 1] * zoom
            val urx = baseX + quads[o + 2] * zoom
            val ury = baseY + quads[o + 3] * zoom
            val llx = baseX + quads[o + 4] * zoom
            val lly = baseY + quads[o + 5] * zoom
            val lrx = baseX + quads[o + 6] * zoom
            val lry = baseY + quads[o + 7] * zoom

            selectionPath.reset()
            selectionPath.moveTo(ulx, uly)
            selectionPath.lineTo(urx, ury)
            selectionPath.lineTo(lrx, lry)
            selectionPath.lineTo(llx, lly)
            selectionPath.close()
            canvas.drawPath(selectionPath, selectionPaint)

            if (i == 0) {
                firstLeft = ulx
                firstTop = uly
                firstBottom = lly
            }
            if (i == count - 1) {
                lastRight = lrx
                lastTop = ury
                lastBottom = lry
            }
        }

        // Draw Kindle/Android-style teardrop handles below both endpoints so thumbs never block text
        val r = handleRadiusPx
        // Start handle (points up-right to firstLeft, firstBottom)
        canvas.drawLine(firstLeft, firstTop, firstLeft, firstBottom, handleStemPaint)
        val startCx = firstLeft - r
        val startCy = firstBottom + r
        canvas.drawCircle(startCx, startCy, r, handlePaint)
        canvas.drawRect(startCx, firstBottom, firstLeft, startCy, handlePaint)

        // End handle (points up-left to lastRight, lastBottom)
        canvas.drawLine(lastRight, lastTop, lastRight, lastBottom, handleStemPaint)
        val endCx = lastRight + r
        val endCy = lastBottom + r
        canvas.drawCircle(endCx, endCy, r, handlePaint)
        canvas.drawRect(lastRight, lastBottom, endCx, endCy, handlePaint)
    }

    private data class PagePoint(val page: Int, val x: Float, val y: Float)

    private data class HandleGeometry(
        val startCenterX: Float, val startCenterY: Float,
        val startTextX: Float, val startTextY: Float,
        val endCenterX: Float, val endCenterY: Float,
        val endTextX: Float, val endTextY: Float
    )

    private fun computeHandleGeometry(): HandleGeometry? {
        val quads = selectionQuads ?: return null
        val page = selectionPage
        if (page < 0 || quads.size < 8) return null
        val t = getPageTransform(page) ?: return null
        val r = handleRadiusPx
        val count = quads.size / 8
        val lastO = (count - 1) * 8

        val firstLeft = t.offsetX + quads[0] * t.scale
        val firstTop = t.offsetY + quads[1] * t.scale
        val firstBottom = t.offsetY + quads[5] * t.scale

        val lastRight = t.offsetX + quads[lastO + 6] * t.scale
        val lastTop = t.offsetY + quads[lastO + 3] * t.scale
        val lastBottom = t.offsetY + quads[lastO + 7] * t.scale

        return HandleGeometry(
            startCenterX = firstLeft - r,
            startCenterY = firstBottom + r,
            startTextX = firstLeft,
            startTextY = (firstTop + firstBottom) * 0.5f,
            endCenterX = lastRight + r,
            endCenterY = lastBottom + r,
            endTextX = lastRight,
            endTextY = (lastTop + lastBottom) * 0.5f
        )
    }

    private fun hitTestHandle(x: Float, y: Float): DragHandle {
        val g = computeHandleGeometry() ?: return DragHandle.NONE
        val distStart = kotlin.math.hypot(x - g.startCenterX, y - g.startCenterY)
        val distEnd = kotlin.math.hypot(x - g.endCenterX, y - g.endCenterY)
        val minDist = minOf(distStart, distEnd)
        if (minDist > handleHitRadiusPx) return DragHandle.NONE
        return if (distStart <= distEnd) {
            dragGrabOffsetX = g.startTextX - x
            dragGrabOffsetY = g.startTextY - y
            DragHandle.START
        } else {
            dragGrabOffsetX = g.endTextX - x
            dragGrabOffsetY = g.endTextY - y
            DragHandle.END
        }
    }

    private fun startSelection(x: Float, y: Float) {
        if (pinchInProgress || scaleDetector.isInProgress) return
        if (getSelectionQuads == null) return
        if (selectionActive || selectionQuads != null) clearSelection()
        val point = mapViewPointToPage(x, y) ?: return
        selectionActive = true
        draggingHandle = DragHandle.NONE
        selectionPage = point.page
        selectionStart.set(point.x, point.y)
        selectionEnd.set(point.x, point.y)
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        listener?.onSelectionDragStarted()
        updateSelectionQuads()
        invalidate()
    }

    private fun updateSelection(x: Float, y: Float) {
        if (!selectionActive) return
        val point = mapViewPointToSpecificPage(x, y, selectionPage) ?: return
        selectionEnd.set(point.x, point.y)
        updateSelectionQuads()
    }

    private fun updateHandleDrag(x: Float, y: Float) {
        if (draggingHandle == DragHandle.NONE || selectionPage < 0) return
        val point = mapViewPointToSpecificPage(x + dragGrabOffsetX, y + dragGrabOffsetY, selectionPage) ?: return
        when (draggingHandle) {
            DragHandle.START -> selectionStart.set(point.x, point.y)
            DragHandle.END -> selectionEnd.set(point.x, point.y)
            DragHandle.NONE -> return
        }
        updateSelectionQuads()
    }

    private fun updateSelectionQuads() {
        val page = selectionPage
        if (page < 0) return
        val fetch = getSelectionQuads ?: return
        val start = PointF(selectionStart.x, selectionStart.y)
        val end = PointF(selectionEnd.x, selectionEnd.y)
        selectionJob?.cancel()
        selectionJob = scope.launch {
            val quads = fetch(page, start.x, start.y, end.x, end.y, selectionMode)
            if (quads != null && quads.isNotEmpty()) {
                selectionQuads = quads
            }
            invalidate()
        }
    }

    private fun finishSelection() {
        val page = selectionPage
        if (page < 0) {
            clearSelection()
            return
        }
        val fetch = getSelectionQuads
        if (fetch == null) {
            clearSelection()
            return
        }
        val start = PointF(selectionStart.x, selectionStart.y)
        val end = PointF(selectionEnd.x, selectionEnd.y)
        selectionActive = false
        draggingHandle = DragHandle.NONE
        selectionJob?.cancel()
        selectionJob = scope.launch {
            val quads = fetch(page, start.x, start.y, end.x, end.y, selectionMode)
            if (quads == null || quads.isEmpty()) {
                clearSelection()
                return@launch
            }
            selectionQuads = quads
            // Normalize endpoints to the true visual first/last quad edges so further handle drags
            // behave predictably even after start/end crossover.
            val count = quads.size / 8
            if (count > 0) {
                val lastO = (count - 1) * 8
                selectionStart.set(quads[0], (quads[1] + quads[5]) * 0.5f)
                selectionEnd.set(quads[lastO + 6], (quads[lastO + 3] + quads[lastO + 7]) * 0.5f)
            }
            val text = copySelectionText?.invoke(page, start.x, start.y, end.x, end.y, selectionMode) ?: ""
            listener?.onSelectionFinished(page, quads, text)
            invalidate()
        }
    }

    fun clearSelection(notifyListener: Boolean = true) {
        val hadSelection = selectionActive || draggingHandle != DragHandle.NONE || selectionQuads != null
        selectionActive = false
        draggingHandle = DragHandle.NONE
        selectionPage = -1
        selectionQuads = null
        selectionJob?.cancel()
        if (hadSelection && notifyListener) {
            listener?.onSelectionCleared()
        }
        invalidate()
    }

    /**
     * Returns the screen-space bounding rect of the current selection for toolbar positioning.
     * Returns null if no selection is active.
     */
    fun getSelectionScreenBounds(): android.graphics.RectF? {
        val quads = selectionQuads ?: return null
        val page = selectionPage
        if (page < 0 || quads.isEmpty() || pageOffsets.isEmpty()) return null
        val zoom = (if (maxPageWidth > 0) width.toFloat() / maxPageWidth else 1.0f) * zoomFactor
        if (zoom <= 0f) return null
        val size = getPageSize?.invoke(page) ?: return null
        val pw = size.first * zoom
        val pageX = (width - pw) / 2f + panX
        val pageY = pageOffsets[page].toFloat()
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE
        var maxX = Float.MIN_VALUE; var maxY = Float.MIN_VALUE
        val count = quads.size / 8
        for (i in 0 until count) {
            val o = i * 8
            for (j in 0 until 4) {
                val sx = pageX + quads[o + j * 2] * zoom
                val sy = pageY + quads[o + j * 2 + 1] * zoom - scrollY
                if (sx < minX) minX = sx; if (sx > maxX) maxX = sx
                if (sy < minY) minY = sy; if (sy > maxY) maxY = sy
            }
        }
        return android.graphics.RectF(minX, minY, maxX, maxY)
    }

    fun invalidatePage(page: Int, onRendered: (() -> Unit)? = null) {
        if (onRendered != null) {
            pageRenderedCallbacks.getOrPut(page) { mutableListOf() }.add(onRendered)
        }
        val holder = holders[page]
        if (holder != null) {
            holder.needsRerender = true
            // Cancel any stale in-flight render for this page so the fresh one runs immediately
            renderJobs.remove(page)?.cancel()
            renderJobTargets.remove(page)
            renderJobTokens.remove(page)
            invalidate()
        } else {
            onRendered?.invoke()
            pageRenderedCallbacks.remove(page)
            invalidate()
        }
    }

    private fun mapViewPointToSpecificPage(x: Float, y: Float, page: Int): PagePoint? {
        val t = getPageTransform(page) ?: return null
        if (t.scale <= 0f) return null
        val pdfX = ((x - t.offsetX) / t.scale).coerceIn(0f, t.pageWidth)
        val pdfY = ((y - t.offsetY) / t.scale).coerceIn(0f, t.pageHeight)
        return PagePoint(page, pdfX, pdfY)
    }

    private fun mapViewPointToPage(x: Float, y: Float): PagePoint? {
        if (pageOffsets.isEmpty() || width <= 0) return null
        val contentX = x + scrollX
        val contentY = y + scrollY
        val page = findPageAt(contentY.toInt())
        if (page < 0) return null
        val size = getPageSize?.invoke(page) ?: return null
        val zoom = (if (maxPageWidth > 0) width.toFloat() / maxPageWidth else 1.0f) * zoomFactor
        if (zoom <= 0f) return null
        val pw = size.first * zoom
        val ph = size.second * zoom
        val pageX = (width - pw) / 2f + panX
        val pageY = pageOffsets[page].toFloat()
        if (contentX < pageX || contentX > pageX + pw || contentY < pageY || contentY > pageY + ph) return null
        val localX = contentX - pageX
        val localY = contentY - pageY
        return PagePoint(page, localX / zoom, localY / zoom)
    }

    private fun findPageAt(y: Int): Int {
        var lo = 0
        var hi = pageCount - 1
        while (lo <= hi) {
            val m = (lo + hi) / 2
            val top = pageOffsets[m]
            val bottom = top + pageHeights[m]
            when {
                y < top -> hi = m - 1
                y >= bottom -> lo = m + 1
                else -> return m
            }
        }
        return -1
    }

    private fun requestRender(page: Int, w: Int, h: Int) {
        val runningJob = renderJobs[page]
        val runningTarget = renderJobTargets[page]
        if (runningJob != null) {
            if (runningTarget != null && runningTarget.first == w && runningTarget.second == h) return
            runningJob.cancel()
            renderJobs.remove(page)
            renderJobTargets.remove(page)
            renderJobTokens.remove(page)
        }

        val token = nextRenderToken++
        renderJobTargets[page] = w to h
        renderJobTokens[page] = token
        val reused = getReusableBitmap(w, h)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val bmp = renderPage?.invoke(page, w, h, 0f, reused)
                if (bmp != null && !bmp.isRecycled) {
                    val hld = holders[page]
                    if (hld != null && hld.w == w && hld.h == h && renderJobTokens[page] == token) {
                        val oldBitmap = hld.bitmap
                        hld.bitmap = bmp
                        hld.needsRerender = false
                        recycleBitmap(oldBitmap)
                    } else {
                        recycleBitmap(bmp)
                    }
                }
            } finally { 
                if (renderJobTokens[page] == token) {
                    renderJobs.remove(page)
                    renderJobTargets.remove(page)
                    renderJobTokens.remove(page)
                }
                invalidate()
                val callbacks = pageRenderedCallbacks.remove(page)
                callbacks?.forEach { it.invoke() }
            }
        }
        renderJobs[page] = job
        job.start()
    }

    private fun prefetch(firstVis: Int, lastVis: Int, vw: Int, zoom: Float) {
        val lo = (firstVis - 1).coerceAtLeast(0)
        val hi = (lastVis + 1).coerceAtMost(pageCount - 1)
        for (i in lo..hi) {
            if (i < firstVis || i > lastVis) {
                val ph = pageHeights[i]
                val size = getPageSize?.invoke(i)
                val pw = if (size != null) (size.first * zoom).toInt().coerceAtLeast(1) else vw
                holders.getOrPut(i) { PageHolder(pw, ph) }
                requestRender(i, pw, ph)
            }
        }
    }

    private fun evict(first: Int, last: Int) {
        val buffer = if (isZoomed()) 0 else pageBuffer
        val lo = (first - buffer).coerceAtLeast(0)
        val hi = (last + buffer).coerceAtMost(pageCount - 1)
        holders.keys.filter { it < lo || it > hi }.forEach { key ->
            recycleBitmap(holders.remove(key)?.bitmap)
        }
        renderJobs.keys.filter { it < lo || it > hi }.forEach { key ->
            renderJobs.remove(key)?.cancel()
            renderJobTargets.remove(key)
            renderJobTokens.remove(key)
        }
    }

    private fun recycleAll() {
        holders.values.forEach { it.bitmap?.recycle() }
        holders.clear()
        bitmapPool.forEach { it.recycle() }
        bitmapPool.clear()
        renderJobs.values.forEach { it.cancel() }
        renderJobs.clear()
        renderJobTargets.clear()
        renderJobTokens.clear()
        lastEvictFirst = -1
        lastEvictLast = -1
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!touchEnabled) return false
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            scroller.forceFinished(true)
            // Check if the user grabbed one of the selection adjustment handles
            if (!selectionActive && selectionQuads != null) {
                val hit = hitTestHandle(e.x, e.y)
                if (hit != DragHandle.NONE) {
                    draggingHandle = hit
                    parent.requestDisallowInterceptTouchEvent(true)
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    listener?.onSelectionDragStarted()
                    return true
                }
            }
        }

        // Handle active drag of a start/end selection handle
        if (draggingHandle != DragHandle.NONE) {
            when (e.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    updateHandleDrag(e.x, e.y)
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    finishSelection()
                    return true
                }
            }
            return true
        }

        // When initial long-press selection is active, handle MOVE directly — GestureDetector
        // does NOT forward onScroll events after onLongPress.
        if (selectionActive) {
            when (e.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    updateSelection(e.x, e.y)
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    finishSelection()
                    return true
                }
            }
        }

        val scaleHandled = scaleDetector.onTouchEvent(e)
        val gestureHandled = if (!scaleDetector.isInProgress) detector.onTouchEvent(e) else true
        return scaleHandled || gestureHandled || super.onTouchEvent(e)
    }

    override fun scrollTo(x: Int, y: Int) { super.scrollTo(x, y.coerceIn(0, maxScrollY)); invalidate() }

    fun scrollToPage(p: Int) { if (pageOffsets.isNotEmpty()) scrollTo(0, pageOffsets[p.coerceIn(0, pageCount - 1)]) }

    fun getCurrentPage(): Int {
        if (pageOffsets.isEmpty()) return 0
        val sy = scrollY
        val vh = height
        if (vh <= 0) {
            var lo = 0; var hi = pageCount - 1
            while (lo < hi) { val m = (lo + hi) / 2; if (pageOffsets[m] + pageHeights[m] <= sy) lo = m + 1 else hi = m }
            return lo
        }
        // Pick the page with the largest visible vertical overlap in the viewport
        val first = findFirst(sy)
        var bestPage = first
        var bestOverlap = -1
        for (i in first until pageCount) {
            val top = pageOffsets[i]
            if (top >= sy + vh) break
            val bottom = top + pageHeights[i]
            val overlap = minOf(bottom, sy + vh) - maxOf(top, sy)
            if (overlap > bestOverlap) {
                bestOverlap = overlap
                bestPage = i
            }
        }
        return bestPage.coerceIn(0, (pageCount - 1).coerceAtLeast(0))
    }

    fun cleanup() {
        clearSelection()
        pageRenderedCallbacks.clear()
        scope.cancel()
        recycleAll()
    }

    /**
     * Transform info for converting between screen and page coordinates.
     */
    data class PageTransform(
        val offsetX: Float,  // page left edge in view coords
        val offsetY: Float,  // page top edge in view coords (relative to scroll)
        val scale: Float,    // page-to-view scale factor
        val pageWidth: Float,
        val pageHeight: Float
    )

    /**
     * Returns transform info for the given page, or null if page is not laid out.
     * Used by InkDrawingView to convert between screen and PDF page coordinates.
     */
    fun getPageTransform(page: Int): PageTransform? {
        if (pageOffsets.isEmpty() || page < 0 || page >= pageCount || width <= 0) return null
        val size = getPageSize?.invoke(page) ?: return null
        val zoom = (if (maxPageWidth > 0) width.toFloat() / maxPageWidth else 1.0f) * zoomFactor
        if (zoom <= 0f) return null
        val pw = size.first * zoom
        val px = (width - pw) / 2f + panX
        val py = pageOffsets[page].toFloat() - scrollY
        return PageTransform(px, py, zoom, size.first, size.second)
    }

    /**
     * Applies 2-finger pinch-zoom and pan forwarded from InkDrawingView during drawing mode.
     */
    fun applyExternalTransform(scaleFactor: Float, focusX: Float, focusY: Float, panDx: Float, panDy: Float) {
        if (width <= 0 || height <= 0 || pageCount <= 0) return
        pinchInProgress = true

        val oldZoom = zoomFactor
        val newZoom = (oldZoom * scaleFactor).coerceIn(minZoom, maxZoom)
        if (kotlin.math.abs(newZoom - oldZoom) >= 0.005f) {
            val oldOffsets = pageOffsets
            val oldHeights = pageHeights
            val anchor = getCurrentPage().coerceIn(0, (pageCount - 1).coerceAtLeast(0))
            val oldTop = if (anchor < oldOffsets.size) oldOffsets[anchor] else scrollY
            val oldHeight = if (anchor < oldHeights.size) oldHeights[anchor].coerceAtLeast(1) else 1
            val contentFocusY = scrollY + focusY
            val ratioWithinPage = (contentFocusY - oldTop) / oldHeight.toFloat()

            val fx = focusX - width / 2f
            val ratio = newZoom / oldZoom
            zoomFactor = newZoom
            panX = (panX + fx) * ratio - fx

            if (!isZoomed()) {
                zoomFactor = 1.0f
                panX = 0f
            }

            rebuildLayout(width, height)

            if (pageOffsets.isNotEmpty()) {
                val idx = anchor.coerceIn(0, pageOffsets.size - 1)
                val newTop = pageOffsets[idx]
                val newHeight = pageHeights[idx].coerceAtLeast(1)
                val newScrollY = (newTop + ratioWithinPage * newHeight - focusY).roundToInt()
                scrollTo(0, newScrollY)
            }
        }

        if (isZoomed()) {
            panX += panDx
            clampPanX()
        }
        if (kotlin.math.abs(panDy) > 0.5f) {
            scrollBy(0, (-panDy).roundToInt())
        }
        invalidate()
    }

    fun endExternalTransform() {
        pinchInProgress = false
        invalidate()
    }

    var touchEnabled: Boolean = true

    private class PageHolder(var w: Int, var h: Int) {
        var bitmap: Bitmap? = null
        var needsRerender: Boolean = false
    }
}
