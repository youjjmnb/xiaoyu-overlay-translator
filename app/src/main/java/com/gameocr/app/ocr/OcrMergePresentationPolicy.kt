package com.gameocr.app.ocr

import com.gameocr.app.data.MergeStrength
import com.gameocr.app.data.RenderMode

/**
 * Keeps the floating-window "merge all" action out of geometric OCR clustering.
 *
 * ALL is a presentation policy: atomic OCR regions must remain intact until the reading-order
 * sorter has consumed their geometry. The other strengths still use the existing OCR merge path.
 */
internal object OcrMergePresentationPolicy {
    fun deferGeometricMerge(
        renderMode: RenderMode,
        mergeAdjacentBlocks: Boolean,
        mergeStrength: MergeStrength,
    ): Boolean =
        renderMode == RenderMode.FLOATING_WINDOW &&
            mergeAdjacentBlocks &&
            mergeStrength == MergeStrength.ALL

    /**
     * 双语贴附（BELOW_BLOCKS）跳过 stage2 段落合并：贴附框锚在块底边，段落合并
     * 会把密排列表（如 HN 15 条标题+meta 共 30 行）链成一个巨块，译文整块锚到
     * 屏底并被剩余屏高裁到只剩首行。贴附形态要的是每行自有锚点、级联逐行排队；
     * stage1 同行合并保留（同一行左右碎片仍合成一行）。
     */
    fun skipParagraphMerge(renderMode: RenderMode): Boolean =
        renderMode == RenderMode.BELOW_BLOCKS
}
