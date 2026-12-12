package com.dieppham.phonescanner

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs

/**
 * Công tắc ON/OFF kiểu iOS: nền xanh lá (ON) / xám (OFF), núm tròn lớn màu trắng có bóng,
 * chữ ON/OFF mờ nằm ở phía đối diện núm. Chạm để đổi hoặc kéo núm sang bên kia.
 */
class OnOffSwitch @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : View(context, attrs, defStyle) {

    private val dp = context.resources.displayMetrics.density

    private val onTop = Color.parseColor("#FF7BDD7B")
    private val onBottom = Color.parseColor("#FF4FC25B")
    private val offTop = Color.parseColor("#FFD6D6D6")
    private val offBottom = Color.parseColor("#FFBDBDBD")
    private val onText = Color.parseColor("#B3FFFFFF")
    private val offText = Color.parseColor("#CCF5F5F5")

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2f * dp
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }

    private val argb = ArgbEvaluator()
    private val rect = RectF()
    private val pad = 3.5f * dp

    private var progress = 0f
    private var animator: ValueAnimator? = null
    private var checked = false

    var onCheckedChange: ((Boolean) -> Unit)? = null

    private var downX = 0f
    private var startProgress = 0f
    private var dragging = false
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    init {
        isClickable = true
        isFocusable = true
    }

    fun isChecked() = checked

    /** [animate]=false: khôi phục trạng thái lúc mở app (không gọi callback). */
    fun setChecked(value: Boolean, animate: Boolean = true) {
        checked = value
        animateTo(if (value) 1f else 0f, animate)
    }

    private fun animateTo(target: Float, animate: Boolean) {
        animator?.cancel()
        if (!animate) { progress = target; invalidate(); return }
        animator = ValueAnimator.ofFloat(progress, target).apply {
            duration = 220
            interpolator = DecelerateInterpolator()
            addUpdateListener { progress = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    private fun commit(value: Boolean) {
        if (value != checked) {
            checked = value
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onCheckedChange?.invoke(value)
        }
        animateTo(if (value) 1f else 0f, true)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            resolveSize((100 * dp).toInt(), widthMeasureSpec),
            resolveSize((46 * dp).toInt(), heightMeasureSpec)
        )
    }

    private val thumbDiameter get() = height - 2 * pad
    private val travel get() = width - 2 * pad - thumbDiameter

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        textPaint.textSize = h * 0.40f
        // Viền chìm: tối ở mép trên, sáng ở mép dưới
        edgePaint.shader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            intArrayOf(Color.parseColor("#40000000"), Color.TRANSPARENT, Color.parseColor("#66FFFFFF")),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val r = h / 2f

        // Nền: gradient dọc, chuyển mượt xám → xanh
        val top = argb.evaluate(progress, offTop, onTop) as Int
        val bottom = argb.evaluate(progress, offBottom, onBottom) as Int
        trackPaint.shader = LinearGradient(0f, 0f, 0f, h, top, bottom, Shader.TileMode.CLAMP)
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, r, r, trackPaint)
        rect.set(1f * dp, 1f * dp, w - 1f * dp, h - 1f * dp)
        canvas.drawRoundRect(rect, r, r, edgePaint)

        // Chữ ON / OFF ở phía đối diện núm
        val td = thumbDiameter
        val thumbCx = pad + td / 2f + progress * travel
        val textCx = (1f - progress) * ((pad + td + w) / 2f) + progress * ((w - pad - td) / 2f)
        textPaint.color = argb.evaluate(progress, offText, onText) as Int
        val ty = h / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(if (progress >= 0.5f) "ON" else "OFF", textCx, ty, textPaint)

        // Bóng đổ mềm của núm (vài vòng tròn mờ dần, lệch xuống)
        val cy = h / 2f
        for (i in 3 downTo 1) {
            shadowPaint.color = Color.argb(14, 0, 0, 0)
            canvas.drawCircle(thumbCx, cy + 1.6f * dp, td / 2f + i * 0.9f * dp, shadowPaint)
        }
        // Núm trắng ngà, hơi chuyển sắc từ trên xuống
        thumbPaint.shader = LinearGradient(
            0f, cy - td / 2f, 0f, cy + td / 2f,
            Color.parseColor("#FFFAFAFA"), Color.parseColor("#FFE6E6E6"), Shader.TileMode.CLAMP
        )
        canvas.drawCircle(thumbCx, cy, td / 2f, thumbPaint)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; startProgress = progress; dragging = false
                animator?.cancel()
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && abs(e.x - downX) > slop) dragging = true
                if (dragging && travel > 0f) {
                    progress = (startProgress + (e.x - downX) / travel).coerceIn(0f, 1f)
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) commit(progress >= 0.5f)
                else { commit(!checked); performClick() }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                animateTo(if (checked) 1f else 0f, true)
                return true
            }
        }
        return super.onTouchEvent(e)
    }

    override fun performClick(): Boolean = super.performClick()

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        animator?.cancel()
    }
}
