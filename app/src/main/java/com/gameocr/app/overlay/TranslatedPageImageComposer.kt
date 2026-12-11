package com.gameocr.app.overlay

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.gameocr.app.data.LastPageBlock

/**
 * 保存/分享译后图（小鱼 fast20，挖掘第二轮 N2）：把译文按原块坐标画回截屏图副本。
 *
 * 与悬浮覆盖层共用同一份块坐标/译文数据（[LastPageBlock]），绘制走最朴素的口径：
 * 底色圆角块盖住原文区域 + 译文按框宽自动换行、字号从设置字号起逐级缩小到塞进框内。
 * 不追求与覆盖层像素级一致（覆盖层有擦除/自适应采样），但文字位置与原块严格对齐。
 */
internal object TranslatedPageImageComposer {

    fun compose(
        source: Bitmap,
        blocks: List<LastPageBlock>,
        bgColor: Int,
        fgColor: Int,
        baseTextSizePx: Float,
    ): Bitmap? {
        // copy 在内存不足时返回 null；返回 null 让调用方走「无可用译图」提示，
        // 不能把 null 喂给 Canvas 直接崩。
        val output = source.copy(Bitmap.Config.ARGB_8888, true) ?: return null
        val canvas = Canvas(output)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = bgColor
        }
        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = fgColor
        }
        blocks.forEach { block ->
            val text = block.translatedText.trim()
            if (text.isEmpty()) return@forEach
            val box = block.box
            if (box.width() <= 0 || box.height() <= 0) return@forEach
            val rect = RectF(
                box.left.toFloat(),
                box.top.toFloat(),
                box.right.toFloat(),
                box.bottom.toFloat(),
            )
            val radius = (rect.height() * 0.12f).coerceIn(2f, 12f)
            canvas.drawRoundRect(rect, radius, radius, bgPaint)
            drawFittedText(canvas, textPaint, text, rect, baseTextSizePx)
        }
        return output
    }

    private fun drawFittedText(
        canvas: Canvas,
        paint: TextPaint,
        text: String,
        rect: RectF,
        baseTextSizePx: Float,
    ) {
        val padding = (rect.height() * 0.08f).coerceIn(2f, 8f)
        val maxWidth = (rect.width() - padding * 2).toInt().coerceAtLeast(1)
        val maxHeight = rect.height() - padding * 2
        var size = baseTextSizePx.coerceAtLeast(8f)
        var layout = buildLayout(paint, text, size, maxWidth)
        // 字号每轮 ×0.85 且下限 8f，循环必然终止；不要加轮次 guard——
        // 大字号时 6 轮只缩到约 0.38 倍就停，布局仍超高会被 clipRect 截字。
        while (layout.height > maxHeight && size > 8f) {
            size = (size * 0.85f).coerceAtLeast(8f)
            layout = buildLayout(paint, text, size, maxWidth)
        }
        val x = rect.left + padding
        val y = rect.top + ((rect.height() - layout.height) / 2f).coerceAtLeast(padding)
        canvas.save()
        canvas.clipRect(rect)
        canvas.translate(x, y)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun buildLayout(
        paint: TextPaint,
        text: String,
        textSizePx: Float,
        width: Int,
    ): StaticLayout {
        paint.textSize = textSizePx
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, 1.05f)
            .setIncludePad(false)
            // Layout.BREAK_STRATEGY_SIMPLE 是 API 26 常量（minSdk 26）；
            // android.graphics.text.LineBreaker 同名常量要 API 29，勿用。
            .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
            .build()
    }
}
