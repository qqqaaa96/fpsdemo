package com.framecheck.app

import android.Manifest
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.size
import androidx.compose.ui.graphics.graphicsLayer
import com.framecheck.app.ui.bottombar.FloatingBottomBar
import com.framecheck.app.ui.bottombar.FloatingBottomBarItem
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.framecheck.app.capture.FrameCaptureService
import com.framecheck.app.core.DetectionBus
import com.framecheck.app.core.Profile
import com.framecheck.app.overlay.OverlayService
import com.framecheck.app.ui.FrameCheckTheme
import com.framecheck.app.ui.HairLine
import com.framecheck.app.ui.Ink
import com.framecheck.app.ui.InkFaint
import com.framecheck.app.ui.InkSoft
import com.framecheck.app.ui.OutlineChip
import com.framecheck.app.ui.Paper
import com.framecheck.app.ui.PaperAlt
import com.framecheck.app.ui.ParamHeader
import com.framecheck.app.ui.Rule
import com.framecheck.app.ui.SectionTag
import com.framecheck.app.ui.Segmented
import com.framecheck.app.ui.Signal
import com.framecheck.app.ui.StatusDot
import com.framecheck.app.ui.VSpace
import com.framecheck.app.ui.clickableNoRipple
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            FrameCheckTheme {
                MiuixTheme {
                    AppRoot()
                }
            }
        }
    }
}

/**
 * 应用主壳：液态玻璃底栏 + 两页内容。
 *
 * 关键：页面内容必须用 layerBackdrop(backdrop) 注册进 backdrop，
 * 底栏才能从同一张底层图上采样出折射。漏了这步底栏会变成实心色。
 */
@Composable
private fun AppRoot() {
    var selectedTab by remember { mutableStateOf(0) }

    val backdrop = rememberLayerBackdrop {
        drawRect(Paper)
        drawContent()
    }

    Box(Modifier.fillMaxSize().background(Paper)) {
        Box(Modifier.fillMaxSize().layerBackdrop(backdrop)) {
            // 页面切换：淡入 + 轻微位移，方向跟随 tab 方向
            AnimatedContent(
                targetState = selectedTab,
                transitionSpec = {
                    val forward = targetState > initialState
                    val dir = if (forward) 1 else -1
                    (fadeIn(tween(240)) + slideInHorizontally(tween(300)) { it / 14 * dir })
                        .togetherWith(
                            fadeOut(tween(170)) + slideOutHorizontally(tween(300)) { -it / 14 * dir }
                        )
                },
                label = "pageSwitch",
                modifier = Modifier.fillMaxSize()
            ) { page ->
                when (page) {
                    0 -> AppScreen()
                    else -> SettingsScreen()
                }
            }
        }

        FloatingBottomBar(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(start = 28.dp, end = 28.dp)
                .padding(bottom = 24.dp),
            selectedIndex = selectedTab,
            onSelected = { if (it != selectedTab) selectedTab = it },
            backdrop = backdrop,
            tabsCount = 2,
            isBlurEnabled = true
        ) { activateTab ->
            TabLabel(
                text = "主页",
                selected = selectedTab == 0,
                glyph = { sel -> GlassTabGlyph(selected = sel) },
                onClick = { activateTab(0) }
            )
            TabLabel(
                text = "设置",
                selected = selectedTab == 1,
                glyph = { sel -> GlassTabGlyph(selected = sel, isSettings = true) },
                onClick = { activateTab(1) }
            )
        }
    }
}

/**
 * 底栏里的单个 tab：图标 + 文字严格垂直居中。
 * 不用 Spacer 手动捣间距（会造成整体下移），交给固定高度容器居中。
 */
@Composable
private fun androidx.compose.foundation.layout.RowScope.TabLabel(
    text: String,
    selected: Boolean,
    glyph: @Composable (Boolean) -> Unit,
    onClick: () -> Unit
) {
    val scale by animateFloatAsState(
        targetValue = if (selected) 1f else 0.94f,
        animationSpec = spring(dampingRatio = 0.62f, stiffness = 900f),
        label = "tabScale"
    )
    // 注意：FloatingBottomBarItem 内部已调用 weight(1f)，这里不能再调一次
    FloatingBottomBarItem(
        selected = selected,
        onClick = onClick,
        modifier = Modifier
            .defaultMinSize(minWidth = 76.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
    ) {
        // 固定 52dp 容器，内部整体居中，图标与文字间距固定 3dp
        Box(
            Modifier.height(52.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                glyph(selected)
                Spacer(Modifier.height(3.dp))
                Text(
                    text = text,
                    fontSize = 10.sp,
                    lineHeight = 12.sp,
                    color = if (selected) Ink else InkFaint,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                )
            }
        }
    }
}

/** 简单位图：主页是网格，设置是滑杆；用 Canvas 画，不依赖任何图标库 */
@Composable
private fun GlassTabGlyph(selected: Boolean, isSettings: Boolean = false) {
    val color = if (selected) Ink else InkFaint
    androidx.compose.foundation.Canvas(Modifier.size(19.dp)) {
        val s = size.minDimension
        val sw = s * 0.11f
        if (!isSettings) {
            // 主页：四个小方块
            val g = s * 0.10f
            val cell = (s - g) / 2f
            drawRect(color, topLeft = androidx.compose.ui.geometry.Offset(0f, 0f),
                size = androidx.compose.ui.geometry.Size(cell, cell))
            drawRect(color, topLeft = androidx.compose.ui.geometry.Offset(cell + g, 0f),
                size = androidx.compose.ui.geometry.Size(cell, cell))
            drawRect(color, topLeft = androidx.compose.ui.geometry.Offset(0f, cell + g),
                size = androidx.compose.ui.geometry.Size(cell, cell))
            drawRect(color, topLeft = androidx.compose.ui.geometry.Offset(cell + g, cell + g),
                size = androidx.compose.ui.geometry.Size(cell, cell))
        } else {
            // 设置：三条滑杆
            for (i in 0..2) {
                val y = s * (0.2f + i * 0.3f)
                drawLine(color, androidx.compose.ui.geometry.Offset(0f, y),
                    androidx.compose.ui.geometry.Offset(s, y), sw)
                val knobX = when (i) { 0 -> s * 0.7f; 1 -> s * 0.35f; else -> s * 0.55f }
                drawCircle(color, radius = sw * 1.4f,
                    center = androidx.compose.ui.geometry.Offset(knobX, y))
            }
        }
    }
}

/** 设置页：目前留空 */
@Composable
private fun SettingsScreen() {
    Column(
        Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .padding(start = 22.dp, end = 22.dp, bottom = 118.dp)
    ) {
        VSpace(26)
        Text(
            text = "FRAME / CHECK",
            style = androidx.compose.material3.MaterialTheme.typography.labelSmall,
            color = InkFaint
        )
        VSpace(10)
        Text(
            text = "设置",
            style = androidx.compose.material3.MaterialTheme.typography.displaySmall,
            color = Ink
        )
    }
}

@Composable
private fun AppScreen() {
    val ctx = LocalContext.current

    var hasOverlay by remember { mutableStateOf(Settings.canDrawOverlays(ctx)) }
    var running by remember { mutableStateOf(DetectionBus.running) }
    var profileIndex by remember { mutableStateOf(1) }
    var sensitivity by remember { mutableStateOf(1.0f) }
    var originX by remember { mutableStateOf(0.5f) }
    var originY by remember { mutableStateOf(0.08f) }
    var frames by remember { mutableStateOf(0L) }
    var targets by remember { mutableStateOf(0) }
    var cost by remember { mutableStateOf(0L) }
    var message by remember { mutableStateOf("") }
    var starting by remember { mutableStateOf(false) }
    var visionReady by remember { mutableStateOf(false) }
    var visionError by remember { mutableStateOf("") }
    var visionCost by remember { mutableStateOf(0L) }
    var visionBackend by remember { mutableStateOf("") }
    var visionLayout by remember { mutableStateOf("") }
    var detectMode by remember { mutableStateOf(DetectionBus.detectMode) }
    var vision2Ready by remember { mutableStateOf(false) }
    var vision2Cost by remember { mutableStateOf(0L) }
    var visionInferError by remember { mutableStateOf("") }
    var visionMaxScore by remember { mutableStateOf(0f) }
    var visionRawCount by remember { mutableStateOf(0) }

    // 回到界面时刷新授权状态
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasOverlay = Settings.canDrawOverlays(ctx)
                running = DetectionBus.running
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    LaunchedEffect(Unit) {
        while (true) {
            frames = DetectionBus.frameCount
            targets = DetectionBus.activeTargets
            cost = DetectionBus.costMs
            message = DetectionBus.message
            running = DetectionBus.running
            // 这两个必须同步到 state，否则 Compose 感知不到模型加载状态变化
            visionReady = DetectionBus.visionReady
            visionError = DetectionBus.visionError
            visionCost = DetectionBus.visionCostMs
            visionBackend = DetectionBus.visionBackend
            visionLayout = DetectionBus.visionLayout
            vision2Ready = DetectionBus.vision2Ready
            vision2Cost = DetectionBus.vision2CostMs
            visionInferError = DetectionBus.visionInferError
            visionMaxScore = DetectionBus.visionMaxScore
            visionRawCount = DetectionBus.visionRawCount
            delay(200)
        }
    }

    val projectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        starting = false
        if (result.resultCode == android.app.Activity.RESULT_OK && data != null) {
            FrameCaptureService.lastProfile = Profile.values()[profileIndex]
            DetectionBus.requestedProfile = Profile.values()[profileIndex]
            DetectionBus.requestedSensitivity = sensitivity
            message = "正在启动采集…"
            try {
                // 先启动录屏服务（参数先落静态），叠加层由服务自己拉起，
                // 避免中间窗口期被系统杀进程导致参数丢失
                FrameCaptureService.start(ctx, result.resultCode, data)
            } catch (t: Throwable) {
                message = "启动录屏失败：${t.javaClass.simpleName}"
                running = false
            }
        } else {
            message = "已取消录屏授权"
        }
    }

    val requestProjectionNow: () -> Unit = {
        val mpm = ctx.getSystemService(MediaProjectionManager::class.java)
        try {
            projectionLauncher.launch(mpm.createScreenCaptureIntent())
        } catch (t: Throwable) {
            starting = false
            message = "无法申请录屏：${t.javaClass.simpleName}"
        }
    }

    // 通知权限回调里接着拉录屏授权，保证串行，不两个 Activity 抢夺
    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        // 不管用户授不授通知，都要继续录屏流程
        requestProjectionNow()
    }

    val launchCapture: () -> Unit = {
        if (starting) {
            // 防重复点击
        } else if (!Settings.canDrawOverlays(ctx)) {
            message = "请先开启悬浮窗权限"
        } else {
            starting = true
            message = ""
            // 只在没通知权限时申请，且必须等它返回后再拉录屏授权
            if (Build.VERSION.SDK_INT >= 33 &&
                ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                requestProjectionNow()
            }
        }
    }

    val stopAll: () -> Unit = {
        // 先停录屏（它会自己清理虚拟屏），再撤掉叠加层
        runCatching { FrameCaptureService.stop(ctx) }
        runCatching { OverlayService.hide(ctx) }
        running = false
        DetectionBus.running = false
        DetectionBus.shapes = emptyList()
        DetectionBus.message = ""
    }

    // 把 UI 调参推给运行时
    LaunchedEffect(profileIndex) {
        FrameCaptureService.lastProfile = Profile.values()[profileIndex]
        DetectionBus.requestedProfile = Profile.values()[profileIndex]
        DetectionBus.message = ""
    }
    LaunchedEffect(sensitivity) {
        DetectionBus.requestedSensitivity = sensitivity
    }
    LaunchedEffect(originX, originY) {
        com.framecheck.app.capture.DetectionBusBridge.originXRatio = originX
        com.framecheck.app.capture.DetectionBusBridge.originTopRatio = originY
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Paper)
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .verticalScroll(rememberScrollState())
                // 底部留出悬浮底栏的高度，避免内容被遮住
                .padding(start = 22.dp, end = 22.dp, bottom = 118.dp)
        ) {
            VSpace(26)

            // 顶部状态条
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "FRAME / CHECK",
                    style = androidx.compose.material3.MaterialTheme.typography.labelSmall,
                    color = InkFaint
                )
                Spacer(Modifier.weight(1f))
                StatusDot(running)
                Text(
                    text = if (running) "检测中" else "待机",
                    style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                    color = if (running) Signal else InkFaint,
                    modifier = Modifier.padding(start = 6.dp)
                )
            }

            VSpace(10)

            // 标题：大字 + 细横线
            Text(
                text = "帧查兵",
                style = androidx.compose.material3.MaterialTheme.typography.displaySmall,
                color = Ink
            )
            VSpace(4)
            Text(
                text = "纯画面帧差检测 · 不需 root",
                style = androidx.compose.material3.MaterialTheme.typography.bodyMedium,
                color = InkSoft
            )
            VSpace(14)
            Rule()

            VSpace(22)

            // 主按钮
            PrimaryButton(
                text = if (running) "停止检测" else "开始检测",
                active = running,
                onClick = { if (running) stopAll() else launchCapture() }
            )
            VSpace(10)
            Text(
                text = if (running)
                    "检测中：切换到你想要观察的应用，叠加层会自动出现在最上层。"
                else
                    "点击后需授权屏幕录制，然后选择要检测的应用。",
                style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                color = InkFaint
            )
            if (message.isNotEmpty()) {
                VSpace(8)
                Text(
                    text = message,
                    style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                    color = Color(0xFFB23A3A)
                )
            }

            VSpace(22)

            // 识别模式：三选一
            SectionTag("识别模式", trailing = when (detectMode) {
                0 -> "全部变化"
                2 -> "人物模式"
                else -> "智能整体"
            })
            VSpace(10)
            Segmented(
                options = listOf("全部变化", "智能整体", "人物模式"),
                selectedIndex = detectMode,
                onSelect = {
                    detectMode = it
                    DetectionBus.detectMode = it
                }
            )
            VSpace(8)
            Text(
                when (detectMode) {
                    0 -> "纯帧差，延迟最低。所有在动的东西都框，一个物体会被拆成多个小框。"
                    2 -> "只框 AI 识别为人物（person）的目标，其余一律不画。表情包、图标、场景变化全部忽略。"
                    else -> "帧差先出框保证零延迟，AI 在后台判定哪些是“整体物体”，把内部碎框吞掉。"
                },
                style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                color = InkFaint
            )

            VSpace(24)

            // 仪表盘：三格数据
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(1.dp)
            ) {
                StatCell("帧数", frames.toString(), Modifier.weight(1f))
                StatCell("目标", targets.toString(), Modifier.weight(1f))
                StatCell("耗时", "${cost}ms", Modifier.weight(1f))
            }
            VSpace(8)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                StatusDot(visionReady)
                Text(
                    text = if (visionReady)
                        if (vision2Ready)
                            "双模型 · ${visionBackend} · 推理 ${visionCost}ms + ${vision2Cost}ms"
                        else
                            "AI 模型已加载 · ${visionBackend} · ${visionLayout} · 推理 ${visionCost}ms"
                    else
                        "AI 模型未加载，当前为帧差模式",
                    style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                    color = if (visionReady) Signal else InkFaint,
                    modifier = Modifier.padding(start = 6.dp)
                )
            }
            if (visionReady) {
                VSpace(4)
                Text(
                    text = "候选 ${visionRawCount} · 最高分 ${String.format("%.3f", visionMaxScore)}" +
                        if (visionInferError.isNotEmpty()) " · 推理错误: ${visionInferError}" else "",
                    style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                    color = if (visionInferError.isNotEmpty()) Color(0xFFB23A3A) else InkFaint
                )
            }
            if (!visionReady && visionError.isNotEmpty()) {
                VSpace(6)
                Text(
                    text = "加载失败原因：${visionError}",
                    style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                    color = Color(0xFFB23A3A)
                )
            }

            VSpace(26)

            // 权限清单
            SectionTag("运行条件", trailing = if (hasOverlay) "已就绪" else "待授权")
            VSpace(10)
            PermissionRow(
                title = "悬浮窗权限",
                desc = "在游戏/应用上绘制线条与方框",
                granted = hasOverlay,
                onGrant = {
                    val i = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + ctx.packageName)
                    )
                    runCatching { ctx.startActivity(i) }
                }
            )
            VSpace(20)

            // 检测参数
            SectionTag("检测强度", trailing = Profile.values()[profileIndex].label)
            VSpace(10)
            Segmented(
                options = Profile.values().map { it.label },
                selectedIndex = profileIndex,
                onSelect = { profileIndex = it }
            )
            VSpace(8)
            Text(
                text = when (profileIndex) {
                    0 -> "小目标也捕捉，适合静止场景，误报也最多。"
                    1 -> "日常使用档位，兼顾灵敏与稳定。"
                    else -> "只捕捉明显变化，帧率与耗电最省。"
                },
                style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                color = InkFaint
            )

            VSpace(26)

            SectionTag("灵敏度", trailing = String.format("%.2fx", sensitivity))
            VSpace(12)
            SliderRow(
                value = sensitivity,
                min = 0.5f,
                max = 2.0f,
                onChange = { sensitivity = it }
            )
            VSpace(4)
            Text(
                text = "往右更敏感：更容易捕捉微小变化，也更容易误判。",
                style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                color = InkFaint
            )

            VSpace(26)

            SectionTag("拉线原点")
            VSpace(12)
            ParamHeader(
                title = "水平位置",
                value = "${(originX * 100).toInt()}%",
                hint = "屏幕顶部延伸线的起点"
            )
            VSpace(10)
            SliderRow(value = originX, min = 0.1f, max = 0.9f, onChange = { originX = it })
            VSpace(14)
            ParamHeader(
                title = "垂直高度",
                value = "${(originY * 100).toInt()}%",
                hint = "往下移可避开摄像头孔位"
            )
            VSpace(10)
            SliderRow(value = originY, min = 0.01f, max = 0.25f, onChange = { originY = it })

            VSpace(26)

            // 预览示意：说明“静止后线条消失”
            SectionTag("行为说明")
            VSpace(10)
            ExplainRow("出现", "画面局部开始变化时，框住该区域并从顶部拉线。")
            ExplainRow("跟随", "目标持续移动时，框与线实时跟随。")
            ExplainRow("消失", "目标静止后不再画线画框，直到它再次动起来。")
            ExplainRow("多目标", "按连通块分别追踪，各自一条线、一个框。")

            VSpace(28)
            Rule()
            VSpace(12)
            Text(
                text = "免责声明：本应用仅做屏幕像素变化的可视化分析，不修改、不注入、不读取任何应用的内部数据。",
                style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                color = InkFaint
            )
            VSpace(30)
        }
    }
}

@Composable
private fun PrimaryButton(text: String, active: Boolean, onClick: () -> Unit) {
    val bg by animateColorAsState(
        targetValue = if (active) Paper else Ink,
        animationSpec = tween(280),
        label = "btnBg"
    )
    val fg by animateColorAsState(
        targetValue = if (active) Ink else Paper,
        animationSpec = tween(280),
        label = "btnFg"
    )

    Box(
        Modifier
            .fillMaxWidth()
            .height(56.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .then(if (active) Modifier.border(1.5.dp, Ink, RoundedCornerShape(12.dp)) else Modifier)
            .clickableNoRipple { onClick() },
        contentAlignment = Alignment.Center
    ) {
        // 文字切换也做淡入淡出，避免直接跳变
        androidx.compose.animation.AnimatedContent(
            targetState = text,
            transitionSpec = {
                (androidx.compose.animation.fadeIn(tween(180)))
                    .togetherWith(androidx.compose.animation.fadeOut(tween(120)))
            },
            label = "btnText"
        ) { t ->
            Text(
                text = t,
                style = androidx.compose.material3.MaterialTheme.typography.headlineSmall,
                color = fg,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun StatCell(label: String, value: String, modifier: Modifier = Modifier) {
    Column(
        modifier
            .background(PaperAlt)
            .padding(vertical = 12.dp, horizontal = 12.dp)
    ) {
        Text(label, style = androidx.compose.material3.MaterialTheme.typography.labelSmall, color = InkFaint)
        VSpace(4)
        Text(
            text = value,
            style = androidx.compose.material3.MaterialTheme.typography.headlineSmall,
            color = Ink,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun PermissionRow(title: String, desc: String, granted: Boolean, onGrant: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = androidx.compose.material3.MaterialTheme.typography.titleMedium, color = Ink)
            Text(desc, style = androidx.compose.material3.MaterialTheme.typography.bodySmall, color = InkFaint)
        }
        if (granted) {
            Text(
                "已授权",
                style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                color = Signal,
                fontWeight = FontWeight.Medium
            )
        } else {
            OutlineChip(text = "去授权", onClick = onGrant)
        }
    }
}

@Composable
private fun ExplainRow(k: String, v: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Box(
            Modifier
                .width(46.dp)
                .height(20.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(PaperAlt),
            contentAlignment = Alignment.Center
        ) {
            Text(k, style = androidx.compose.material3.MaterialTheme.typography.labelSmall, color = Ink)
        }
        Text(
            v,
            style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
            color = InkSoft,
            modifier = Modifier.padding(start = 10.dp)
        )
    }
}

/** 极简滑杆：细线 + 小圆点，不用 Material 默认样式 */
@Composable
private fun SliderRow(value: Float, min: Float, max: Float, onChange: (Float) -> Unit) {
    Box(
        Modifier
            .fillMaxWidth()
            .height(30.dp)
    ) {
        androidx.compose.material3.Slider(
            value = value,
            onValueChange = onChange,
            valueRange = min..max,
            colors = androidx.compose.material3.SliderDefaults.colors(
                thumbColor = Ink,
                activeTrackColor = Ink,
                inactiveTrackColor = HairLine
            )
        )
    }
}
