package com.github.kr328.clash.design.util

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.View

/**
 * iOS 液态玻璃：壁纸霜化裁切 + 低密度渐变着色 + 高光描边。
 * 对齐看板 [KanbanGlassSurface] 与桌面 glass.scss。
 * 玻璃保持浅色，正文用深色墨水。
 */
object LiquidGlass {
    val CONTENT_TEXT = Color.rgb(28, 28, 28)

    private const val BLUR_FILL_TOP = 0.62f
    private const val BLUR_FILL_MID = 0.52f
    private const val BLUR_FILL_BOT = 0.46f
    private const val EDGE = 0.62f

    private val clipPath = Path()
    private val clipRect = RectF()
    private val srcRect = Rect()
    private val dstRect = Rect()
    private val screenLoc = IntArray(2)
    private val fillColors: IntArray by lazy {
        val base = Color.rgb(245, 245, 245)
        val r = Color.red(base)
        val g = Color.green(base)
        val b = Color.blue(base)
        intArrayOf(
            Color.argb((BLUR_FILL_TOP * 255).toInt(), r, g, b),
            Color.argb((BLUR_FILL_MID * 255).toInt(), r, g, b),
            Color.argb((BLUR_FILL_BOT * 255).toInt(), r, g, b),
        )
    }
    private val fillStops = floatArrayOf(0f, 0.42f, 1f)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var lastGradientW = -1
    private var lastGradientH = -1
    private var lastGradient: LinearGradient? = null

    fun attach(view: View, cornerRadiusPx: Float = 0f) {
        view.background = ChromeDrawable(view, cornerRadiusPx)
        view.alpha = 1f
        UiBackground.watchChrome(view)
    }

    fun draw(view: View, canvas: Canvas, cornerRadiusPx: Float = 0f) {
        val width = view.width
        val height = view.height
        if (width <= 0 || height <= 0) return

        val clipped = cornerRadiusPx > 0f
        if (clipped) {
            canvas.save()
            clipPath.reset()
            clipRect.set(0f, 0f, width.toFloat(), height.toFloat())
            clipPath.addRoundRect(
                clipRect,
                cornerRadiusPx,
                cornerRadiusPx,
                Path.Direction.CW,
            )
            canvas.clipPath(clipPath)
        }

        val frost = UiBackground.frostedCover(view.context)
        if (frost != null) {
            drawFrostedWallpaper(view, canvas, frost, width, height)
        }

        if (lastGradient == null || lastGradientW != width || lastGradientH != height) {
            lastGradientW = width
            lastGradientH = height
            lastGradient = LinearGradient(
                0f,
                0f,
                width.toFloat(),
                height.toFloat(),
                fillColors,
                fillStops,
                Shader.TileMode.CLAMP,
            )
        }
        fillPaint.shader = lastGradient
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fillPaint)

        edgePaint.strokeWidth = view.resources.displayMetrics.density
        edgePaint.color = Color.argb((EDGE * 255).toInt(), 255, 255, 255)
        val inset = edgePaint.strokeWidth / 2f
        if (clipped) {
            canvas.drawRoundRect(
                inset,
                inset,
                width - inset,
                height - inset,
                cornerRadiusPx,
                cornerRadiusPx,
                edgePaint,
            )
        } else {
            canvas.drawRect(
                inset,
                inset,
                width - inset,
                height - inset,
                edgePaint,
            )
        }

        if (clipped) {
            canvas.restore()
        }
    }

    private fun drawFrostedWallpaper(
        view: View,
        canvas: Canvas,
        frost: android.graphics.Bitmap,
        width: Int,
        height: Int,
    ) {
        val screen = view.resources.displayMetrics
        val screenW = screen.widthPixels.coerceAtLeast(1)
        val screenH = screen.heightPixels.coerceAtLeast(1)
        view.getLocationOnScreen(screenLoc)

        val bw = frost.width.toFloat()
        val bh = frost.height.toFloat()
        val scale = maxOf(screenW / bw, screenH / bh)
        val displayW = bw * scale
        val displayH = bh * scale
        val offsetX = (screenW - displayW) / 2f
        val offsetY = (screenH - displayH) / 2f

        val srcLeft = ((screenLoc[0] - offsetX) / scale).coerceIn(0f, bw)
        val srcTop = ((screenLoc[1] - offsetY) / scale).coerceIn(0f, bh)
        val srcRight = ((screenLoc[0] + width - offsetX) / scale).coerceIn(srcLeft + 1f, bw)
        val srcBottom = ((screenLoc[1] + height - offsetY) / scale).coerceIn(srcTop + 1f, bh)

        srcRect.set(srcLeft.toInt(), srcTop.toInt(), srcRight.toInt(), srcBottom.toInt())
        dstRect.set(0, 0, width, height)
        canvas.drawBitmap(frost, srcRect, dstRect, bitmapPaint)
    }

    private class ChromeDrawable(
        private val view: View,
        private val cornerRadiusPx: Float,
    ) : Drawable() {
        private val surfacePaint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun draw(canvas: Canvas) {
            if (UiBackground.exists(view.context)) {
                LiquidGlass.draw(view, canvas, cornerRadiusPx)
            } else if (cornerRadiusPx > 0f) {
                surfacePaint.color = view.context.resolveThemedColor(
                    com.google.android.material.R.attr.colorSurface,
                )
                canvas.drawRoundRect(
                    0f,
                    0f,
                    bounds.width().toFloat(),
                    bounds.height().toFloat(),
                    cornerRadiusPx,
                    cornerRadiusPx,
                    surfacePaint,
                )
            } else {
                canvas.drawColor(view.context.resolveThemedColor(android.R.attr.windowBackground))
            }
        }

        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) = Unit
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }
}
