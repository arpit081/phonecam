package com.phonecam

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** The look of a camera body: black, off-white engraving, one orange signal lamp. phonecam_app.py has the same colors. */
object Look {
    val CARD = Color.parseColor("#19191B")
    val RAISED = Color.parseColor("#29292C")
    val LINE = Color.parseColor("#14EDEDED")
    val TEXT = Color.parseColor("#EDEDED")
    val SECOND = Color.parseColor("#A1A1A6")
    val INK = Color.parseColor("#141415")
    val SIGNAL = Color.parseColor("#FF6B2C")
    val MEDIUM: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
}

fun View.dp(size: Int) = (size * resources.displayMetrics.density).toInt()

fun rounded(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = radius.toFloat() }

fun View.pressable(shape: GradientDrawable?, radius: Int) {
    background = RippleDrawable(ColorStateList.valueOf(Color.parseColor("#22EDEDED")), shape, rounded(Color.WHITE, radius))
}

fun Context.label(size: Float, color: Int) = TextView(this).apply { textSize = size; setTextColor(color) }

fun Context.button(label: String, fill: Int?, color: Int, onClick: () -> Unit) = label(16f, color).apply {
    text = label
    typeface = Look.MEDIUM
    gravity = Gravity.CENTER
    minHeight = dp(52)
    setPadding(dp(20), dp(12), dp(20), dp(12))
    pressable(fill?.let { rounded(it, dp(12)) }, dp(12))
    accessibilityDelegate = AsButton
    setOnClickListener { onClick() }
}

private object AsButton : View.AccessibilityDelegate() {
    override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(host, info)
        info.className = "android.widget.Button"
    }
}

/** A line of a card: what it is on the left, its value on the right. */
class Row(context: Context, name: String, icon: Int = 0, onClick: () -> Unit) : LinearLayout(context) {
    val title = context.label(16f, Look.TEXT).apply { text = name }
    val value = context.label(15f, Look.SECOND).apply {
        gravity = Gravity.END
        setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, icon, 0)
        compoundDrawablePadding = dp(8)
    }

    init {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(56)
        setPadding(dp(16), dp(12), dp(16), dp(12))
        pressable(null, 0)
        addView(title)
        addView(value, LayoutParams(0, -2, 1f).apply { marginStart = dp(16) })
        accessibilityDelegate = AsButton
        setOnClickListener { onClick() }
    }
}

/** Rows on one surface, with hairlines between those that are visible. */
class Card(context: Context, vararg rows: Row) : LinearLayout(context) {
    init {
        orientation = VERTICAL
        background = rounded(Look.CARD, dp(16))
        clipToOutline = true
        dividerDrawable = GradientDrawable().apply { setColor(Look.LINE); setSize(0, 1) }
        dividerPadding = dp(16)
        showDividers = SHOW_DIVIDER_MIDDLE
        rows.forEach { addView(it, LayoutParams(-1, -2)) }
    }

    fun hideIfEmpty() {
        visibility = if ((0 until childCount).any { getChildAt(it).visibility == VISIBLE }) VISIBLE else GONE
    }
}

/** A lens whose iris opens while the camera is on, with a signal lamp beside it. */
class LensView(context: Context) : View(context) {
    var engraving = ""
        set(text) { field = text; invalidate() }
    var open = false
        set(value) {
            if (field == value) return
            field = value
            ValueAnimator.ofFloat(opening, if (value) 1f else 0f).apply {
                duration = 350
                interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
                addUpdateListener { opening = it.animatedValue as Float; invalidate() }
                start()
            }
        }
    private var opening = 0f // 0 is closed
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO } // the text below says the same

    override fun onDraw(canvas: Canvas) {
        val r = min(width, height) / 2f
        canvas.translate(width / 2f, height / 2f)

        // The barrel, lit from above
        disk(canvas, r * .96f, LinearGradient(0f, -r, 0f, r, 0xFF4A4A4E.toInt(), 0xFF141415.toInt(), Shader.TileMode.CLAMP))
        disk(canvas, r * .945f, LinearGradient(0f, -r, 0f, r, 0xFF2A2A2D.toInt(), 0xFF1B1B1D.toInt(), Shader.TileMode.CLAMP))
        disk(canvas, r * .72f, LinearGradient(0f, -r * .7f, 0f, r * .7f, 0xFF050506.toInt(), 0xFF3C3C40.toInt(), Shader.TileMode.CLAMP))
        disk(canvas, r * .70f, LinearGradient(0f, -r * .7f, 0f, r * .7f, 0xFF0B0B0C.toInt(), 0xFF1D1D1F.toInt(), Shader.TileMode.CLAMP))

        paint.color = Look.SECOND
        paint.textSize = r * .085f
        paint.letterSpacing = .08f
        paint.typeface = Look.MEDIUM
        paint.textAlign = Paint.Align.CENTER
        path.reset()
        path.addArc(RectF(-r * .8f, -r * .8f, r * .8f, r * .8f), 180f, 180f)
        canvas.drawTextOnPath(engraving, path, 0f, 0f, paint)

        // The glass: dark, with the colored reflections of its coating
        val glass = r * .58f
        disk(canvas, glass, RadialGradient(0f, 0f, glass, intArrayOf(0xFF1A1426.toInt(), 0xFF0C1420.toInt(), 0xFF050507.toInt()),
            floatArrayOf(0f, .55f, 1f), Shader.TileMode.CLAMP))
        glow(canvas, -r * .16f, -r * .18f, r * .24f, 0x667A5CC8)
        glow(canvas, r * .14f, r * .2f, r * .18f, 0x5538A08A)
        glow(canvas, r * .05f, -r * .02f, r * .1f, 0x40E0A050)
        iris(canvas, glass, glass * (.1f + .84f * opening))

        // The window that the room reflects in
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = r * .022f
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = 0x38FFFFFF
        canvas.drawArc(RectF(-r * .5f, -r * .5f, r * .5f, r * .5f), 205f, 48f, false, paint)
        paint.style = Paint.Style.FILL

        // The lamp
        val x = r * .845f * cos(PI / 4).toFloat()
        paint.color = 0xFF0A0A0B.toInt()
        canvas.drawCircle(x, x, r * .05f, paint)
        paint.color = if (open) Look.SIGNAL else 0xFF3A2A22.toInt()
        canvas.drawCircle(x, x, r * .034f, paint)
    }

    private fun disk(canvas: Canvas, radius: Float, shader: Shader) {
        paint.color = Color.BLACK
        paint.shader = shader
        canvas.drawCircle(0f, 0f, radius, paint)
        paint.shader = null
    }

    private fun glow(canvas: Canvas, x: Float, y: Float, radius: Float, color: Int) {
        paint.color = Color.BLACK
        paint.shader = RadialGradient(x, y, radius, color, color and 0xFFFFFF, Shader.TileMode.CLAMP)
        canvas.drawCircle(x, y, radius, paint)
        paint.shader = null
    }

    /** Each blade covers the area between one side of the opening, made longer, and the rim. */
    private fun iris(canvas: Canvas, rim: Float, hole: Float) {
        val turn = (.9 * opening).toFloat() // blades swing as they open
        canvas.save()
        path.reset()
        path.addCircle(0f, 0f, rim, Path.Direction.CW)
        canvas.clipPath(path)
        fun point(i: Int, radius: Float): Pair<Float, Float> {
            val angle = 2 * PI * i / BLADES + turn
            return (radius * cos(angle)).toFloat() to (radius * sin(angle)).toFloat()
        }
        path.reset()
        path.fillType = Path.FillType.EVEN_ODD
        path.addCircle(0f, 0f, rim * 1.02f, Path.Direction.CW)
        for (i in 0 until BLADES) point(i, hole).let { (x, y) -> if (i == 0) path.moveTo(x, y) else path.lineTo(x, y) }
        path.close()
        paint.color = Color.BLACK
        paint.shader = LinearGradient(-rim, -rim, rim, rim, 0xFF333336.toInt(), 0xFF161618.toInt(), Shader.TileMode.CLAMP)
        canvas.drawPath(path, paint)
        paint.shader = null
        path.fillType = Path.FillType.WINDING
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = rim * .012f
        paint.color = 0xFF060607.toInt()
        for (i in 0 until BLADES) {
            val (x1, y1) = point(i, hole)
            val (x2, y2) = point(i + 1, hole)
            val length = 2 * rim / (hole * 2 * sin(PI / BLADES).toFloat())
            canvas.drawLine(x1, y1, x1 + (x2 - x1) * length, y1 + (y2 - y1) * length, paint)
        }
        paint.style = Paint.Style.FILL
        canvas.restore()
    }

    private companion object {
        const val BLADES = 7
    }
}

/** The corner marks of a viewfinder. */
class FrameMarks(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(3).toFloat()
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Look.TEXT
    }
    private val path = Path()

    override fun onDraw(canvas: Canvas) {
        val side = min(width, height) * .32f
        val arm = dp(28).toFloat()
        canvas.translate(width / 2f, height / 2f)
        repeat(4) {
            path.reset()
            path.moveTo(-side, -side + arm)
            path.lineTo(-side, -side)
            path.lineTo(-side + arm, -side)
            canvas.drawPath(path, paint)
            canvas.rotate(90f)
        }
    }
}
