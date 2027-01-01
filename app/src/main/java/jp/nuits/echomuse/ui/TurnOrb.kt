package jp.nuits.echomuse.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View
import android.widget.FrameLayout
import jp.nuits.echomuse.R
import jp.nuits.echomuse.service.Turn
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/** Time left, shown by the length of the ring. */
internal data class Countdown(val endsAtMs: Long, val totalMs: Long) {
    fun leftMs(now: Long = SystemClock.uptimeMillis()) = (endsAtMs - now).coerceIn(0L, totalMs)

    companion object {
        fun of(seconds: Int, totalSeconds: Int = seconds) =
            Countdown(SystemClock.uptimeMillis() + seconds * 1000L, totalSeconds * 1000L)
    }
}

/** What the circle shows behind the ring. */
internal sealed interface Disc {
    enum class Look { NORMAL, DIMMED, GRAY }
    data class Face(val look: Look = Look.NORMAL) : Disc
    data class Initial(val name: String) : Disc
    data class Icon(val id: Int) : Disc
    data class Seconds(val value: Int, val unit: String) : Disc
    data class Percent(val value: Int) : Disc
    data class Take(val index: Int, val total: Int) : Disc
    /** The content is set by the owner of the circle. */
    data object Own : Disc
}

internal val Turn.color: Int
    get() = when (this) {
        Turn.WAIT, Turn.COUNT -> Color.WHITE
        Turn.MUSE -> 0xFF34D399.toInt()
        Turn.GO, Turn.LAST -> Tone.go
        Turn.THINK -> 0xFFA78BFA.toInt()
        Turn.GOT, Turn.TRAIN -> Tone.mint
        Turn.MISSED, Turn.WARN -> 0xFFF59E0B.toInt()
        Turn.BAD -> 0xFFEF4444.toInt()
        Turn.OFF -> 0x66FFFFFF
    }

internal val Turn.textColor: Int
    get() = when (this) {
        Turn.WAIT, Turn.COUNT, Turn.TRAIN, Turn.OFF -> Tone.text2
        Turn.MUSE -> 0xFF7BE9BE.toInt()
        Turn.GO, Turn.LAST -> 0xFF55E2FF.toInt()
        Turn.THINK -> 0xFFCDBFFF.toInt()
        Turn.GOT -> Tone.mint
        Turn.MISSED, Turn.WARN -> Tone.amber
        Turn.BAD -> Tone.pink
    }

/**
 * The big circle of every voice screen. Its ring and the mark at its bottom show whose turn it is.
 * Place it at (0, 0). The ring is centred on (240, 240) and the glow needs the room around it.
 */
internal class TurnOrb(context: Context, private val showMark: Boolean = true) : FrameLayout(context) {
    /** The round area inside the ring, 420 wide. */
    val disc = FrameLayout(context).apply {
        outlineProvider = circleOutline
        clipToOutline = true
    }
    private val glow = GlowView(context)
    private val content = DiscView(context)
    private val ring = RingView(context, showMark)

    init {
        addView(glow, LayoutParams(WIDTH, HEIGHT))
        place(disc, 30, 30, 420, 420)
        disc.addView(content, LayoutParams(420, 420))
        addView(ring, LayoutParams(WIDTH, HEIGHT))
    }

    fun show(turn: Turn, shown: Disc, countdown: Countdown? = null, percent: Int = 0) {
        glow.visibility = if (turn.speakNow) View.VISIBLE else View.GONE
        ring.show(turn, countdown, percent)
        content.visibility = if (shown == Disc.Own) View.GONE else View.VISIBLE
        content.show(shown, raised = showMark && hasMark(turn))
    }

    companion object {
        const val WIDTH = 532
        const val HEIGHT = 480
    }
}

private fun hasMark(turn: Turn) = turn.speakNow || turn == Turn.GOT || turn == Turn.MISSED

private const val FRAME_MS = 33L

private class GlowView(context: Context) : View(context) {
    private val paint = Paint().apply {
        // Only outside the ring, because the circle inside is see-through.
        style = Paint.Style.STROKE
        strokeWidth = 80f
        // The light falls off around the edge of the ring like a blurred shadow.
        val colors = IntArray(9) { i ->
            val r = 200f + i * 12.5f
            val share = 1f / (1f + exp((r - 232f) / 17f))
            Color.argb((255 * .62f * share).toInt(), 0, 212, 255)
        }.also { it[8] = 0x0000D4FF }
        val stops = FloatArray(9) { i -> (200f + i * 12.5f) / 300f }
        shader = RadialGradient(240f, 240f, 300f, colors, stops, Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) = canvas.drawCircle(240f, 240f, 260f, paint)
}

/** The double ring and, on guided voice screens, the mark. */
private class RingView(context: Context, private val showMark: Boolean) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val bounds = RectF()
    private val mark = MarkPainter(context)
    private var turn = Turn.OFF
    private var countdown: Countdown? = null
    private var percent = 0
    private var since = 0L

    fun show(turn: Turn, countdown: Countdown?, percent: Int) {
        if (this.turn != turn) since = SystemClock.uptimeMillis()
        if (this.turn == turn && this.countdown == countdown && this.percent == percent) return
        this.turn = turn
        this.countdown = countdown
        this.percent = percent
        invalidate()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE) invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val t = (now - since) / 1000f
        val color = turn.color
        var moving = true
        when (turn) {
            Turn.WAIT, Turn.THINK -> {
                rings(canvas, color, .24f, .1f)
                rim(canvas, color, 1f, 10f, t / 1.3f * 360f - 90f, 80f)
            }
            Turn.COUNT, Turn.LAST -> {
                rings(canvas, color, .24f, .1f)
                val left = countdown?.let { it.leftMs(now) / it.totalMs.toFloat() } ?: 1f
                // The gap opens at the top and grows clockwise.
                rim(canvas, color, 1f, if (turn == Turn.LAST) 14f else 10f, 270f - 360f * left, 360f * left)
            }
            Turn.TRAIN -> {
                rings(canvas, color, .24f, .1f)
                paint.strokeCap = Paint.Cap.ROUND
                rim(canvas, color, 1f, 10f, -90f, 3.6f * percent.coerceAtLeast(1))
                paint.strokeCap = Paint.Cap.BUTT
                moving = false
            }
            Turn.MUSE -> {
                val pulse = .75f + .25f * sin(t * 2 * PI / .9).toFloat()
                rings(canvas, color, pulse, .4f * pulse)
            }
            Turn.GO -> {
                rim(canvas, color, 1f, 14f)
                circle(canvas, color, .4f, 222f, 4f)
                moving = showMark
            }
            else -> {
                rings(canvas, color, 1f, .4f)
                moving = false
            }
        }
        if (showMark && hasMark(turn)) mark.draw(canvas, 240f, 371f, turn)
        if (moving) postInvalidateDelayed(FRAME_MS)
    }

    private fun rings(canvas: Canvas, color: Int, rimAlpha: Float, outerAlpha: Float) {
        circle(canvas, color, outerAlpha, 222f, 4f)
        rim(canvas, color, rimAlpha, 10f)
    }

    private fun circle(canvas: Canvas, color: Int, alpha: Float, radius: Float, width: Float) =
        arc(canvas, color, alpha, radius, width, 0f, 360f)

    private fun rim(canvas: Canvas, color: Int, alpha: Float, width: Float, start: Float = 0f, sweep: Float = 360f) =
        arc(canvas, color, alpha, 215f, width, start, sweep)

    private fun arc(canvas: Canvas, color: Int, alpha: Float, radius: Float, width: Float, start: Float, sweep: Float) {
        bounds.set(240f - radius, 240f - radius, 240f + radius, 240f + radius)
        paint.strokeWidth = width
        paint.color = color
        paint.alpha = (Color.alpha(color) * alpha).toInt()
        canvas.drawArc(bounds, start, sweep, false, paint)
    }
}

/** Microphone with moving bars = speak now, check = heard, exclamation mark = not heard. */
internal class MarkPainter(private val context: Context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val iconCache = HashMap<Long, android.graphics.drawable.Drawable>()

    fun draw(canvas: Canvas, cx: Float, cy: Float, turn: Turn, small: Boolean = false) {
        val wide = turn.speakNow
        // The small circle is filled with the colour itself, so it needs no shape of its own.
        if (!small) {
            val halfW = if (wide) 102f else 56f
            val halfH = 43f
            paint.color = 0xC709152D.toInt()
            canvas.drawRoundRect(cx - halfW - 7, cy - halfH - 7, cx + halfW + 7, cy + halfH + 7, halfH + 7, halfH + 7, paint)
            paint.color = turn.color
            canvas.drawRoundRect(cx - halfW, cy - halfH, cx + halfW, cy + halfH, halfH, halfH, paint)
        }
        if (!wide) {
            return icon(canvas, if (turn == Turn.GOT) R.drawable.ic_check else R.drawable.ic_bang, cx, cy, if (small) 76 else 58)
        }
        val mic = if (small) 42 else 50
        val barW = if (small) 5f else 7f
        val gap = if (small) 4.5f else 6f
        val barsW = LEVELS.size * barW + (LEVELS.size - 1) * gap
        val space = if (small) 9f else 12f
        var x = cx - (mic + space + barsW) / 2
        icon(canvas, R.drawable.ic_mic, x + mic / 2f, cy, mic)
        x += mic + space
        paint.color = Tone.markInk
        val t = SystemClock.uptimeMillis() / 400.0
        for ((i, level) in LEVELS.withIndex()) {
            val swing = .675f + .325f * sin(t * PI + i * 1.15).toFloat()
            val h = level * (if (small) .8f else 1f) * swing / 2
            canvas.drawRoundRect(x, cy - h, x + barW, cy + h, barW / 2, barW / 2, paint)
            x += barW + gap
        }
    }

    private fun icon(canvas: Canvas, id: Int, cx: Float, cy: Float, size: Int) {
        val key = (id.toLong() shl 32) or (size.toLong() and 0xFFFFFFFFL)
        val drawable = iconCache.getOrPut(key) { context.tinted(id, Tone.markInk, size) }
        canvas.save()
        canvas.translate(cx - size / 2f, cy - size / 2f)
        drawable.draw(canvas)
        canvas.restore()
    }

    private companion object {
        val LEVELS = floatArrayOf(20f, 38f, 56f, 32f, 48f, 26f, 16f)
    }
}

private val light = Typeface.create("sans-serif-light", Typeface.NORMAL)

/** The number alone sits in the middle. Its unit hangs off to the right. */
internal fun drawNumber(
    canvas: Canvas, paint: Paint, cx: Float, cy: Float, value: String, size: Float,
    unit: String = "", unitSize: Float = 0f, unitColor: Int = Color.WHITE,
) {
    val ink = Rect()
    paint.textSize = size
    paint.color = Color.WHITE
    paint.typeface = light
    paint.getTextBounds(value, 0, value.length, ink)
    val baseline = cy - ink.exactCenterY()
    canvas.drawText(value, cx - ink.exactCenterX(), baseline, paint)
    if (unit.isEmpty()) return
    val right = cx + ink.width() / 2f
    paint.textSize = unitSize
    paint.color = unitColor
    paint.typeface = Typeface.DEFAULT
    canvas.drawText(unit, right + size * .08f, baseline, paint)
}

/** Muse's face, a letter, a symbol or a number, centred by what is really drawn. */
private class DiscView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ink = Rect()
    private var shown: Disc = Disc.Own
    private var raised = false
    private var drawnFace: Any? = null

    fun show(next: Disc, raised: Boolean) {
        // Without a portrait the circle shows the first letter of Muse.
        val face = MuseFace.bitmap
        val disc = if (next is Disc.Face && face == null) Disc.Initial("Muse") else next
        if (disc == shown && raised == this.raised && drawnFace === face) return
        shown = disc
        this.raised = raised
        drawnFace = face
        setBackgroundColor(if (disc is Disc.Face) Color.WHITE else 0xB809152D.toInt())
        val filter = when ((disc as? Disc.Face)?.look) {
            Disc.Look.DIMMED -> dimmed(.6f, .7f)
            Disc.Look.GRAY -> dimmed(.62f, 0f)
            else -> null
        }
        if (filter == null) setLayerType(LAYER_TYPE_NONE, null)
        else setLayerType(LAYER_TYPE_HARDWARE, Paint().apply { colorFilter = filter })
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val middle = if (raised) 176f else 210f
        when (val d = shown) {
            is Disc.Face -> MuseFace.draw(canvas, 420f)
            is Disc.Initial -> letter(canvas, initialOf(d.name), middle)
            is Disc.Icon -> {
                canvas.translate(135f, middle - 75f)
                context.tinted(d.id, Tone.text2, 150).draw(canvas)
            }
            is Disc.Seconds -> drawNumber(canvas, paint, 210f, middle, d.value.toString(), 172f, d.unit, 42f, Tone.text2)
            is Disc.Percent -> drawNumber(canvas, paint, 210f, middle, d.value.toString(), 172f, "%", 42f, Tone.text2)
            is Disc.Take -> fraction(canvas, d.index.toString(), "/ ${d.total}", middle)
            Disc.Own -> Unit
        }
    }

    private fun use(size: Float, color: Int, face: Typeface) = paint.run {
        textSize = size
        this.color = color
        typeface = face
    }

    private fun letter(canvas: Canvas, value: String, middle: Float) {
        use(150f, Color.WHITE, light)
        paint.getTextBounds(value, 0, value.length, ink)
        canvas.drawText(value, 210f - ink.exactCenterX(), middle - ink.exactCenterY(), paint)
    }

    /** A count such as 3 / 5 is read as one thing, so all of it is centred. */
    private fun fraction(canvas: Canvas, value: String, rest: String, middle: Float) {
        use(60f, Tone.text2, Typeface.DEFAULT)
        paint.getTextBounds(rest, 0, rest.length, ink)
        val restLeft = ink.left
        val restWidth = ink.width()
        use(150f, Color.WHITE, light)
        paint.getTextBounds(value, 0, value.length, ink)
        val left = 210f - (ink.width() + FRACTION_GAP + restWidth) / 2f
        val baseline = middle - ink.exactCenterY()
        canvas.drawText(value, left - ink.left, baseline, paint)
        val restX = left + ink.width() + FRACTION_GAP
        use(60f, Tone.text2, Typeface.DEFAULT)
        canvas.drawText(rest, restX - restLeft, baseline, paint)
    }

    private companion object {
        const val FRACTION_GAP = 20f
    }
}
