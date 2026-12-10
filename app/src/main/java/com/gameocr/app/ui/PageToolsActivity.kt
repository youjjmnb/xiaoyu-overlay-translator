package com.gameocr.app.ui

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.gameocr.app.data.AppLocalePrefs
import com.gameocr.app.data.NodeDirectMode
import com.gameocr.app.data.ThemeModePrefs
import com.gameocr.app.data.TranslatorEngine
import com.gameocr.app.trigger.GameOcrAccessibilityService
import com.gameocr.app.ui.theme.GameOcrTheme
import com.gameocr.app.util.LastPageSource
import com.gameocr.app.util.RuntimePerformanceValueFormatter
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

/**
 * 本页工具（小鱼 fast20）：悬浮球长按菜单进入。
 * 一页三件事：本页耗时（N4）/ 保存分享译后图（N2）/ AI 问屏（N1）。
 */
@AndroidEntryPoint
class PageToolsActivity : ComponentActivity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocalePrefs.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            GameOcrTheme(themeMode = ThemeModePrefs.read(this)) {
                PageToolsScreen(onBack = { finish() })
            }
        }
    }
}

private fun nodeDirectModeLabel(mode: NodeDirectMode): String = when (mode) {
    NodeDirectMode.AUTO -> "自动"
    NodeDirectMode.PREFER -> "优先"
    NodeDirectMode.OFF -> "关闭"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PageToolsScreen(
    onBack: () -> Unit,
    viewModel: PageToolsViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val page by viewModel.pageResult.collectAsState()
    val timing by viewModel.pageTiming.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val qaState by viewModel.qaState.collectAsState()
    val imageMessage by viewModel.imageMessage.collectAsState()
    val qaConsentGiven by viewModel.qaConsentGiven.collectAsState()
    var question by remember { mutableStateOf("") }
    var pendingQaQuestion by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(imageMessage) {
        imageMessage?.let { message ->
            snackbarHostState.showSnackbar(message)
            viewModel.consumeImageMessage()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("本页工具") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // —— 本页耗时（N4）——
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                ),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text("本页耗时", style = MaterialTheme.typography.titleMedium)
                    val currentTiming = timing
                    if (currentTiming == null) {
                        Text(
                            "暂无数据：先用悬浮球翻译一页，这里会显示那一页的真实耗时。",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    } else {
                        Text(
                            "引擎：${currentTiming.engineName}",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        if (currentTiming.source == LastPageSource.NODE_DIRECT) {
                            Text(
                                "取文方式：节点直取（取文 ${currentTiming.nodeFetchMs ?: 0}ms · " +
                                    "${currentTiming.nodeCount ?: 0} 个节点，未走截屏 OCR）",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        } else {
                            Text(
                                "取文方式：截屏 OCR",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        Text(
                            "OCR ${RuntimePerformanceValueFormatter.duration(currentTiming.ocrMs)} · " +
                                "首字 ${RuntimePerformanceValueFormatter.duration(currentTiming.firstTokenMs)} · " +
                                "翻译总耗时 ${RuntimePerformanceValueFormatter.duration(currentTiming.translationTotalMs)}",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        val slow = currentTiming.translationTotalMs >
                            PageToolsViewModel.SLOW_TOTAL_THRESHOLD_MS
                        if (slow) {
                            val engine = settings?.translatorEngine
                            if (engine != null && engine != TranslatorEngine.GOOGLE) {
                                Text(
                                    "本次较慢，可切换 Google 引擎求快（译文会糙一些）。",
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Button(onClick = { viewModel.switchEngineToGoogle() }) {
                                    Text("切换到 Google 引擎")
                                }
                            } else if (engine == TranslatorEngine.GOOGLE) {
                                Text(
                                    "已经是 Google 引擎，本次慢多半是网络波动或页面内容太密。",
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                    }
                }
            }

            // —— 节点直取（fast21）——
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                ),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("节点直取", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "点悬浮球时先读当前窗口的无障碍节点文本：普通 App 能直接拿到原文，" +
                            "跳过截屏和 OCR，快很多；游戏、图片页节点没文本时自动回落截屏 OCR。" +
                            "密码框和输入框内容永远跳过，不读不译。",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    val currentMode = settings?.nodeDirectMode
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NodeDirectMode.entries.forEach { mode ->
                            if (currentMode == mode) {
                                Button(onClick = {}) { Text(nodeDirectModeLabel(mode)) }
                            } else {
                                OutlinedButton(
                                    onClick = { viewModel.setNodeDirectMode(mode) },
                                ) {
                                    Text(nodeDirectModeLabel(mode))
                                }
                            }
                        }
                    }
                    Text(
                        when (currentMode) {
                            NodeDirectMode.AUTO ->
                                "自动：≥3 个文本节点且总字数 ≥16 才直取，否则回落 OCR。"
                            NodeDirectMode.PREFER ->
                                "优先：有 1 个像样的文本节点就直取，回落更少。"
                            NodeDirectMode.OFF -> "关闭：始终走截屏 + OCR。"
                            null -> "设置加载中…"
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (!GameOcrAccessibilityService.isConnected()) {
                        Text(
                            "无障碍服务未开启：节点直取不可用，会自动回落截屏 OCR。" +
                                "开启路径：系统设置 → 无障碍 → 已安装的应用 → 屏译。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }

            // —— 流光效果（fast22）——
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                ),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("流光效果", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "翻译进行中，当前正在处理的那段原文上会有一道蓝紫粉的极光光带缓缓扫过；" +
                            "那段译文一落地，光带就淡出、移到下一段；整页翻完自动停，不费电。" +
                            "原位覆盖和双语贴附两种模式都有效。",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            if (settings?.auroraShimmerEnabled == true) "已开启" else "已关闭",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Switch(
                            checked = settings?.auroraShimmerEnabled == true,
                            onCheckedChange = { viewModel.setAuroraShimmerEnabled(it) },
                        )
                    }
                }
            }

            // —— 保存 / 分享译后图（N2）——
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                ),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("译后图", style = MaterialTheme.typography.titleMedium)
                    val currentPage = page
                    if (currentPage == null) {
                        Text(
                            "还没有可用的翻译结果：先用悬浮球翻译一页，再回来保存或分享译图。",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    } else {
                        Image(
                            bitmap = currentPage.bitmap.asImageBitmap(),
                            contentDescription = "最近一页截屏",
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(180.dp),
                            contentScale = ContentScale.Crop,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { viewModel.saveTranslatedImage() }) {
                                Text("保存译图")
                            }
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        val uri = viewModel.prepareShareImage()
                                        if (uri == null) {
                                            snackbarHostState.showSnackbar(
                                                "还没有可分享的译图，先翻译一页。"
                                            )
                                        } else {
                                            val intent = Intent(Intent.ACTION_SEND).apply {
                                                type = "image/png"
                                                putExtra(Intent.EXTRA_STREAM, uri)
                                                // 部分接收方只认 clipData 里的 Uri 授权，两个都给。
                                                clipData = ClipData.newRawUri("译图", uri)
                                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                            }
                                            context.startActivity(
                                                Intent.createChooser(intent, "分享译图")
                                            )
                                        }
                                    }
                                },
                            ) {
                                Text("分享译图")
                            }
                        }
                    }
                }
            }

            // —— AI 问屏（N1）——
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                ),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("问问这张图", style = MaterialTheme.typography.titleMedium)
                    val unsupported = viewModel.qaUnsupportedReason()
                    if (unsupported != null) {
                        Text(unsupported, style = MaterialTheme.typography.bodyMedium)
                    } else {
                        qaState.turns.forEach { turn ->
                            Text(
                                "问：${turn.question}",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(turn.answer, style = MaterialTheme.typography.bodyMedium)
                        }
                        qaState.streamingAnswer?.let { partial ->
                            Text(
                                if (partial.isEmpty()) "思考中…" else partial,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        qaState.error?.let { error ->
                            Text(
                                error,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                value = question,
                                onValueChange = { question = it },
                                modifier = Modifier.weight(1f),
                                placeholder = { Text("例如：这页在讲什么？这个报错什么意思？") },
                                enabled = !qaState.asking,
                                maxLines = 3,
                            )
                            Button(
                                onClick = {
                                    if (qaConsentGiven) {
                                        viewModel.ask(question)
                                        question = ""
                                    } else {
                                        // 首次外发先弹确认：写明截屏图具体发到哪家/哪个模型。
                                        pendingQaQuestion = question
                                    }
                                },
                                enabled = !qaState.asking && question.isNotBlank(),
                            ) {
                                Text(if (qaState.asking) "回答中" else "提问")
                            }
                        }
                        Text(
                            "截图会发送到：${viewModel.qaDestinationLabel()}。" +
                                "请勿在含敏感信息的页面使用。",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
    }

    // 问屏首次外发确认：截屏整页图会离开本机，必须让用户先看清具体去向再同意。
    pendingQaQuestion?.let { pending ->
        AlertDialog(
            onDismissRequest = { pendingQaQuestion = null },
            title = { Text("把截屏图发给模型？") },
            text = {
                Text(
                    "提问会把最近一页的整页截屏图发送到：${viewModel.qaDestinationLabel()}。" +
                        "图里能看到的内容对方都能看到，请勿在含敏感信息的页面使用。" +
                        "同意后不再重复询问。"
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.grantQaConsent()
                        pendingQaQuestion = null
                        viewModel.ask(pending)
                        question = ""
                    }
                ) {
                    Text("同意并提问")
                }
            },
            dismissButton = {
                OutlinedButton(onClick = { pendingQaQuestion = null }) {
                    Text("取消")
                }
            },
        )
    }
}
