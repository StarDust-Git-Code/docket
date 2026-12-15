package app.taskdeck.agenda

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

internal enum class ActionStyle { PRIMARY, OUTLINE, TEXT }
internal enum class Glyph { BACK, REFRESH, SETTINGS, SEND, CHECK, EMPTY_CHECK }

internal class DocketUi(private val context: Context) {
    fun dp(value: Int) = (value * context.resources.displayMetrics.density + 0.5f).toInt()
    fun color(id: Int) = context.getColor(id)
    fun row() = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    fun font(weight: Int): Typeface = when {
        Build.VERSION.SDK_INT >= 28 -> Typeface.create(Typeface.DEFAULT, weight, false)
        weight >= 700 -> Typeface.DEFAULT_BOLD
        weight >= 500 -> Typeface.create("sans-serif-medium", Typeface.NORMAL)
        else -> Typeface.DEFAULT
    }

    fun text(value: String, size: Int, weight: Int = 400, color: Int = R.color.ink) = TextView(context).apply {
        text = value
        textSize = size.toFloat()
        typeface = font(weight)
        setTextColor(this@DocketUi.color(color))
    }

    fun shape(fill: Int, radius: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color(fill))
        cornerRadius = dp(radius).toFloat()
        stroke?.let { setStroke(dp(1), color(it)) }
    }

    fun ripple(fill: Int, radius: Int, stroke: Int? = null) =
        RippleDrawable(ColorStateList.valueOf(color(R.color.press)), shape(fill, radius, stroke),
            shape(android.R.color.white, radius))

    fun line(thickness: Int = 1, color: Int = R.color.rule) = View(context).apply {
        setBackgroundColor(this@DocketUi.color(color))
        layoutParams = LinearLayout.LayoutParams(-1, dp(thickness))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun action(label: String, style: ActionStyle = ActionStyle.TEXT, onClick: () -> Unit) =
        Button(context, null, android.R.attr.borderlessButtonStyle).apply {
            text = label
            isAllCaps = false
            textSize = 14f
            typeface = font(750)
            stateListAnimator = null
            minimumHeight = dp(if (style == ActionStyle.PRIMARY) 52 else 48)
            minHeight = minimumHeight
            minWidth = dp(48)
            setPadding(dp(12), dp(4), dp(12), dp(4))
            setTextColor(color(when (style) {
                ActionStyle.PRIMARY -> R.color.on_accent
                ActionStyle.OUTLINE -> R.color.ink
                ActionStyle.TEXT -> R.color.accent
            }))
            background = when (style) {
                ActionStyle.PRIMARY -> ripple(R.color.accent, 14)
                ActionStyle.OUTLINE -> ripple(R.color.background, 14, R.color.ink)
                ActionStyle.TEXT -> ripple(android.R.color.transparent, 12)
            }
            setOnClickListener { onClick() }
        }

    fun icon(glyph: Glyph, label: String, filled: Boolean = false, onClick: () -> Unit) =
        DocketGlyph(context, glyph, color(if (filled) R.color.on_accent else R.color.ink)).apply {
            contentDescription = label
            isFocusable = true
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            background = ripple(if (filled) R.color.accent else android.R.color.transparent, 12)
            setOnClickListener { onClick() }
        }

    fun check(label: String, checked: Boolean, onClick: () -> Unit) =
        DocketGlyph(context, if (checked) Glyph.CHECK else Glyph.EMPTY_CHECK, color(R.color.ink), checked).apply {
            contentDescription = label
            isFocusable = true
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            background = ripple(android.R.color.transparent, 0)
            setOnClickListener { onClick() }
        }
}

internal class DocketGlyph(
    context: Context,
    var glyph: Glyph,
    ink: Int,
    private val checked: Boolean? = null,
) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ink
        style = Paint.Style.STROKE
        strokeWidth = 1.9f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = if (checked != null) "android.widget.CheckBox" else "android.widget.Button"
        if (checked != null) {
            info.isCheckable = true
            info.isChecked = checked
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val density = resources.displayMetrics.density
        canvas.save()
        canvas.translate((width - 24 * density) / 2f, (height - 24 * density) / 2f)
        canvas.scale(density, density)
        when (glyph) {
            Glyph.BACK -> stroke(canvas, 14.5f, 6f, 8.5f, 12f, 14.5f, 18f)
            Glyph.REFRESH -> {
                canvas.drawArc(5f, 5f, 19f, 19f, 38f, 290f, false, paint)
                stroke(canvas, 19f, 5f, 19f, 11f, 13f, 11f)
            }
            Glyph.SETTINGS -> {
                stroke(canvas, 4f, 8f, 20f, 8f)
                stroke(canvas, 4f, 16f, 20f, 16f)
                stroke(canvas, 15f, 5.5f, 15f, 10.5f)
                stroke(canvas, 9f, 13.5f, 9f, 18.5f)
            }
            Glyph.SEND -> {
                stroke(canvas, 12f, 19f, 12f, 5f)
                stroke(canvas, 6f, 11f, 12f, 5f, 18f, 11f)
            }
            Glyph.CHECK, Glyph.EMPTY_CHECK -> {
                canvas.drawRoundRect(2f, 2f, 22f, 22f, 4.5f, 4.5f, paint)
                if (glyph == Glyph.CHECK) stroke(canvas, 6.5f, 12f, 10f, 15.5f, 17.5f, 8f)
            }
        }
        canvas.restore()
    }

    private fun stroke(canvas: Canvas, vararg points: Float) {
        path.rewind()
        path.moveTo(points[0], points[1])
        for (index in 2 until points.size step 2) path.lineTo(points[index], points[index + 1])
        canvas.drawPath(path, paint)
    }
}
