package com.github.kr328.clash.design.component

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.view.View
import androidx.core.graphics.drawable.DrawableCompat
import com.github.kr328.clash.common.compat.getDrawableCompat
import com.github.kr328.clash.design.R
import kotlin.math.max

/**
 * Ensures [breakCount] does not cut in the middle of a UTF-16 surrogate pair (e.g. emoji).
 * Otherwise drawText would show replacement character for the second half.
 */
private fun safeBreakCount(text: CharSequence, breakCount: Int): Int {
    var count = breakCount.coerceIn(0, text.length)
    while (count > 0 && count < text.length && Character.isHighSurrogate(text[count - 1])) {
        count--
    }
    return count
}

class ProxyView(
    context: Context,
    config: ProxyViewConfig,
) : View(context) {

    init {
        background = context.getDrawableCompat(config.clickableBackground)
    }

    var state: ProxyViewState? = null
    private val paint = Paint()
    private val rect = Rect()
    private val path = Path()
    private val pinIconDrawable by lazy {
        context.getDrawableCompat(R.drawable.ic_outline_label)?.mutate()
    }
    constructor(context: Context) : this(context, ProxyViewConfig(context, 2))

    fun updateContentDescription() {
        val current = state ?: run {
            contentDescription = null
            return
        }
        val statusText = when {
            current.delayTimeout -> context.getString(R.string.proxy_a11y_timeout)
            current.delayText.isNotEmpty() -> context.getString(R.string.proxy_a11y_delay_ms, current.delayText)
            else -> ""
        }
        val parts = buildList {
            if (current.title.isNotEmpty()) add(current.title)
            if (statusText.isNotEmpty()) add(statusText)
            if (current.effectiveDelayText.isNotEmpty()) add(current.effectiveDelayText)
            if (current.isManualSelection) {
                add(context.getString(R.string.proxy_a11y_manual_selected))
            } else if (current.isSelected) {
                add(context.getString(R.string.proxy_a11y_selected))
            }
        }
        contentDescription = parts.joinToString(separator = "，")
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val state = state ?: return super.onMeasure(widthMeasureSpec, heightMeasureSpec)

        val width = when (MeasureSpec.getMode(widthMeasureSpec)) {
            MeasureSpec.UNSPECIFIED ->
                resources.displayMetrics.widthPixels
            MeasureSpec.AT_MOST, MeasureSpec.EXACTLY ->
                MeasureSpec.getSize(widthMeasureSpec)
            else ->
                throw IllegalArgumentException("invalid measure spec")
        }

        paint.apply {
            reset()

            textSize = state.config.textSize

            getTextBounds("Stub!", 0, 1, rect)
        }

        val textHeight = rect.height()
        val exceptHeight = (state.config.layoutPadding * 2 +
                state.config.contentPadding * 2 +
                textHeight * 2 +
                state.config.textMargin).toInt()

        val height = when (MeasureSpec.getMode(heightMeasureSpec)) {
            MeasureSpec.UNSPECIFIED ->
                exceptHeight
            MeasureSpec.AT_MOST, MeasureSpec.EXACTLY ->
                exceptHeight.coerceAtMost(MeasureSpec.getSize(heightMeasureSpec))
            else ->
                throw IllegalArgumentException("invalid measure spec")
        }

        setMeasuredDimension(width, height)
    }

    override fun draw(canvas: Canvas) {
        val state = state ?: return super.draw(canvas)

        if (state.update(false))
            postInvalidate()

        val width = width.toFloat()
        val height = height.toFloat()

        paint.reset()
        paint.isAntiAlias = true
        paint.color = state.background
        paint.style = Paint.Style.FILL

        // draw background
        canvas.apply {
            if (state.config.proxyLine==1) {
                drawRect(0f, 0f, width, height, paint)
            } else {
                path.reset()

                path.addRoundRect(
                    state.config.layoutPadding,
                    state.config.layoutPadding,
                    width - state.config.layoutPadding,
                    height - state.config.layoutPadding,
                    state.config.cardRadius,
                    state.config.cardRadius,
                    Path.Direction.CW,
                )

                drawPath(path, paint)

                if (!state.isSelected) {
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = resources.displayMetrics.density
                    paint.color = state.config.cardStrokeColor
                    drawPath(path, paint)
                    paint.style = Paint.Style.FILL
                } else if (state.config.selectedStrokeColor != Color.TRANSPARENT) {
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = 2f * resources.displayMetrics.density
                    paint.color = state.config.selectedStrokeColor
                    drawPath(path, paint)
                    paint.style = Paint.Style.FILL
                }

                clipPath(path)
            }
        }

        super.draw(canvas)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val state = state ?: return

        val width = width.toFloat()
        val height = height.toFloat()

        paint.textSize = state.config.textSize

        val delayMaxWidth = (width - state.config.layoutPadding * 2 - state.config.contentPadding * 2)
            .coerceAtLeast(0f)

        // measure delay text bounds
        val delayCount = safeBreakCount(
            state.delayText,
            paint.breakText(
                state.delayText,
                false,
                delayMaxWidth,
                null
            )
        )

        paint.getTextBounds(state.delayText, 0, delayCount, rect)

        val delayWidth = rect.width().toFloat()
        val effectiveText = state.effectiveDelayText
        val effectiveSize = max(
            state.config.textSize * 0.80f,
            10.5f * resources.displayMetrics.scaledDensity,
        )
        var effectiveCount = 0
        var effectiveWidth = 0f
        if (effectiveText.isNotEmpty()) {
            paint.textSize = effectiveSize
            effectiveCount = safeBreakCount(
                effectiveText,
                paint.breakText(effectiveText, false, delayMaxWidth, null),
            )
            paint.getTextBounds(effectiveText, 0, effectiveCount, rect)
            effectiveWidth = rect.width().toFloat()
            paint.textSize = state.config.textSize
        }
        val delayColumnWidth = max(delayWidth, effectiveWidth)

        val mainTextWidth = (width -
                state.config.layoutPadding * 2 -
                state.config.contentPadding * 2 -
                delayColumnWidth -
                state.config.textMargin * 2
                )
            .coerceAtLeast(0f)

        val manualIconWidth = if (state.isManualSelection) {
            (state.config.textSize * 1.5f).toInt().coerceIn(18, 28) + state.config.textMargin
        } else 0f

        // measure title text bounds (safe break so emoji/surrogate pairs are not cut)
        val titleCount = safeBreakCount(
            state.title,
            paint.breakText(
                state.title,
                false,
                (mainTextWidth - manualIconWidth).coerceAtLeast(0f),
                null,
            )
        )

        // measure subtitle text bounds (safe break for emoji in group/selector names)
        val subtitleCount = safeBreakCount(
            state.subtitle,
            paint.breakText(
                state.subtitle,
                false,
                mainTextWidth,
                null,
            )
        )

        // text draw measure
        val textOffset = (paint.descent() + paint.ascent()) / 2

        paint.reset()

        paint.textSize = state.config.textSize
        paint.isAntiAlias = true

        val upperRowY = state.config.layoutPadding +
                (height - state.config.layoutPadding * 2) / 3f - textOffset
        val lowerRowY = state.config.layoutPadding +
                (height - state.config.layoutPadding * 2) / 3f * 2 - textOffset
        val middleY = height / 2f - textOffset
        val titleY = if (state.config.showDetail) upperRowY else middleY
        val hasEffective = effectiveText.isNotEmpty() && effectiveCount > 0

        // draw delay (4-tier semantic color depending on tier and selection)
        canvas.apply {
            paint.color = when (state.delayTier) {
                ProxyViewState.DelayTier.Fast ->
                    if (state.isSelected) state.config.selectedDelayFastColor else state.config.delayFastColor
                ProxyViewState.DelayTier.Medium ->
                    if (state.isSelected) state.config.selectedDelayMediumColor else state.config.delayMediumColor
                ProxyViewState.DelayTier.Slow ->
                    if (state.isSelected) state.config.selectedDelaySlowColor else state.config.delaySlowColor
                ProxyViewState.DelayTier.Timeout ->
                    if (state.isSelected) state.config.selectedDelayTimeoutColor else state.config.delayTimeoutColor
                ProxyViewState.DelayTier.None -> state.controls
            }
            paint.isFakeBoldText = state.delayTier != ProxyViewState.DelayTier.None
            val x = width - state.config.layoutPadding - state.config.contentPadding - delayWidth
            drawText(state.delayText, 0, delayCount, x, if (hasEffective) upperRowY else middleY, paint)
            paint.isFakeBoldText = false
        }
        if (hasEffective) {
            paint.textSize = effectiveSize
            paint.color = Color.argb(
                (Color.alpha(state.controls) * 0.88f).toInt(),
                Color.red(state.controls),
                Color.green(state.controls),
                Color.blue(state.controls),
            )
            val x = width - state.config.layoutPadding - state.config.contentPadding - effectiveWidth
            canvas.drawText(effectiveText, 0, effectiveCount, x, lowerRowY, paint)
            paint.textSize = state.config.textSize
        }
        paint.color = state.controls

        // draw title (with optional manual-selection indicator)
        canvas.apply {
            var titleX = state.config.layoutPadding + state.config.contentPadding

            if (state.isManualSelection) {
                val iconSize = (state.config.textSize * 1.5f).toInt().coerceIn(18, 28)
                pinIconDrawable?.let { icon ->
                    DrawableCompat.setTint(icon, state.controls)
                    val iconLeft = titleX.toInt()
                    val iconTop = (titleY - iconSize / 2f).toInt()
                    icon.setBounds(iconLeft, iconTop, iconLeft + iconSize, iconTop + iconSize)
                    icon.draw(canvas)
                }
                titleX += iconSize + state.config.textMargin
            }

            drawText(state.title, 0, titleCount, titleX, titleY, paint)
        }

        if (state.config.showDetail) {
            canvas.apply {
                val x = state.config.layoutPadding + state.config.contentPadding
                drawText(state.subtitle, 0, subtitleCount, x, lowerRowY, paint)
            }
        }
    }
}