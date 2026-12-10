package com.gameocr.app.trigger

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.gameocr.app.data.SettingsRepository
import com.gameocr.app.appcontext.ForegroundAppResolver
import com.gameocr.app.service.CaptureService
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber

@AndroidEntryPoint
class GameOcrAccessibilityService : AccessibilityService() {

    @Inject lateinit var settingsRepository: SettingsRepository
    @Inject lateinit var foregroundAppResolver: ForegroundAppResolver

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var volumeTriggerEnabled = false

    private var volumeUpDown = false
    private var volumeDownDown = false
    private var comboLatched = false

    private val triggerRunnable = Runnable {
        if (comboLatched) {
            Timber.i("A11y combo fired: vol+ vol- long-press ${COMBO_HOLD_MS}ms")
            triggerCapture()
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        connectedInstance = this
        connection.value = true
        scope.launch {
            settingsRepository.settings.collect { settings ->
                volumeTriggerEnabled = settings.a11yVolumeTrigger
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            foregroundAppResolver.recordAccessibilityPackage(event.packageName)
            // Acts only while this app's own speech consent request is armed.
            ConsentDialogAssist.onEvent(this, event)
        }
    }

    override fun onInterrupt() {
        mainHandler.removeCallbacks(triggerRunnable)
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (!volumeTriggerEnabled) return false
        val isVolUp = event.keyCode == KeyEvent.KEYCODE_VOLUME_UP
        val isVolDown = event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
        if (!isVolUp && !isVolDown) return false

        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0) {
                    if (isVolUp) volumeUpDown = true
                    if (isVolDown) volumeDownDown = true
                    if (!comboLatched && volumeUpDown && volumeDownDown) {
                        comboLatched = true
                        mainHandler.removeCallbacks(triggerRunnable)
                        mainHandler.postDelayed(triggerRunnable, COMBO_HOLD_MS)
                    }
                }
                return comboLatched
            }
            KeyEvent.ACTION_UP -> {
                if (isVolUp) volumeUpDown = false
                if (isVolDown) volumeDownDown = false
                val wasLatched = comboLatched
                if (!volumeUpDown && !volumeDownDown) {
                    comboLatched = false
                    mainHandler.removeCallbacks(triggerRunnable)
                }
                return wasLatched
            }
        }
        return false
    }

    private fun triggerCapture() {
        val svc = Intent(this, CaptureService::class.java).apply {
            action = CaptureService.ACTION_TRIGGER_ONCE
        }
        startService(svc)
    }

    override fun onDestroy() {
        if (connectedInstance === this) {
            connectedInstance = null
            connection.value = false
        }
        mainHandler.removeCallbacks(triggerRunnable)
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val COMBO_HOLD_MS = 300L

        // 节点直取遍历上限：防病态节点树（深层 WebView/列表）把主线程卡住。
        private const val MAX_NODE_DEPTH = 64
        private const val MAX_VISITED_NODES = 3000
        private const val MAX_TEXT_NODES = 400

        // 去重前候选收集上限（去重后截到 MAX_TEXT_NODES）；防候选列表无界增长。
        private const val MAX_CANDIDATE_NODES = MAX_TEXT_NODES * 2

        @Volatile
        private var connectedInstance: GameOcrAccessibilityService? = null
        private val connection = MutableStateFlow(false)
        val connected = connection.asStateFlow()

        fun isConnected(): Boolean = connectedInstance != null

        fun isScreenshotReady(): Boolean = screenshotServiceOrNull() != null

        fun screenshotServiceOrNull(): GameOcrAccessibilityService? {
            if (Build.VERSION.SDK_INT < 30) return null
            return connectedInstance?.takeIf {
                (it.serviceInfo?.capabilities ?: 0) and
                    AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT != 0
            }
        }

        fun captureFocusedInput(): FocusedInputCaptureResult =
            connectedInstance?.captureFocusedInputInternal()
                ?: FocusedInputCaptureResult.Error(FocusedInputReadError.SERVICE_UNAVAILABLE)

        /**
         * 节点直取（小鱼 fast21）：抓当前活动窗口的可见文本节点。
         * 服务未连接 / 当前窗口是本应用自身时返回 null，调用方回落截屏 OCR。
         * 必须在主线程调用（节点 API 的线程约束与 withFocusedNode 一致）。
         */
        fun captureWindowTextNodes(): WindowTextSnapshot? =
            connectedInstance?.captureWindowTextNodesInternal()

        fun replaceFocusedInput(
            original: FocusedInputDescriptor,
            replacement: String,
        ): FocusedInputReplaceResult = connectedInstance
            ?.replaceFocusedInputInternal(original, replacement)
            ?: FocusedInputReplaceResult.SERVICE_UNAVAILABLE

        fun verifyFocusedInput(
            original: FocusedInputDescriptor,
            expectedText: String,
        ): Boolean = connectedInstance
            ?.verifyFocusedInputInternal(original, expectedText)
            ?: false
    }

    /**
     * 遍历当前活动窗口节点树，摘出带文本的可见节点。
     * 安全边界：跳过密码节点（isPassword）与可编辑节点（输入框内容可能是卡号/口令等
     * 用户输入，不属于「屏幕内容翻译」的对象）；跳过本应用自身窗口。
     * 摘出的文本只经返回值交给 CaptureService 送既有翻译管线，这里不落盘、不上报。
     */
    private fun captureWindowTextNodesInternal(): WindowTextSnapshot? {
        check(Looper.myLooper() == Looper.getMainLooper()) {
            "Window text capture must run on the main thread"
        }
        val root = rootInActiveWindow ?: return null
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        try {
            val rootPackage = root.packageName?.toString().orEmpty()
            // 包名读不到时无法确认不是本应用自身窗口（设置页里有 Key 输入框等），
            // 保守放弃直取、回落截屏 OCR。
            if (rootPackage.isEmpty() || rootPackage == packageName) return null
            val rootBounds = Rect().also(root::getBoundsInScreen)
            val candidates = ArrayList<WindowTextNode>()
            var visited = 0
            stack.addLast(root to 0)
            while (stack.isNotEmpty()) {
                // visited 做硬上限：不只是限制入栈，弹出处理也到顶即停，
                // 避免超大节点树在主线程上长时间遍历。
                if (visited >= MAX_VISITED_NODES) break
                val (node, depth) = stack.removeLast()
                visited++
                try {
                    // 密码/可编辑节点整棵子树剪枝：其子节点（提示文案、已输入内容的
                    // 镜像节点等）同样不读，防止敏感输入经子节点漏进翻译管线。
                    if (node.isPassword || node.isEditable) {
                        continue
                    }
                    val text = node.text?.toString()?.trim().orEmpty()
                    if (
                        text.isNotEmpty() &&
                        node.isVisibleToUser &&
                        candidates.size < MAX_CANDIDATE_NODES
                    ) {
                        val bounds = Rect().also(node::getBoundsInScreen)
                        if (
                            bounds.width() > 0 && bounds.height() > 0 &&
                            Rect.intersects(bounds, rootBounds)
                        ) {
                            candidates += WindowTextNode(text = text, bounds = bounds)
                        }
                    }
                    if (depth < MAX_NODE_DEPTH && visited < MAX_VISITED_NODES) {
                        for (i in 0 until node.childCount) {
                            val child = try {
                                node.getChild(i)
                            } catch (t: Throwable) {
                                null // 节点已失效（页面正切换），跳过该子树
                            } ?: continue
                            stack.addLast(child to depth + 1)
                        }
                    }
                } finally {
                    if (node !== root) recycleCompat(node)
                }
            }
            return WindowTextSnapshot(
                packageName = rootPackage,
                nodes = dedupeWindowTextNodes(candidates).take(MAX_TEXT_NODES),
            )
        } finally {
            while (stack.isNotEmpty()) {
                val (leftover, _) = stack.removeLast()
                if (leftover !== root) recycleCompat(leftover)
            }
            recycleCompat(root)
        }
    }

    /**
     * 去掉容器回声：父节点 text 常与某个后代完全相同（容器把子文本拼了一遍），
     * 同文且 bounds 严格包含后代的父节点丢弃，只留最内层；同文同框的精确重复只留一条。
     */
    private fun dedupeWindowTextNodes(nodes: List<WindowTextNode>): List<WindowTextNode> {
        val distinct = nodes.distinctBy { it.text to it.bounds }
        return distinct.filter { candidate ->
            distinct.none { other ->
                other !== candidate &&
                    other.text == candidate.text &&
                    other.bounds != candidate.bounds &&
                    candidate.bounds.contains(other.bounds)
            }
        }
    }

    private fun captureFocusedInputInternal(): FocusedInputCaptureResult = withFocusedNode(
        onMissing = {
            FocusedInputCaptureResult.Error(FocusedInputReadError.NO_FOCUSED_INPUT)
        },
    ) { node ->
        val descriptor = node.toDescriptor()
        when (FocusedInputPolicy.eligibility(descriptor)) {
            FocusedInputEligibility.ELIGIBLE -> FocusedInputCaptureResult.Ready(descriptor)
            FocusedInputEligibility.PASSWORD ->
                FocusedInputCaptureResult.Error(FocusedInputReadError.PASSWORD)
            FocusedInputEligibility.EMPTY ->
                FocusedInputCaptureResult.Error(FocusedInputReadError.EMPTY)
            FocusedInputEligibility.NOT_FOCUSED ->
                FocusedInputCaptureResult.Error(FocusedInputReadError.NO_FOCUSED_INPUT)
            FocusedInputEligibility.NOT_EDITABLE ->
                FocusedInputCaptureResult.Error(FocusedInputReadError.NOT_EDITABLE)
        }
    }

    private fun replaceFocusedInputInternal(
        original: FocusedInputDescriptor,
        replacement: String,
    ): FocusedInputReplaceResult = withFocusedNode(
        onMissing = { FocusedInputReplaceResult.TARGET_CHANGED },
    ) { node ->
        val current = node.toDescriptor()
        if (!FocusedInputPolicy.unchanged(original, current)) {
            return@withFocusedNode FocusedInputReplaceResult.TARGET_CHANGED
        }
        if (
            FocusedInputPolicy.eligibility(current) != FocusedInputEligibility.ELIGIBLE ||
            !current.supportsSetText
        ) {
            return@withFocusedNode FocusedInputReplaceResult.ACTION_REJECTED
        }
        val arguments = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                replacement,
            )
        }
        if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)) {
            FocusedInputReplaceResult.ACTION_ACCEPTED
        } else {
            FocusedInputReplaceResult.ACTION_REJECTED
        }
    }

    private fun verifyFocusedInputInternal(
        original: FocusedInputDescriptor,
        expectedText: String,
    ): Boolean = withFocusedNode(onMissing = { false }) { node ->
        val current = node.toDescriptor()
        FocusedInputPolicy.replacementMatches(original, current, expectedText)
    }

    private inline fun <T> withFocusedNode(
        onMissing: () -> T,
        block: (AccessibilityNodeInfo) -> T,
    ): T {
        check(Looper.myLooper() == Looper.getMainLooper()) {
            "Focused input access must run on the main thread"
        }
        val root = rootInActiveWindow ?: return onMissing()
        val focused = try {
            root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        } finally {
            recycleCompat(root)
        } ?: return onMissing()
        return try {
            block(focused)
        } finally {
            recycleCompat(focused)
        }
    }

    private fun AccessibilityNodeInfo.toDescriptor(): FocusedInputDescriptor {
        val passwordField = isPassword
        val bounds = Rect().also(::getBoundsInScreen)
        val supportsSetText = actionList.any {
            it.id == AccessibilityNodeInfo.ACTION_SET_TEXT
        }
        return FocusedInputDescriptor(
            packageName = packageName?.toString().orEmpty(),
            windowId = windowId,
            viewId = viewIdResourceName,
            className = className?.toString(),
            left = bounds.left,
            top = bounds.top,
            right = bounds.right,
            bottom = bounds.bottom,
            text = readNonPasswordInputText(passwordField) { text?.toString().orEmpty() },
            focused = isFocused,
            editable = isEditable,
            supportsSetText = supportsSetText,
            password = passwordField,
        )
    }

    @Suppress("DEPRECATION")
    private fun recycleCompat(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) node.recycle()
    }
}

enum class FocusedInputReadError {
    SERVICE_UNAVAILABLE,
    NO_FOCUSED_INPUT,
    PASSWORD,
    NOT_EDITABLE,
    EMPTY,
}

sealed interface FocusedInputCaptureResult {
    data class Ready(val descriptor: FocusedInputDescriptor) : FocusedInputCaptureResult
    data class Error(val reason: FocusedInputReadError) : FocusedInputCaptureResult
}

enum class FocusedInputReplaceResult {
    ACTION_ACCEPTED,
    TARGET_CHANGED,
    ACTION_REJECTED,
    SERVICE_UNAVAILABLE,
}
