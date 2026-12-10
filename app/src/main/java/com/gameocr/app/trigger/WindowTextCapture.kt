package com.gameocr.app.trigger

import android.graphics.Rect
import com.gameocr.app.data.NodeDirectMode
import com.gameocr.app.ocr.TextBlock

/**
 * 无障碍节点直取（小鱼 fast21，第一轮挖掘 #1）：一个从当前活动窗口节点树里
 * 摘出的文本节点。[bounds] 是屏幕坐标，与 OCR 的 [TextBlock.boundingBox] 同一坐标系，
 * 因此摘出的节点可以直接构造 TextBlock 喂给既有翻译/渲染管线。
 */
data class WindowTextNode(
    val text: String,
    val bounds: Rect,
)

/** 一次窗口节点抓取的结果（仅内存传递，不落盘、不上报）。 */
data class WindowTextSnapshot(
    val packageName: String?,
    val nodes: List<WindowTextNode>,
)

/**
 * 节点直取的达标判定与转换。阈值口径：
 * - 「有效节点」= 文本里至少含一个字母或数字（纯符号/空白节点不计数）；
 * - AUTO（自动）：有效节点 ≥ 3 且有效总字数 ≥ 16 —— 普通 App 界面轻松达标，
 *   游戏/图片页（节点树几乎没文本）必然不达标，自动回落截屏 OCR；
 * - PREFER（优先）：有效节点 ≥ 1 且有效总字数 ≥ 6 —— 只要有一句像样的话就直取；
 * - OFF：从不直取。
 */
object NodeDirectPolicy {
    const val AUTO_MIN_NODES: Int = 3
    const val AUTO_MIN_CHARS: Int = 16
    const val PREFER_MIN_NODES: Int = 1
    const val PREFER_MIN_CHARS: Int = 6

    /** 直取块数上限（防超大节点树把翻译请求撑爆）；与 OCR 的块数量级保持一致。 */
    const val MAX_BLOCKS: Int = 300

    fun effectiveNodes(nodes: List<WindowTextNode>): List<WindowTextNode> =
        nodes.filter { node -> node.text.any { it.isLetterOrDigit() } }

    fun effectiveCharCount(nodes: List<WindowTextNode>): Int =
        effectiveNodes(nodes).sumOf { node -> node.text.count { !it.isWhitespace() } }

    fun qualifies(mode: NodeDirectMode, nodes: List<WindowTextNode>): Boolean {
        val effective = effectiveNodes(nodes)
        val chars = effective.sumOf { node -> node.text.count { !it.isWhitespace() } }
        return when (mode) {
            NodeDirectMode.OFF -> false
            NodeDirectMode.AUTO ->
                effective.size >= AUTO_MIN_NODES && chars >= AUTO_MIN_CHARS
            NodeDirectMode.PREFER ->
                effective.size >= PREFER_MIN_NODES && chars >= PREFER_MIN_CHARS
        }
    }

    /**
     * 节点 → OCR 同型的 TextBlock（屏幕坐标原样沿用，置信度按「原文即真值」记 1f）。
     * 只转有效节点：纯符号/空白节点在达标判定里不计数，转换时同样剔除，
     * 免得它们占掉 MAX_BLOCKS 名额、把后面的真文本挤出上限（抓取侧上限 400 > 此处 300）。
     */
    fun toBlocks(nodes: List<WindowTextNode>): List<TextBlock> =
        effectiveNodes(nodes).take(MAX_BLOCKS).map { node ->
            TextBlock(
                text = node.text,
                boundingBox = Rect(node.bounds),
                confidence = 1f,
            )
        }
}
