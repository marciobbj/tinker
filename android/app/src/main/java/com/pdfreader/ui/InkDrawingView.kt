package com.pdfreader.ui

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.hypot

/**
 * A transparent overlay view that captures freehand touch drawings
 * and represents them in resolution-independent PDF page coordinates.
 *
 * - Clips & clamps all strokes strictly inside the PDF page bounds [0..pageWidth] x [0..pageHeight]
 *   so MuPDF never clips away strokes near the top/bottom/side edges when saving.
 * - Uses quadratic Bézier smoothing for natural-looking handwriting.
 * - Supports 2-finger pinch-to-zoom and pan while drawing.
 * - Renders WYSIWYG dark-mode colors matching PdfEngine::applyDarkMode().
 */
class InkDrawingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    data class PageTransform(
        val offsetX: Float,
        val offsetY: Float,
        val scale: Float,
        val pageWidth: Float,
        val pageHeight: Float
    )

    class Stroke(
        val points: MutableList<PointF> = mutableListOf(),
        val color: Int, // Stored in PDF (light-mode) color space
        val width: Float // Stroke width in PDF page points
    )

    // Drawing configuration
    var penColor: Int = Color.BLACK
    var penSize: Float = 3.5f // in PDF points
    var isEraserMode: Boolean = false
    var isDarkMode: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    // State
    var pageNumber: Int = 0
    var pageTransformProvider: (() -> PageTransform?)? = null
    var onHistoryChanged: (() -> Unit)? = null
    var onMultiTouchTransform: ((scaleFactor: Float, focusX: Float, focusY: Float, panDx: Float, panDy: Float) -> Unit)? = null
    var onMultiTouchEnd: (() -> Unit)? = null

    var hasChanges: Boolean = false
        private set

    private val strokes = mutableListOf<Stroke>()
    private val undoStack = mutableListOf<List<Stroke>>()
    private val redoStack = mutableListOf<List<Stroke>>()

    private var currentStroke: Stroke? = null
    private var currentStrokeDownTime = 0L
    private var currentStrokeDownScreenX = 0f
    private var currentStrokeDownScreenY = 0f
    private var currentStrokeMaxDragPx = 0f
    private var eraserSnapshotSavedForGesture = false

    private val screenPath = Path()
    private var lastTouchPoint: PointF? = null

    // Multi-touch navigation (2-finger zoom & pan)
    private var isMultiTouchNavigating = false
    private var lastMultiFocusX = 0f
    private var lastMultiFocusY = 0f
    private var pendingScaleFactor = 1f

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            pendingScaleFactor *= detector.scaleFactor
            return true
        }
    })

    // Paint objects
    private val paint = Paint().apply {
        isAntiAlias = true
        isDither = true
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    private val eraserPaint = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(10f, 10f), 0f)
    }

    private val pageFramePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(110, 247, 122, 12) // subtle orange_500 outline showing active drawable area
    }

    private val outsideScrimPaint = Paint().apply {
        style = Paint.Style.FILL
    }

    private val eraserRadiusPx = 22f * resources.displayMetrics.density
    private val edgeGracePx = 10f * resources.displayMetrics.density
    private val minPointDistPdf = 1.2f

    init {
        pageFramePaint.strokeWidth = 1.5f * resources.displayMetrics.density
        setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    fun getStrokes(): List<Stroke> = strokes

    fun canUndo(): Boolean = undoStack.isNotEmpty()
    fun canRedo(): Boolean = redoStack.isNotEmpty()

    fun setInitialStrokes(initialStrokes: List<Stroke>) {
        strokes.clear()
        strokes.addAll(deepCopyStrokes(initialStrokes))
        undoStack.clear()
        redoStack.clear()
        hasChanges = false
        onHistoryChanged?.invoke()
        invalidate()
    }

    fun clear() {
        if (strokes.isEmpty()) return
        pushUndoSnapshot()
        strokes.clear()
        currentStroke = null
        screenPath.reset()
        hasChanges = true
        onHistoryChanged?.invoke()
        invalidate()
    }

    fun undo() {
        if (undoStack.isNotEmpty()) {
            redoStack.add(deepCopyStrokes(strokes))
            if (redoStack.size > MAX_HISTORY) redoStack.removeAt(0)
            strokes.clear()
            strokes.addAll(undoStack.removeAt(undoStack.size - 1))
            hasChanges = true
            onHistoryChanged?.invoke()
            invalidate()
        }
    }

    fun redo() {
        if (redoStack.isNotEmpty()) {
            undoStack.add(deepCopyStrokes(strokes))
            if (undoStack.size > MAX_HISTORY) undoStack.removeAt(0)
            strokes.clear()
            strokes.addAll(redoStack.removeAt(redoStack.size - 1))
            hasChanges = true
            onHistoryChanged?.invoke()
            invalidate()
        }
    }

    private fun pushUndoSnapshot() {
        undoStack.add(deepCopyStrokes(strokes))
        if (undoStack.size > MAX_HISTORY) {
            undoStack.removeAt(0)
        }
        redoStack.clear()
    }

    private fun deepCopyStrokes(source: List<Stroke>): List<Stroke> {
        return source.map { stroke ->
            Stroke(
                points = stroke.points.map { PointF(it.x, it.y) }.toMutableList(),
                color = stroke.color,
                width = stroke.width
            )
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val transform = pageTransformProvider?.invoke() ?: return
        if (transform.scale <= 0f || transform.pageWidth <= 0f || transform.pageHeight <= 0f) return

        val pageLeft = transform.offsetX
        val pageTop = transform.offsetY
        val pageRight = pageLeft + transform.pageWidth * transform.scale
        val pageBottom = pageTop + transform.pageHeight * transform.scale

        // Subtle scrim outside the active drawable page so the user clearly sees where drawing is active
        outsideScrimPaint.color = if (isDarkMode) Color.argb(80, 0, 0, 0) else Color.argb(32, 0, 0, 0)
        if (pageTop > 0f) canvas.drawRect(0f, 0f, width.toFloat(), pageTop, outsideScrimPaint)
        if (pageBottom < height) canvas.drawRect(0f, pageBottom, width.toFloat(), height.toFloat(), outsideScrimPaint)
        if (pageLeft > 0f) canvas.drawRect(0f, pageTop.coerceAtLeast(0f), pageLeft, pageBottom.coerceAtMost(height.toFloat()), outsideScrimPaint)
        if (pageRight < width) canvas.drawRect(pageRight, pageTop.coerceAtLeast(0f), width.toFloat(), pageBottom.coerceAtMost(height.toFloat()), outsideScrimPaint)

        // Subtle highlight border around active page bounds
        canvas.drawRect(pageLeft, pageTop, pageRight, pageBottom, pageFramePaint)

        // Clip strokes strictly to the PDF page rect (matches MuPDF render clip)
        canvas.save()
        canvas.clipRect(pageLeft, pageTop, pageRight, pageBottom)

        // 1. Draw completed strokes
        for (stroke in strokes) {
            if (stroke.points.isEmpty()) continue
            paint.color = toDisplayColor(stroke.color, isDarkMode)
            paint.strokeWidth = stroke.width * transform.scale
            drawStroke(canvas, stroke.points, transform)
        }

        // 2. Draw current active stroke
        val activeStroke = currentStroke
        if (activeStroke != null && activeStroke.points.isNotEmpty()) {
            paint.color = toDisplayColor(activeStroke.color, isDarkMode)
            paint.strokeWidth = activeStroke.width * transform.scale
            drawStroke(canvas, activeStroke.points, transform)
        }

        canvas.restore()

        // 3. Draw eraser visual feedback
        if (isEraserMode && !isMultiTouchNavigating && lastTouchPoint != null) {
            eraserPaint.color = if (isDarkMode) Color.LTGRAY else Color.DKGRAY
            eraserPaint.strokeWidth = 2f * resources.displayMetrics.density
            canvas.drawCircle(lastTouchPoint!!.x, lastTouchPoint!!.y, eraserRadiusPx, eraserPaint)
        }
    }

    private fun drawStroke(canvas: Canvas, points: List<PointF>, transform: PageTransform) {
        val ox = transform.offsetX
        val oy = transform.offsetY
        val s = transform.scale

        when (points.size) {
            1 -> {
                val pt = points[0]
                canvas.drawPoint(ox + pt.x * s, oy + pt.y * s, paint)
            }
            2 -> {
                screenPath.reset()
                screenPath.moveTo(ox + points[0].x * s, oy + points[0].y * s)
                screenPath.lineTo(ox + points[1].x * s, oy + points[1].y * s)
                canvas.drawPath(screenPath, paint)
            }
            else -> {
                screenPath.reset()
                screenPath.moveTo(ox + points[0].x * s, oy + points[0].y * s)
                for (i in 1 until points.size - 1) {
                    val currX = ox + points[i].x * s
                    val currY = oy + points[i].y * s
                    val nextX = ox + points[i + 1].x * s
                    val nextY = oy + points[i + 1].y * s
                    val midX = (currX + nextX) * 0.5f
                    val midY = (currY + nextY) * 0.5f
                    screenPath.quadTo(currX, currY, midX, midY)
                }
                val last = points[points.size - 1]
                screenPath.lineTo(ox + last.x * s, oy + last.y * s)
                canvas.drawPath(screenPath, paint)
            }
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val transform = pageTransformProvider?.invoke() ?: return false
        if (transform.scale <= 0f) return false

        scaleDetector.onTouchEvent(e)

        when (e.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN -> {
                // Entering 2-finger zoom/pan navigation
                if (!isMultiTouchNavigating) {
                    isMultiTouchNavigating = true
                    lastTouchPoint = null
                    // Discard accidental tiny dot/stroke started just before the second finger touched down
                    val active = currentStroke
                    if (active != null) {
                        val elapsed = System.currentTimeMillis() - currentStrokeDownTime
                        if (elapsed < 200L || currentStrokeMaxDragPx < 18f * resources.displayMetrics.density) {
                            currentStroke = null
                        } else {
                            // Commit meaningful stroke before switching to pan/zoom
                            pushUndoSnapshot()
                            strokes.add(active)
                            hasChanges = true
                            onHistoryChanged?.invoke()
                            currentStroke = null
                        }
                    }
                    eraserSnapshotSavedForGesture = false
                    pendingScaleFactor = 1f
                    updateMultiFocus(e)
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (isMultiTouchNavigating) {
                    // Recompute focus for remaining pointers so no jump occurs
                    updateMultiFocusExcluding(e, e.actionIndex)
                }
                return true
            }

            MotionEvent.ACTION_DOWN -> {
                isMultiTouchNavigating = false
                eraserSnapshotSavedForGesture = false

                val pageLeft = transform.offsetX
                val pageTop = transform.offsetY
                val pageRight = pageLeft + transform.pageWidth * transform.scale
                val pageBottom = pageTop + transform.pageHeight * transform.scale

                // Ignore touches outside the active page bounds (with small edge grace margin)
                if (e.x < pageLeft - edgeGracePx || e.x > pageRight + edgeGracePx ||
                    e.y < pageTop - edgeGracePx || e.y > pageBottom + edgeGracePx
                ) {
                    lastTouchPoint = null
                    return true
                }

                lastTouchPoint = PointF(e.x, e.y)
                val pdfX = ((e.x - transform.offsetX) / transform.scale).coerceIn(0f, transform.pageWidth)
                val pdfY = ((e.y - transform.offsetY) / transform.scale).coerceIn(0f, transform.pageHeight)

                if (isEraserMode) {
                    eraseAt(pdfX, pdfY, transform.scale)
                } else {
                    currentStrokeDownTime = System.currentTimeMillis()
                    currentStrokeDownScreenX = e.x
                    currentStrokeDownScreenY = e.y
                    currentStrokeMaxDragPx = 0f
                    currentStroke = Stroke(color = penColor, width = penSize).apply {
                        points.add(PointF(pdfX, pdfY))
                    }
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (isMultiTouchNavigating) {
                    if (e.pointerCount >= 2) {
                        val (fx, fy) = computeFocus(e)
                        val panDx = fx - lastMultiFocusX
                        val panDy = fy - lastMultiFocusY
                        lastMultiFocusX = fx
                        lastMultiFocusY = fy
                        val sf = pendingScaleFactor
                        pendingScaleFactor = 1f
                        onMultiTouchTransform?.invoke(sf, fx, fy, panDx, panDy)
                        invalidate()
                    }
                    return true
                }

                lastTouchPoint = PointF(e.x, e.y)
                val pdfX = ((e.x - transform.offsetX) / transform.scale).coerceIn(0f, transform.pageWidth)
                val pdfY = ((e.y - transform.offsetY) / transform.scale).coerceIn(0f, transform.pageHeight)

                if (isEraserMode) {
                    eraseAt(pdfX, pdfY, transform.scale)
                } else {
                    val active = currentStroke
                    if (active != null) {
                        val dragDist = hypot(e.x - currentStrokeDownScreenX, e.y - currentStrokeDownScreenY)
                        if (dragDist > currentStrokeMaxDragPx) currentStrokeMaxDragPx = dragDist

                        val lastPt = active.points.lastOrNull()
                        if (lastPt == null || hypot(pdfX - lastPt.x, pdfY - lastPt.y) >= minPointDistPdf) {
                            active.points.add(PointF(pdfX, pdfY))
                        }
                    }
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                lastTouchPoint = null
                if (isMultiTouchNavigating) {
                    isMultiTouchNavigating = false
                    pendingScaleFactor = 1f
                    onMultiTouchEnd?.invoke()
                    invalidate()
                    return true
                }

                eraserSnapshotSavedForGesture = false
                currentStroke?.let { finished ->
                    if (finished.points.isNotEmpty()) {
                        pushUndoSnapshot()
                        strokes.add(finished)
                        hasChanges = true
                        onHistoryChanged?.invoke()
                    }
                }
                currentStroke = null
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(e)
    }

    private fun computeFocus(e: MotionEvent): Pair<Float, Float> {
        var sumX = 0f
        var sumY = 0f
        val count = e.pointerCount
        for (i in 0 until count) {
            sumX += e.getX(i)
            sumY += e.getY(i)
        }
        return if (count > 0) (sumX / count) to (sumY / count) else 0f to 0f
    }

    private fun updateMultiFocus(e: MotionEvent) {
        val (fx, fy) = computeFocus(e)
        lastMultiFocusX = fx
        lastMultiFocusY = fy
    }

    private fun updateMultiFocusExcluding(e: MotionEvent, excludeIndex: Int) {
        var sumX = 0f
        var sumY = 0f
        var count = 0
        for (i in 0 until e.pointerCount) {
            if (i == excludeIndex) continue
            sumX += e.getX(i)
            sumY += e.getY(i)
            count++
        }
        if (count > 0) {
            lastMultiFocusX = sumX / count
            lastMultiFocusY = sumY / count
        }
    }

    private fun eraseAt(pdfX: Float, pdfY: Float, scale: Float) {
        val p = PointF(pdfX, pdfY)
        val eraserRadiusPdf = eraserRadiusPx / scale
        var anyErased = false

        // Find if any stroke intersects before mutating so we only snapshot undo once per gesture
        val toRemove = mutableSetOf<Stroke>()
        for (stroke in strokes) {
            if (stroke.points.isEmpty()) continue
            val hitRadius = eraserRadiusPdf + stroke.width / 2f
            if (stroke.points.size == 1) {
                if (distance(p, stroke.points[0]) < hitRadius) {
                    toRemove.add(stroke)
                }
                continue
            }
            for (i in 0 until stroke.points.size - 1) {
                if (distanceToSegment(p, stroke.points[i], stroke.points[i + 1]) < hitRadius) {
                    toRemove.add(stroke)
                    break
                }
            }
        }

        if (toRemove.isNotEmpty()) {
            if (!eraserSnapshotSavedForGesture) {
                pushUndoSnapshot()
                eraserSnapshotSavedForGesture = true
            }
            strokes.removeAll(toRemove)
            anyErased = true
            hasChanges = true
            onHistoryChanged?.invoke()
        }

        if (anyErased) {
            invalidate()
        }
    }

    private fun distanceToSegment(p: PointF, a: PointF, b: PointF): Float {
        val l2 = (b.x - a.x) * (b.x - a.x) + (b.y - a.y) * (b.y - a.y)
        if (l2 == 0f) return distance(p, a)

        var t = ((p.x - a.x) * (b.x - a.x) + (p.y - a.y) * (b.y - a.y)) / l2
        t = t.coerceIn(0f, 1f)

        val projection = PointF(a.x + t * (b.x - a.x), a.y + t * (b.y - a.y))
        return distance(p, projection)
    }

    private fun distance(p1: PointF, p2: PointF): Float {
        return hypot(p1.x - p2.x, p1.y - p2.y)
    }

    companion object {
        private const val MAX_HISTORY = 30

        /**
         * Converts a PDF-space RGB color into the display color shown in Dark Mode,
         * matching PdfEngine::applyDarkMode() in core/src/pdf_engine.cpp.
         */
        fun toDisplayColor(pdfColor: Int, darkMode: Boolean): Int {
            if (!darkMode) return pdfColor
            val r = Color.red(pdfColor)
            val g = Color.green(pdfColor)
            val b = Color.blue(pdfColor)
            val nr = ((255f - r) * 0.85f + 20f).toInt().coerceIn(0, 255)
            val ng = ((255f - g) * 0.85f + 20f).toInt().coerceIn(0, 255)
            val nb = ((255f - b) * 0.85f + 20f).toInt().coerceIn(0, 255)
            return Color.rgb(nr, ng, nb)
        }
    }
}
