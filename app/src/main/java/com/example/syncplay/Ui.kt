package com.example.syncplay

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** Colours of the design. */
object C {
    val bg = Color.parseColor("#0B0F1A")
    val surface = Color.parseColor("#141A29")
    val input = Color.parseColor("#1C2438")
    val line = Color.parseColor("#263049")
    val text = Color.parseColor("#F2F5FF")
    val mute = Color.parseColor("#8A94AD")
    val faint = Color.parseColor("#5B6680")
    val blue = Color.parseColor("#4F8BFF")
    val blueDeep = Color.parseColor("#1E4FD8")
    val tint = Color.parseColor("#1A2B55")
    val onBlue = Color.parseColor("#DCE6FF")
    val ok = Color.parseColor("#34D399")
    val okTint = Color.parseColor("#12352F")
    val warn = Color.parseColor("#FBBF24")
    val warnTint = Color.parseColor("#3A2E12")
    val err = Color.parseColor("#F87171")
    val errTint = Color.parseColor("#3B1A22")
    val glass = Color.parseColor("#2EFFFFFF")
}

/** Building blocks of the design, made from plain framework views. */
class Ui(private val ctx: Context) {
    private val density = ctx.resources.displayMetrics.density
    private val faces = HashMap<Int, Typeface>()

    fun dp(v: Number) = (v.toFloat() * density + 0.5f).toInt()

    private fun face(weight: Int) = faces.getOrPut(weight) {
        try {
            Typeface.Builder(ctx.assets, "inter.ttf").setFontVariationSettings("'wght' $weight").setWeight(weight).build()
        } catch (_: Exception) { null } ?: if (weight >= 600) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }

    // ---------------------------------------------------------------------------------- shapes

    fun shape(fill: Int, radius: Int, stroke: Int? = null, strokeDp: Float = 1f) = GradientDrawable().apply {
        setColor(fill); cornerRadius = dp(radius).toFloat()
        if (stroke != null) setStroke(dp(strokeDp), stroke)
    }

    fun gradient(radius: Int) = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(C.blue, C.blueDeep)).apply {
        cornerRadius = dp(radius).toFloat()
    }

    private fun pressable(d: Drawable) = RippleDrawable(ColorStateList.valueOf(Color.parseColor("#33FFFFFF")), d, null)

    // ---------------------------------------------------------------------------------- views

    fun text(s: String, sp: Float, weight: Int = 400, color: Int = C.text) = TextView(ctx).apply {
        text = s; textSize = sp; typeface = face(weight); setTextColor(color)
    }

    fun oneLine(t: TextView) = t.apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }

    fun style(t: TextView, sp: Float, weight: Int) { t.textSize = sp; t.typeface = face(weight) }

    fun icon(res: Int, color: Int) = ImageView(ctx).apply { setImageResource(res); imageTintList = ColorStateList.valueOf(color) }

    /** An icon centred in a coloured tile. */
    fun tile(res: Int, color: Int, bg: Drawable, size: Int = 40, iconSize: Int = 20) = FrameLayout(ctx).apply {
        background = bg
        addView(icon(res, color), FrameLayout.LayoutParams(dp(iconSize), dp(iconSize), Gravity.CENTER))
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
    }

    /** A round icon button. [touch] is the tappable size, [size] the visible one. */
    fun iconButton(res: Int, label: String, color: Int, bg: Drawable, size: Int, touch: Int = size, iconSize: Int = 20, onClick: () -> Unit) =
        ImageView(ctx).apply {
            setImageResource(res); imageTintList = ColorStateList.valueOf(color)
            contentDescription = label
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = pressable(if (touch > size) InsetDrawable(bg, dp((touch - size) / 2)) else bg)
            val p = dp((touch - iconSize) / 2f)
            setPadding(p, p, p, p)
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(dp(touch), dp(touch))
        }

    fun button(s: String, icon: Int?, color: Int, bg: Drawable, onClick: () -> Unit) = row().apply {
        gravity = Gravity.CENTER
        background = pressable(bg)
        isFocusable = true
        contentDescription = s
        setPadding(dp(8), 0, dp(8), 0)
        if (icon != null) addView(icon(icon, color), LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(8) })
        addView(oneLine(text(s, 15f, 600, color)))
        setOnClickListener { onClick() }
    }

    fun tappable(v: View, bg: Drawable, onClick: () -> Unit) {
        v.background = pressable(bg); v.isFocusable = true; v.setOnClickListener { onClick() }
    }

    fun column() = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    fun row() = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }

    fun card(radius: Int = 16, pad: Int = 14) = column().apply {
        background = shape(C.surface, radius, C.line)
        setPadding(dp(pad), dp(pad), dp(pad), dp(pad))
    }

    /** A row card: tile on the left, two lines of text, something on the right. */
    inner class ItemRow(icon: Int, iconColor: Int, tileColor: Int) {
        val view = row().apply {
            background = shape(C.surface, 16, C.line)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            minimumHeight = dp(64)
        }
        val title = oneLine(text("", 15f, 600))
        val sub = text("", 12f, 400, C.mute)
        val value = oneLine(text("", 14f, 600))

        init {
            view.addView(tile(icon, iconColor, shape(tileColor, 12)))
            val texts = column()
            texts.addView(title)
            texts.addView(sub, top(2))
            view.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(12); marginEnd = dp(8) })
            view.addView(value)
        }

        fun chevron() = apply { value.visibility = View.GONE; view.addView(icon(R.drawable.ic_chevron, C.faint), LinearLayout.LayoutParams(dp(20), dp(20))) }
        fun onClick(f: () -> Unit) = apply { tappable(view, shape(C.surface, 16, C.line), f) }
    }

    /** A small pill with a dot. */
    inner class Badge {
        private val label = oneLine(text("", 12f, 600))
        private val dot = View(ctx)
        val view = row().apply {
            setPadding(dp(10), dp(4), dp(10), dp(4))
            addView(dot, LinearLayout.LayoutParams(dp(6), dp(6)).apply { marginEnd = dp(8) })
            addView(label)
        }

        fun set(s: String, color: Int, bg: Int) {
            if (label.text.toString() == s && label.currentTextColor == color) return
            label.text = s; label.setTextColor(color)
            dot.background = shape(color, 3); view.background = shape(bg, 12)
        }
    }

    // ---------------------------------------------------------------------------------- layout

    /** Full width, with a gap above. */
    fun top(gap: Int, height: Int = ViewGroup.LayoutParams.WRAP_CONTENT) =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, if (height > 0) dp(height) else height).apply { topMargin = dp(gap) }

    fun share(gapStart: Int = 0, height: Int = ViewGroup.LayoutParams.WRAP_CONTENT) =
        LinearLayout.LayoutParams(0, if (height > 0) dp(height) else height, 1f).apply { marginStart = dp(gapStart) }

    /** The blue card with two soft circles in its corner. */
    inner class GlowCard : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
        private val clip = Path()
        private val r = RectF()

        override fun onBoundsChange(b: android.graphics.Rect) {
            r.set(b)
            paint.shader = LinearGradient(r.left, r.top, r.right, r.bottom, C.blue, C.blueDeep, Shader.TileMode.CLAMP)
            clip.reset()
            clip.addRoundRect(r, dp(20).toFloat(), dp(20).toFloat(), Path.Direction.CW)
        }

        override fun draw(canvas: Canvas) {
            canvas.drawPath(clip, paint)
            canvas.save()
            canvas.clipPath(clip)
            glow.color = Color.parseColor("#14FFFFFF")
            canvas.drawCircle(r.right - dp(20), r.top + dp(50), dp(90).toFloat(), glow)
            glow.color = Color.parseColor("#0FFFFFFF")
            canvas.drawCircle(r.right - dp(10), r.top + dp(120), dp(60).toFloat(), glow)
            canvas.restore()
        }

        override fun getOutline(outline: android.graphics.Outline) { outline.setRoundRect(bounds, dp(20).toFloat()) }
        override fun setAlpha(a: Int) { paint.alpha = a }
        override fun setColorFilter(f: ColorFilter?) { paint.colorFilter = f }
        @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}
