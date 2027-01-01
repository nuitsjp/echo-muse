package jp.nuits.echomuse.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ReplacementSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import jp.nuits.echomuse.R
import kotlin.math.roundToInt

// Shared pieces of the screens. Sizes are in the 960x480 design space that MainActivity scales to the panel.

internal object Tone {
    val mint = 0xFF9AF4E3.toInt()
    val ink = 0xFF072E36.toInt()
    val text2 = 0xFFD4DAEF.toInt()
    val text3 = 0xFFB4C1DF.toInt()
    val amber = 0xFFFFD38A.toInt()
    val pink = 0xFFFF949A.toInt()
    val danger = 0xFFFA686D.toInt()
    /** "Speak now", and nothing else. */
    val go = 0xFF00D4FF.toInt()
    val markInk = 0xFF04222B.toInt()
    const val glass = 0x13FFFFFF
    const val edge = 0x2BFFFFFF
}

internal fun FrameLayout.place(view: View, x: Int, y: Int, w: Int, h: Int) {
    addView(view, FrameLayout.LayoutParams(w, h).apply { leftMargin = x; topMargin = y })
}

internal fun shape(
    fill: Int, radius: Float, edge: Int = 0, edgeWidth: Int = 1, dash: Float = 0f,
): GradientDrawable = GradientDrawable().apply {
    cornerRadius = radius
    setColor(fill)
    if (edge != 0) setStroke(edgeWidth, edge, dash, dash)
}

internal fun Context.text(
    value: CharSequence, size: Int, color: Int = Color.WHITE, bold: Boolean = false,
    gravity: Int = Gravity.START or Gravity.CENTER_VERTICAL, lines: Int = 1, lineHeight: Int = 0,
) = TextView(this).apply {
    text = value
    setTextSize(TypedValue.COMPLEX_UNIT_PX, size.toFloat())
    setTextColor(color)
    this.gravity = gravity
    includeFontPadding = false
    isFallbackLineSpacing = false
    maxLines = lines
    ellipsize = TextUtils.TruncateAt.END
    if (bold) typeface = Typeface.DEFAULT_BOLD
    if (lineHeight > 0) {
        // Android adds the extra height only between lines. Half of it belongs above the first one and below the last one.
        val extra = lineHeight - paint.getFontMetricsInt(null)
        this.lineHeight = lineHeight
        if (extra > 0) setPadding(0, extra / 2, 0, extra - extra / 2)
    }
}

/** Shrinks the text until its longest line fits into [width]. */
internal fun TextView.fit(width: Int, smallest: Int = 14) = apply {
    val widest = text.toString().split('\n').maxOf { paint.measureText(it) }
    if (widest > width) {
        setTextSize(TypedValue.COMPLEX_UNIT_PX, (textSize * width / widest).coerceAtLeast(smallest.toFloat()))
    }
}

internal fun Context.tinted(id: Int, color: Int, size: Int): Drawable = getDrawable(id)!!.mutate().apply {
    setTint(color)
    setBounds(0, 0, size, size)
}

internal fun Context.icon(id: Int, color: Int = Color.WHITE) = ImageView(this).apply {
    setImageDrawable(tinted(id, color, 24))
}

internal fun Context.roundButton(id: Int, description: String, icon: Int = 26, action: (() -> Unit)?) =
    FrameLayout(this).apply {
        background = shape(Tone.glass, 99f, Tone.edge)
        addView(icon(id), FrameLayout.LayoutParams(icon, icon, Gravity.CENTER))
        contentDescription = description
        if (action == null) {
            alpha = .38f
            isEnabled = false
        } else {
            setOnClickListener { action() }
        }
    }

internal enum class PillStyle(val fill: Int, val edge: Int, val text: Int) {
    PLAIN(Tone.glass, Tone.edge, Color.WHITE),
    GO(Tone.mint, 0, Tone.ink),
    OUTLINE(Tone.glass, Tone.mint, Tone.mint),
    DANGER(Tone.glass, Tone.edge, Tone.pink),
    DANGER_GO(Tone.pink, 0, 0xFF3A0A12.toInt()),
    END(Tone.danger, 0, 0xFF240D14.toInt()),
}

/** A button. [width] is what the label may use in all, so that it can shrink to fit. */
internal fun Context.pill(
    label: String, size: Int, width: Int, style: PillStyle = PillStyle.PLAIN,
    lead: Int = 0, leadSize: Int = 24, tail: Int = 0, face: Int = 0, enabled: Boolean = true, action: () -> Unit,
) = LinearLayout(this).apply {
    gravity = Gravity.CENTER
    background = shape(style.fill, 99f, style.edge)
    var room = width - 28
    fun side(view: View, sideSize: Int, before: Boolean) {
        addView(view, LinearLayout.LayoutParams(sideSize, sideSize).apply { if (before) marginEnd = 10 else marginStart = 6 })
        room -= sideSize + 10
    }
    if (face > 0) side(FaceView(context), face, true)
    if (lead != 0) side(icon(lead, style.text), leadSize, true)
    val words = text(label, size, style.text, bold = true)
    addView(words)
    if (tail != 0) side(icon(tail, style.text), 20, false)
    words.fit(room)
    contentDescription = label
    isEnabled = enabled
    if (!enabled) alpha = .42f
    setOnClickListener { action() }
}

/** Muse's portrait, shared by every place that shows it. */
internal object MuseFace {
    var bitmap: Bitmap? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val target = RectF()

    /** The portrait sits in a white circle of 420 with the margins of the standby screen. */
    fun draw(canvas: Canvas, size: Float) {
        val image = bitmap ?: return
        val k = size / 420f
        target.set(19 * k, 38 * k, 401 * k, 420 * k)
        canvas.drawBitmap(image, null, target, paint)
    }
}

/** Muse's face as a small mark. Every control that carries it starts a conversation with Muse. */
internal class FaceView(context: Context, private val gray: Boolean = false) : View(context) {
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        color = 0x8CFFFFFF.toInt()
    }

    init {
        setBackgroundColor(Color.WHITE)
        outlineProvider = circleOutline
        clipToOutline = true
        if (gray) setLayerType(LAYER_TYPE_HARDWARE, Paint().apply { colorFilter = dimmed(.75f, .15f) })
    }

    override fun onDraw(canvas: Canvas) {
        MuseFace.draw(canvas, width.toFloat())
        canvas.drawCircle(width / 2f, height / 2f, width / 2f - 1f, edge)
    }
}

internal val circleOutline = object : ViewOutlineProvider() {
    override fun getOutline(view: View, outline: Outline) = outline.setOval(0, 0, view.width, view.height)
}

internal fun dimmed(brightness: Float, saturation: Float) = ColorMatrixColorFilter(
    ColorMatrix().apply {
        setSaturation(saturation)
        postConcat(ColorMatrix().apply { setScale(brightness, brightness, brightness, 1f) })
    },
)

/** The microphone mark in small, for the lines that tell people to wait for it. Written as `[mic]` in the strings. */
private class MicSpan(private val context: Context) : ReplacementSpan() {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?) =
        72 - indent(text, start)

    /** No gap in front of the mark at the beginning of a line. */
    private fun indent(text: CharSequence, start: Int) = if (start == 0 || text[start - 1] == '\n') 7 else 0

    override fun draw(
        canvas: Canvas, text: CharSequence, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint,
    ) {
        canvas.save()
        canvas.translate(x + 7f - indent(text, start), y - 22f)
        fill.color = Tone.go
        canvas.drawRoundRect(0f, 0f, 58f, 29f, 14.5f, 14.5f, fill)
        fill.color = Tone.markInk
        for ((i, h) in floatArrayOf(8f, 15f, 8f).withIndex()) {
            val left = 33f + i * 6.5f
            canvas.drawRoundRect(left, 14.5f - h / 2, left + 3.5f, 14.5f + h / 2, 1.75f, 1.75f, fill)
        }
        canvas.translate(9f, 4.5f)
        context.tinted(R.drawable.ic_mic, Tone.markInk, 20).draw(canvas)
        canvas.restore()
    }
}

/** An opening bracket that hangs to the left, so that the words below each other start at the same edge. */
private class HangingBracket : ReplacementSpan() {
    override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?) =
        (paint.measureText(text, start, end) - paint.textSize * HANG).roundToInt()

    override fun draw(
        canvas: Canvas, text: CharSequence, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint,
    ) = canvas.drawText(text, start, end, x - paint.textSize * HANG, y.toFloat(), paint)

    private companion object {
        const val HANG = .45f
    }
}

internal fun Context.withMic(value: String): CharSequence {
    val out = SpannableString(value)
    var at = value.indexOf(MIC)
    while (at >= 0) {
        out.setSpan(MicSpan(this), at, at + MIC.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        at = value.indexOf(MIC, at + MIC.length)
    }
    return out
}

internal fun hanging(value: String): CharSequence {
    val out = SpannableString(value)
    value.forEachIndexed { i, c ->
        if (c == '「' && (i == 0 || value[i - 1] == '\n')) {
            out.setSpan(HangingBracket(), i, i + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }
    return out
}

private const val MIC = "[mic]"

/** The first letter of a name, which stands for the person. */
internal fun initialOf(name: String): String =
    if (name.isEmpty()) "" else String(Character.toChars(name.codePointAt(0))).uppercase()

/** The lake of the standby screen, out of focus. The sun is painted out because Muse's circle normally covers it. */
internal class Backdrop(context: Context) : View(context) {
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val target = RectF()

    override fun onDraw(canvas: Canvas) {
        val image = picture(context)
        val scale = maxOf(1128f / image.width, (height + 86f) / image.height)
        val w = image.width * scale
        val h = image.height * scale
        target.set(480f - w / 2, height / 2f - h / 2, 480f + w / 2, height / 2f + h / 2)
        canvas.drawBitmap(image, null, target, paint)
        canvas.drawColor(0x88091530.toInt())
    }

    companion object {
        @Volatile
        private var cached: Bitmap? = null

        /** Pre-builds the blurred backdrop bitmap off the UI thread so first-open has zero jank. */
        fun warmUp(context: Context) {
            picture(context.applicationContext)
        }

        /** Shrinking and enlarging again blurs the picture without a blur pass on every frame. */
        @Synchronized
        private fun picture(context: Context): Bitmap = cached ?: run {
            val source = BitmapFactory.decodeResource(context.resources, R.drawable.lake)
            val sharp = Bitmap.createScaledBitmap(source, 274, 137, true).copy(Bitmap.Config.ARGB_8888, true)
            val canvas = Canvas(sharp)
            val k = 4f
            fun glow(x: Float, y: Float, radius: Float, colors: IntArray, stops: FloatArray) = canvas.drawCircle(
                (x + 12) / k, (y + 34) / k, radius / k,
                Paint().apply { shader = RadialGradient((x + 12) / k, (y + 34) / k, radius / k, colors, stops, Shader.TileMode.CLAMP) },
            )
            glow(805f, 240f, 120f, intArrayOf(0xFFB97C8C.toInt(), 0xFFB97C8C.toInt(), 0x00B97C8C), floatArrayOf(0f, .43f, 1f))
            glow(790f, 210f, 520f, intArrayOf(0x9E784A8C.toInt(), 0x9E68468C.toInt(), 0x003C3A78), floatArrayOf(0f, .4f, 1f))
            val small = Bitmap.createScaledBitmap(sharp, 91, 46, true)
            Bitmap.createScaledBitmap(small, 274, 137, true).also { cached = it }
        }
    }
}
