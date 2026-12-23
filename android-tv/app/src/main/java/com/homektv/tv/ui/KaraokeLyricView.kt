package com.homektv.tv.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.SystemClock
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import com.homektv.tv.R
import com.homektv.tv.player.LyricLine
import com.homektv.tv.player.LyricSweepCalculator

/**
 * 经典 KTV 双层描边逐字扫光歌词视图（与 H5 KaraokeLyricSurface 1:1 对齐）。
 * 支持 LEFT / CENTER / RIGHT 对齐、未唱白字厚黑描边、已唱亮蓝 #29A9FF 深蓝描边、自适应缩放与顶部 4 点节奏倒计时。
 */
class KaraokeLyricView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    enum class Alignment { LEFT, CENTER, RIGHT }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD_ITALIC)
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 50f, resources.displayMetrics)
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD_ITALIC)
        textSize = fillPaint.textSize
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        strokeWidth = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 5.5f, resources.displayMetrics)
        setShadowLayer(6f, 0f, 3f, 0xCC000000.toInt())
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pendingColor = context.getColor(android.R.color.white)
    private val pendingStrokeColor = 0xEB000000.toInt()
    private val activeColor = context.getColor(R.color.karaoke_lyric_blue)
    private val activeStrokeColor = 0xFF0B2442.toInt()

    private var alignment: Alignment = Alignment.CENTER
    private var lineActive: Boolean = true
    private var countdownDots: Int = 0
    private var countdownAlignRight: Boolean = false
    private var reserveCountdownBand: Boolean = false

    private var line: LyricLine? = null
    private var lineEndMs = 0L
    private var sampledPositionMs = 0L
    private var sampledAtMs = 0L
    private var playing = false
    private var cachedTotalWidth = 0f
    private var cachedLeft = 0f
    private var cachedBaseline = 0f
    private var cachedAnchors: List<LyricSweepCalculator.Anchor> = emptyList()

    fun setAlignment(value: Alignment) {
        if (alignment == value) return
        alignment = value
        rebuildLayoutCache(width, height)
        invalidate()
    }

    fun setLineActive(value: Boolean) {
        if (lineActive == value) return
        lineActive = value
        invalidate()
    }

    fun setReserveCountdownBand(value: Boolean) {
        if (reserveCountdownBand == value) return
        reserveCountdownBand = value
        adjustTextSize(width, height)
        rebuildLayoutCache(width, height)
        invalidate()
    }

    fun setCountdown(dots: Int, alignRight: Boolean) {
        val clamped = dots.coerceIn(0, 4)
        if (countdownDots == clamped && countdownAlignRight == alignRight) return
        countdownDots = clamped
        countdownAlignRight = alignRight
        invalidate()
    }

    fun setLine(value: LyricLine?, endMs: Long) {
        if (line == value && lineEndMs == endMs) return
        line = value
        lineEndMs = maxOf(endMs, (value?.startMs ?: 0L) + 1L)
        contentDescription = value?.text.orEmpty()
        adjustTextSize(width, height)
        rebuildLayoutCache(width, height)
        invalidate()
    }

    fun updatePlayback(positionMs: Long, isPlaying: Boolean) {
        sampledPositionMs = positionMs
        sampledAtMs = SystemClock.elapsedRealtime()
        playing = isPlaying
        invalidate()
    }

    fun stopAnimation() {
        playing = false
        line = null
        countdownDots = 0
        cachedTotalWidth = 0f
        cachedLeft = 0f
        cachedBaseline = 0f
        cachedAnchors = emptyList()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        adjustTextSize(w, h)
        rebuildLayoutCache(w, h)
    }

    private fun countdownBandHeightPx(): Float =
        if (reserveCountdownBand) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 28f, resources.displayMetrics) else 0f

    private fun horizontalPadPx(): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 12f, resources.displayMetrics)

    private fun rebuildLayoutCache(w: Int, h: Int) {
        val current = line
        val text = current?.text.orEmpty()
        if (current == null || text.isEmpty() || w <= 0 || h <= 0) {
            cachedTotalWidth = 0f
            cachedLeft = 0f
            cachedBaseline = 0f
            cachedAnchors = emptyList()
            return
        }
        val totalWidth = fillPaint.measureText(text)
        val pad = horizontalPadPx()
        val bandTop = countdownBandHeightPx()
        val textAreaH = (h - bandTop).coerceAtLeast(1f)
        cachedTotalWidth = totalWidth
        cachedLeft = when (alignment) {
            Alignment.LEFT -> pad.coerceAtMost((w - totalWidth).coerceAtLeast(0f))
            Alignment.RIGHT -> (w - totalWidth - pad).coerceAtLeast(0f)
            Alignment.CENTER -> ((w - totalWidth) / 2f).coerceAtLeast(0f)
        }
        cachedBaseline = bandTop + textAreaH / 2f - (fillPaint.ascent() + fillPaint.descent()) / 2f
        cachedAnchors = buildAnchors(current, text, totalWidth)
    }

    private fun adjustTextSize(w: Int, h: Int) {
        if (h <= 0) return
        val baseSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 50f, resources.displayMetrics)
        fillPaint.textSize = baseSize
        val fm = fillPaint.fontMetrics
        val textHeight = fm.descent - fm.ascent
        val availHeight = (h - countdownBandHeightPx()).coerceAtLeast(1f)
        val maxAllowedHeight = availHeight * 0.84f
        var scale = if (textHeight > maxAllowedHeight && maxAllowedHeight > 0f) {
            maxAllowedHeight / textHeight
        } else 1f

        val currentText = line?.text.orEmpty()
        if (w > 0 && currentText.isNotEmpty()) {
            fillPaint.textSize = baseSize * scale
            val textWidth = fillPaint.measureText(currentText)
            val maxAllowedWidth = (w - horizontalPadPx() * 2f).coerceAtLeast(w * 0.82f)
            if (textWidth > maxAllowedWidth && maxAllowedWidth > 0f) {
                scale *= (maxAllowedWidth / textWidth)
            }
        }
        val finalSize = baseSize * scale.coerceIn(0.35f, 1f)
        fillPaint.textSize = finalSize
        strokePaint.textSize = finalSize
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (countdownDots > 0) {
            drawCountdownDots(canvas)
        }
        val current = line ?: return
        val text = current.text
        if (text.isEmpty()) return
        if (cachedAnchors.isEmpty() && width > 0 && height > 0) {
            rebuildLayoutCache(width, height)
        }
        val totalWidth = cachedTotalWidth
        val left = cachedLeft
        val baseline = cachedBaseline
        val position = sampledPositionMs + if (playing) SystemClock.elapsedRealtime() - sampledAtMs else 0L

        strokePaint.color = pendingStrokeColor
        canvas.drawText(text, left, baseline, strokePaint)
        fillPaint.color = pendingColor
        canvas.drawText(text, left, baseline, fillPaint)

        if (lineActive) {
            val revealed = LyricSweepCalculator.offsetAt(position, cachedAnchors, totalWidth)
            if (revealed > 0f) {
                val strokePad = strokePaint.strokeWidth + 8f
                val clipRight = if (revealed >= totalWidth) left + totalWidth + strokePad else left + revealed + 2f
                canvas.save()
                canvas.clipRect(left - strokePad, -strokePad, clipRight, height.toFloat() + strokePad)
                strokePaint.color = activeStrokeColor
                canvas.drawText(text, left, baseline, strokePaint)
                fillPaint.color = activeColor
                canvas.drawText(text, left, baseline, fillPaint)
                canvas.restore()
            }
            if (playing && position < lineEndMs) postInvalidateOnAnimation()
        }
    }

    private fun drawCountdownDots(canvas: Canvas) {
        val density = resources.displayMetrics.density
        val radius = 6.5f * density
        val gap = 10f * density
        val pad = horizontalPadPx()
        val activeOuter = radius * 1.2f + 1.6f * density
        val cy = (countdownBandHeightPx() / 2f).coerceAtLeast(activeOuter + 1f * density)
        val totalDotsW = 4 * (radius * 2f) + 3 * gap
        val startX = if (countdownAlignRight) (width - pad - totalDotsW + radius) else (pad + radius)
        for (i in 0 until 4) {
            val active = i < countdownDots
            val r = if (active) radius * 1.2f else radius
            val cx = startX + i * (radius * 2f + gap)
            dotPaint.style = Paint.Style.FILL
            dotPaint.color = if (active) activeColor else 0x44FFFFFF
            canvas.drawCircle(cx, cy, r, dotPaint)
            dotPaint.style = Paint.Style.STROKE
            dotPaint.strokeWidth = 1.6f * density
            dotPaint.color = if (active) pendingColor else 0xA8000000.toInt()
            canvas.drawCircle(cx, cy, r, dotPaint)
        }
    }

    private fun buildAnchors(current: LyricLine, text: String, totalWidth: Float): List<LyricSweepCalculator.Anchor> {
        val anchors = ArrayList<LyricSweepCalculator.Anchor>(current.words.size + 2)
        anchors.add(LyricSweepCalculator.Anchor(current.startMs, 0f))
        var prefixLength = 0
        current.words.forEach { word ->
            val end = prefixLength.coerceAtMost(text.length)
            anchors.add(
                LyricSweepCalculator.Anchor(
                    word.startMs,
                    fillPaint.measureText(text, 0, end),
                ),
            )
            prefixLength += word.text.length
        }
        anchors.add(LyricSweepCalculator.Anchor(lineEndMs, totalWidth))
        return anchors
    }
}
