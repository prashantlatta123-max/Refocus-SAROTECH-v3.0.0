package com.sarotech.refocus.ui.editor

import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Color as AndroidColor
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.sarotech.refocus.R
import com.sarotech.refocus.engine.*
import com.sarotech.refocus.ui.about.AboutScreen
import com.sarotech.refocus.ui.components.DynamicApertureIcon
import com.sarotech.refocus.ui.components.MechanicalApertureDial
import com.sarotech.refocus.ui.theme.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.min

@Composable
fun EditorScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val depthEngine = remember { DepthEngine(context) }
    val bokehRenderer = remember { BokehRenderer() }
    val enhancerEngine = remember { AiEnhancerEngine() }

    DisposableEffect(Unit) {
        onDispose {
            depthEngine.close()
            bokehRenderer.release()
        }
    }

    var fullBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var preEnhanceBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var previewSource by remember { mutableStateOf<Bitmap?>(null) }
    var baseDepthMap by remember { mutableStateOf<Bitmap?>(null) }
    var activeDepthMap by remember { mutableStateOf<Bitmap?>(null) }
    var renderedBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var engineBadge by remember { mutableStateOf<String?>(null) }

    var params by remember { mutableStateOf(RefocusParams()) }
    var selectedPresetId by remember { mutableStateOf("natural_50") }
    var selectedTab by remember { mutableStateOf(EditorTab.APERTURE) }
    var showOriginalHold by remember { mutableStateOf(false) }
    var splitMode by remember { mutableStateOf(false) }
    var splitPosition by remember { mutableFloatStateOf(0.5f) }
    var showAbout by remember { mutableStateOf(false) }
    var showExportDialog by remember { mutableStateOf(false) }

    var busyMessage by remember { mutableStateOf<String?>(null) }
    var busyProgress by remember { mutableFloatStateOf(0f) }

    // 3D Depth Brush state
    var brushMode by remember { mutableStateOf(DepthBrushMode.FOCUS) }
    var brushRadiusNorm by remember { mutableFloatStateOf(0.07f) }
    var brushOverlayEnabled by remember { mutableStateOf(true) }
    var brushRevision by remember { mutableIntStateOf(0) }

    // Zone Grade state
    var editingForeground by remember { mutableStateOf(true) }

    // AI Enhancer state
    var enhanceStrength by remember { mutableFloatStateOf(0.85f) }

    // Tap-to-Refocus reticle animation
    var reticleVisible by remember { mutableStateOf(false) }
    var reticlePos by remember { mutableStateOf(Offset(0.5f, 0.5f)) }
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }

    val effectiveParams = remember(params, selectedTab, brushOverlayEnabled) {
        params.copy(showBrushOverlay = (selectedTab == EditorTab.BRUSH && brushOverlayEnabled))
    }

    LaunchedEffect(previewSource, activeDepthMap, effectiveParams, brushRevision, splitMode, splitPosition) {
        val src = previewSource ?: return@LaunchedEffect
        val dep = activeDepthMap ?: return@LaunchedEffect
        renderedBitmap = bokehRenderer.render(
            source = src,
            depthMap = dep,
            params = effectiveParams,
            splitPos = if (splitMode) splitPosition else -1f
        )
    }

    LaunchedEffect(reticlePos, reticleVisible) {
        if (reticleVisible) {
            delay(850)
            reticleVisible = false
        }
    }

    fun mapTouchToImageUv(touch: Offset, imgW: Int, imgH: Int, box: IntSize): Offset? {
        if (box.width <= 0 || box.height <= 0 || imgW <= 0 || imgH <= 0) return null
        val scale = min(box.width.toFloat() / imgW, box.height.toFloat() / imgH)
        val drawnW = imgW * scale
        val drawnH = imgH * scale
        val left = (box.width - drawnW) / 2f
        val top = (box.height - drawnH) / 2f
        val u = (touch.x - left) / drawnW
        val v = (touch.y - top) / drawnH
        if (u < 0f || u > 1f || v < 0f || v > 1f) return null
        return Offset(u, v)
    }

    fun loadBitmapIntoEditor(bmp: Bitmap, keepParams: Boolean = false) {
        scope.launch {
            busyMessage = "1/3 Running 3D Depth AI..."
            busyProgress = 0.10f
            fullBitmap = bmp

            // Smooth 1080px preview proxy; full original resolution is rendered on Save
            val maxPrev = 1080f
            val scale = min(1f, maxPrev / maxOf(bmp.width, bmp.height).coerceAtLeast(1))
            val prev = if (scale < 1f) {
                Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true)
            } else bmp
            previewSource = prev

            val analysis = depthEngine.analyze3DDepth(prev) { msg, p ->
                busyMessage = msg
                busyProgress = p
            }
            baseDepthMap = analysis.depthMapBitmap
            activeDepthMap = analysis.depthMapBitmap.copy(Bitmap.Config.ARGB_8888, true)
            engineBadge = analysis.engineLabel

            params = if (keepParams) {
                params.copy(
                    focusX = analysis.autoFocusX,
                    focusY = analysis.autoFocusY,
                    focusDepth = analysis.autoFocusDepth
                )
            } else {
                selectedPresetId = "natural_50"
                RefocusParams(
                    focusX = analysis.autoFocusX,
                    focusY = analysis.autoFocusY,
                    focusDepth = analysis.autoFocusDepth
                )
            }
            busyProgress = 0f
            busyMessage = null
            Toast.makeText(context, "${analysis.engineLabel} Ready!", Toast.LENGTH_SHORT).show()
        }
    }

    val photoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                busyMessage = "Loading photo..."
                busyProgress = 0.05f
                val loaded = ExportPipeline.loadOrientedBitmap(context, uri)
                if (loaded != null) {
                    preEnhanceBitmap = null
                    loadBitmapIntoEditor(loaded, keepParams = false)
                } else {
                    busyMessage = null
                    busyProgress = 0f
                    Toast.makeText(context, "Photo load nahi ho payi", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    fun paint3DDepthAt(normX: Float, normY: Float) {
        val dep = activeDepthMap ?: return
        val cx = normX.coerceIn(0f, 1f) * dep.width
        val cy = normY.coerceIn(0f, 1f) * dep.height
        val rad = (brushRadiusNorm * maxOf(dep.width, dep.height)).coerceAtLeast(10f)

        val targetByte = when (brushMode) {
            DepthBrushMode.FOCUS -> (params.focusDepth * 255f).toInt().coerceIn(0, 255)
            DepthBrushMode.FAR_BG -> 12
            DepthBrushMode.NEAR_FG -> 248
        }
        val paintColor = AndroidColor.argb(150, targetByte, targetByte, targetByte)
        val transparent = AndroidColor.argb(0, targetByte, targetByte, targetByte)

        val c = AndroidCanvas(dep)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(cx, cy, rad, paintColor, transparent, Shader.TileMode.CLAMP)
        }
        c.drawCircle(cx, cy, rad, p)
        brushRevision++
    }

    fun runExport(losslessPng: Boolean) {
        val srcFull = fullBitmap ?: return
        val dep = activeDepthMap ?: return
        scope.launch {
            busyMessage = if (losslessPng) "Saving Lossless PNG..." else "Saving Full-Res HD JPEG..."
            busyProgress = 0.40f
            val finalRender = bokehRenderer.render(
                source = srcFull,
                depthMap = dep,
                params = params.copy(showDepthMap = false, showBrushOverlay = false),
                splitPos = -1f
            )
            busyProgress = 0.85f
            val saved = ExportPipeline.saveToGallery(context, finalRender, losslessPng = losslessPng)
            finalRender.recycle()
            busyMessage = null
            busyProgress = 0f
            Toast.makeText(
                context,
                if (saved) "Photo Saved in Pictures/Refocus" else "Save fail ho gaya",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    val glassBorder = Brush.linearGradient(
        listOf(GoldAccent.copy(alpha = 0.30f), Color.White.copy(alpha = 0.08f))
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(PureBlack)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        // 1. COMPACT TOP BAR (Guaranteed zero-clipping Save button on all screen widths)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { showAbout = true }
                    .padding(horizontal = 4.dp, vertical = 4.dp)
            ) {
                DynamicApertureIcon(fStop = params.currentFStop, modifier = Modifier.size(22.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "REFOCUS",
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.6.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = engineBadge ?: "SAROTECH 3D",
                        color = GoldAccent.copy(alpha = 0.85f),
                        fontSize = 9.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            SmallPillButton(
                label = if (previewSource == null) "Open" else "New",
                active = false,
                onClick = {
                    photoPicker.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                    )
                }
            )

            if (fullBitmap != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(GoldAccent)
                        .clickable { showExportDialog = true }
                        .padding(horizontal = 12.dp, vertical = 7.dp)
                ) {
                    Image(
                        painter = painterResource(R.drawable.ic_action_export),
                        contentDescription = "Save Photo",
                        colorFilter = ColorFilter.tint(PureBlack),
                        modifier = Modifier.size(15.dp)
                    )
                    Text(
                        text = "Save",
                        color = PureBlack,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }

        // 2. FULL-BLEED PHOTO CANVAS (Tap Anywhere 3D Refocus + Split + 3D Depth Map)
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 8.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(Color(0xFF09090B)),
            contentAlignment = Alignment.Center
        ) {
            val shown = if (showOriginalHold) previewSource else (renderedBitmap ?: previewSource)

            if (shown == null) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .clip(RoundedCornerShape(22.dp))
                        .border(0.8.dp, glassBorder, RoundedCornerShape(22.dp))
                        .background(GlassDark)
                        .clickable {
                            photoPicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                            )
                        }
                        .padding(horizontal = 30.dp, vertical = 26.dp)
                ) {
                    DynamicApertureIcon(fStop = 0.95f, modifier = Modifier.size(52.dp))
                    Spacer(Modifier.height(14.dp))
                    Text("Select a Photo", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    Spacer(Modifier.height(5.dp))
                    Text("True 3D Depth • FG/BG Bokeh • AI Restore", color = MutedGrey, fontSize = 11.sp)
                }
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .onSizeChanged { canvasSize = it }
                        .pointerInput(selectedTab, splitMode, activeDepthMap, shown.width, shown.height) {
                            when {
                                splitMode -> {
                                    detectDragGestures(
                                        onDragStart = { pos ->
                                            mapTouchToImageUv(pos, shown.width, shown.height, canvasSize)?.let { uv ->
                                                splitPosition = uv.x.coerceIn(0.05f, 0.95f)
                                            }
                                        },
                                        onDrag = { change, _ ->
                                            change.consume()
                                            mapTouchToImageUv(change.position, shown.width, shown.height, canvasSize)?.let { uv ->
                                                splitPosition = uv.x.coerceIn(0.05f, 0.95f)
                                            }
                                        }
                                    )
                                }
                                selectedTab == EditorTab.BRUSH -> {
                                    detectDragGestures(
                                        onDragStart = { pos ->
                                            mapTouchToImageUv(pos, shown.width, shown.height, canvasSize)?.let { uv ->
                                                paint3DDepthAt(uv.x, uv.y)
                                            }
                                        },
                                        onDrag = { change, _ ->
                                            change.consume()
                                            mapTouchToImageUv(change.position, shown.width, shown.height, canvasSize)?.let { uv ->
                                                paint3DDepthAt(uv.x, uv.y)
                                            }
                                        }
                                    )
                                }
                                else -> {
                                    detectTapGestures(
                                        onTap = { pos ->
                                            val dep = activeDepthMap ?: return@detectTapGestures
                                            val uv = mapTouchToImageUv(pos, shown.width, shown.height, canvasSize)
                                                ?: return@detectTapGestures
                                            val pxX = (uv.x * dep.width).toInt().coerceIn(0, dep.width - 1)
                                            val pxY = (uv.y * dep.height).toInt().coerceIn(0, dep.height - 1)
                                            val tapped3D = AndroidColor.red(dep.getPixel(pxX, pxY)) / 255f
                                            params = params.copy(
                                                focusX = uv.x,
                                                focusY = uv.y,
                                                focusDepth = tapped3D
                                            )
                                            reticlePos = pos
                                            reticleVisible = true
                                        },
                                        onPress = {
                                            val holdJob = scope.launch {
                                                delay(240)
                                                showOriginalHold = true
                                            }
                                            tryAwaitRelease()
                                            holdJob.cancel()
                                            showOriginalHold = false
                                        }
                                    )
                                }
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    val alphaAnim by animateFloatAsState(
                        targetValue = if (showOriginalHold) 0.98f else 1f,
                        animationSpec = tween(140),
                        label = "compareAlpha"
                    )
                    Image(
                        bitmap = shown.asImageBitmap(),
                        contentDescription = "Canvas",
                        contentScale = ContentScale.Fit,
                        alpha = alphaAnim,
                        modifier = Modifier.fillMaxSize()
                    )

                    androidx.compose.animation.AnimatedVisibility(
                        visible = reticleVisible,
                        enter = fadeIn(tween(120)),
                        exit = fadeOut(tween(300))
                    ) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            val r = 28.dp.toPx()
                            drawCircle(
                                color = GoldAccent,
                                radius = r,
                                center = reticlePos,
                                style = Stroke(width = 1.6.dp.toPx())
                            )
                            drawCircle(color = BurgundyAccent, radius = 3.dp.toPx(), center = reticlePos)
                        }
                    }

                    // Floating Canvas Quick Controls (Top-Right inside photo frame)
                    Row(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        GlassChip(label = "Split", active = splitMode) { splitMode = !splitMode }
                        GlassChip(label = "3D Map", active = params.showDepthMap) {
                            params = params.copy(showDepthMap = !params.showDepthMap)
                        }
                    }

                    if (showOriginalHold) {
                        Text(
                            text = "ORIGINAL",
                            color = PureBlack,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(10.dp)
                                .clip(RoundedCornerShape(50))
                                .background(GoldAccent)
                                .padding(horizontal = 12.dp, vertical = 4.dp)
                        )
                    } else if (splitMode) {
                        Text(
                            text = "BEFORE ⇄ AFTER",
                            color = GoldAccent,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(10.dp)
                                .clip(RoundedCornerShape(50))
                                .background(Color.Black.copy(alpha = 0.72f))
                                .border(0.6.dp, GoldAccent.copy(alpha = 0.5f), RoundedCornerShape(50))
                                .padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            if (busyMessage != null) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.74f)),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .clip(RoundedCornerShape(18.dp))
                            .background(GlassDark)
                            .border(0.7.dp, glassBorder, RoundedCornerShape(18.dp))
                            .padding(horizontal = 26.dp, vertical = 20.dp)
                    ) {
                        CircularProgressIndicator(color = GoldAccent, strokeWidth = 2.2.dp, modifier = Modifier.size(30.dp))
                        Spacer(Modifier.height(12.dp))
                        Text(busyMessage ?: "", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        if (busyProgress > 0f) {
                            Spacer(Modifier.height(8.dp))
                            LinearProgressIndicator(
                                progress = { busyProgress.coerceIn(0f, 1f) },
                                color = GoldAccent,
                                trackColor = Color.White.copy(alpha = 0.14f),
                                modifier = Modifier.width(170.dp)
                            )
                        }
                    }
                }
            }
        }

        // 3. FROSTED GLASS TOOL CONTROLS PANEL
        if (previewSource != null) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 6.dp)
                    .clip(RoundedCornerShape(22.dp))
                    .background(GlassDark)
                    .border(0.6.dp, glassBorder, RoundedCornerShape(22.dp))
                    .padding(horizontal = 14.dp, vertical = 10.dp)
            ) {
                AnimatedContent(targetState = selectedTab, label = "toolPanel") { tab ->
                    when (tab) {
                        EditorTab.PRESETS -> {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    RefocusParams.PRO_PRESETS.forEach { preset ->
                                        val active = selectedPresetId == preset.id
                                        Column(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(14.dp))
                                                .background(if (active) GoldAccent.copy(alpha = 0.18f) else Color(0xFF1A1A20))
                                                .border(
                                                    0.8.dp,
                                                    if (active) GoldAccent else Color.White.copy(alpha = 0.08f),
                                                    RoundedCornerShape(14.dp)
                                                )
                                                .clickable {
                                                    selectedPresetId = preset.id
                                                    params = preset.applyTo(params)
                                                }
                                                .padding(horizontal = 14.dp, vertical = 10.dp)
                                        ) {
                                            Text(
                                                preset.name,
                                                color = if (active) GoldAccent else Color.White,
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                            Text(preset.tag, color = MutedGrey, fontSize = 10.sp)
                                        }
                                    }
                                }
                                CompactSlider("Blur Intensity", params.blurStrength, 0f..1.8f) {
                                    params = params.copy(blurStrength = it)
                                }
                                CompactSlider("Bokeh Balls", params.highlightBloom, 0f..1f) {
                                    params = params.copy(highlightBloom = it)
                                }
                            }
                        }

                        EditorTab.APERTURE -> {
                            Column {
                                MechanicalApertureDial(
                                    selectedIndex = params.fStopIndex,
                                    onStopChanged = { params = params.copy(fStopIndex = it) }
                                )
                                CompactSlider("Blur Strength", params.blurStrength, 0f..1.8f) {
                                    params = params.copy(blurStrength = it)
                                }
                                CompactSlider("Focus Range", params.dofRange, 0.04f..0.40f) {
                                    params = params.copy(dofRange = it)
                                }
                                CompactSlider("Bokeh Balls", params.highlightBloom, 0f..1f) {
                                    params = params.copy(highlightBloom = it)
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 2.dp)
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    SmallPillButton(
                                        label = "FG Blur",
                                        active = params.foregroundBlur,
                                        onClick = { params = params.copy(foregroundBlur = !params.foregroundBlur) }
                                    )
                                    BladeShape.entries.forEach { shape ->
                                        SmallPillButton(
                                            label = shape.label,
                                            active = params.bladeShape == shape,
                                            onClick = { params = params.copy(bladeShape = shape) }
                                        )
                                    }
                                }
                            }
                        }

                        EditorTab.EFFECTS -> {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    BokehStyle.entries.forEach { style ->
                                        val active = params.bokehStyle == style
                                        Column(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(14.dp))
                                                .background(if (active) GoldAccent.copy(alpha = 0.18f) else Color(0xFF1A1A20))
                                                .border(
                                                    0.8.dp,
                                                    if (active) GoldAccent else Color.White.copy(alpha = 0.08f),
                                                    RoundedCornerShape(14.dp)
                                                )
                                                .clickable { params = params.copy(bokehStyle = style) }
                                                .padding(horizontal = 13.dp, vertical = 9.dp)
                                        ) {
                                            Text(
                                                style.label,
                                                color = if (active) GoldAccent else Color.White,
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                            Text(style.subtitle, color = MutedGrey, fontSize = 10.sp)
                                        }
                                    }
                                }
                                CompactSlider(params.bokehStyle.effectLabel, params.effectAmount, 0f..1f) {
                                    params = params.copy(effectAmount = it)
                                }
                                CompactSlider("FG Blur Depth", params.fgBlurAmount, 0f..1.5f) {
                                    params = params.copy(fgBlurAmount = it)
                                }
                                CompactSlider("Light Threshold", params.lightThreshold, 0.25f..0.92f) {
                                    params = params.copy(lightThreshold = it)
                                }
                                CompactSlider("Cat's Eye Edge", params.catsEye, 0f..1f) {
                                    params = params.copy(catsEye = it)
                                }
                            }
                        }

                        EditorTab.BRUSH -> {
                            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    DepthBrushMode.entries.forEach { m ->
                                        SmallPillButton(m.label, brushMode == m) { brushMode = m }
                                    }
                                    SmallPillButton("3D Tint", brushOverlayEnabled) {
                                        brushOverlayEnabled = !brushOverlayEnabled
                                    }
                                    SmallPillButton("Reset", false) {
                                        baseDepthMap?.let {
                                            activeDepthMap = it.copy(Bitmap.Config.ARGB_8888, true)
                                            brushRevision++
                                        }
                                    }
                                }
                                CompactSlider("Brush Size", brushRadiusNorm, 0.02f..0.22f) {
                                    brushRadiusNorm = it
                                }
                                Text(
                                    "Gold = Sharp Focus • Red = Near FG • Blue = Far BG (Tap photo outside Depth tab to refocus)",
                                    color = MutedGrey,
                                    fontSize = 10.sp
                                )
                            }
                        }

                        EditorTab.ZONE -> {
                            val current = if (editingForeground) params.fgGrade else params.bgGrade
                            fun updateGrade(g: GradeParams) {
                                params = if (editingForeground) params.copy(fgGrade = g) else params.copy(bgGrade = g)
                            }
                            Column {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        SmallPillButton("In-Focus", editingForeground) { editingForeground = true }
                                        SmallPillButton("Out-of-Focus", !editingForeground) { editingForeground = false }
                                    }
                                    SmallPillButton("Reset", false) { updateGrade(GradeParams()) }
                                }
                                Spacer(Modifier.height(4.dp))
                                CompactSlider("Exposure", current.exposure, -1f..1f) { updateGrade(current.copy(exposure = it)) }
                                CompactSlider("Contrast", current.contrast, -0.5f..0.5f) { updateGrade(current.copy(contrast = it)) }
                                CompactSlider("Warmth", current.warmth, -0.5f..0.5f) { updateGrade(current.copy(warmth = it)) }
                                CompactSlider("Saturation", current.saturation, -0.5f..0.5f) { updateGrade(current.copy(saturation = it)) }
                            }
                        }

                        EditorTab.FILM -> {
                            Column {
                                CompactSlider("35mm Film Grain", params.filmGrain, 0f..1f) { params = params.copy(filmGrain = it) }
                                CompactSlider("Optical Vignette", params.vignette, 0f..1f) { params = params.copy(vignette = it) }
                                CompactSlider("Soft Halation", params.halation, 0f..1f) { params = params.copy(halation = it) }
                                CompactSlider("Subject Clarity", params.clarity, 0f..1f) { params = params.copy(clarity = it) }
                            }
                        }

                        EditorTab.ENHANCE -> {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    EnhanceMode.entries.forEach { mode ->
                                        Column(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(14.dp))
                                                .background(Color(0xFF1A1A20))
                                                .border(0.7.dp, GoldAccent.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                                                .clickable {
                                                    val target = fullBitmap ?: return@clickable
                                                    if (preEnhanceBitmap == null) preEnhanceBitmap = target
                                                    scope.launch {
                                                        busyMessage = "${mode.label} chal raha hai..."
                                                        busyProgress = 0.05f
                                                        val improved = enhancerEngine.enhance(
                                                            input = target,
                                                            mode = mode,
                                                            strength = enhanceStrength
                                                        ) { p -> busyProgress = p }
                                                        busyProgress = 0f
                                                        loadBitmapIntoEditor(improved, keepParams = true)
                                                    }
                                                }
                                                .padding(horizontal = 13.dp, vertical = 9.dp)
                                        ) {
                                            Text(mode.label, color = GoldAccent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                            Text(mode.desc, color = MutedGrey, fontSize = 10.sp)
                                        }
                                    }
                                    if (preEnhanceBitmap != null) {
                                        Box(
                                            modifier = Modifier
                                                .align(Alignment.CenterVertically)
                                                .clip(RoundedCornerShape(14.dp))
                                                .background(BurgundyAccent.copy(alpha = 0.55f))
                                                .border(0.7.dp, Color.White.copy(alpha = 0.25f), RoundedCornerShape(14.dp))
                                                .clickable {
                                                    val orig = preEnhanceBitmap ?: return@clickable
                                                    preEnhanceBitmap = null
                                                    loadBitmapIntoEditor(orig, keepParams = true)
                                                }
                                                .padding(horizontal = 13.dp, vertical = 14.dp)
                                        ) {
                                            Text("Undo AI", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                                        }
                                    }
                                }
                                CompactSlider("Restore Strength", enhanceStrength, 0.30f..1f) {
                                    enhanceStrength = it
                                }
                            }
                        }
                    }
                }
            }

            // 4. BOTTOM ICON STRIP
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                EditorTab.entries.forEach { tab ->
                    val isSelected = tab == selectedTab
                    val tint = if (isSelected) GoldAccent else MutedGrey
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .width(54.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { selectedTab = tab }
                            .padding(vertical = 6.dp)
                    ) {
                        if (tab == EditorTab.APERTURE) {
                            DynamicApertureIcon(fStop = params.currentFStop, tint = tint, modifier = Modifier.size(20.dp))
                        } else {
                            val iconRes = when (tab) {
                                EditorTab.PRESETS -> R.drawable.ic_tool_presets
                                EditorTab.EFFECTS -> R.drawable.ic_tool_effects
                                EditorTab.BRUSH -> R.drawable.ic_tool_depth_brush
                                EditorTab.ZONE -> R.drawable.ic_tool_zone
                                EditorTab.FILM -> R.drawable.ic_tool_film
                                EditorTab.ENHANCE -> R.drawable.ic_tool_ai_enhance
                                EditorTab.APERTURE -> R.drawable.ic_tool_effects
                            }
                            Image(
                                painter = painterResource(iconRes),
                                contentDescription = tab.title,
                                colorFilter = ColorFilter.tint(tint),
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Spacer(Modifier.height(3.dp))
                        Text(
                            text = tab.title,
                            color = tint,
                            fontSize = 10.sp,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal
                        )
                    }
                }
            }
        }
    }

    if (showAbout) {
        Dialog(onDismissRequest = { showAbout = false }) {
            AboutScreen(versionName = "3.0.0", onDismiss = { showAbout = false })
        }
    }

    if (showExportDialog) {
        Dialog(onDismissRequest = { showExportDialog = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(22.dp))
                    .background(Color(0xFF141418))
                    .border(0.8.dp, glassBorder, RoundedCornerShape(22.dp))
                    .padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Save Full Resolution Photo", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                Text("Pictures/Refocus mein zero-watermark save hoga", color = MutedGrey, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(14.dp))
                            .background(GoldAccent)
                            .clickable {
                                showExportDialog = false
                                runExport(losslessPng = false)
                            }
                            .padding(vertical = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("HD JPEG (98%)", color = PureBlack, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color(0xFF202028))
                            .border(0.8.dp, GoldAccent.copy(alpha = 0.5f), RoundedCornerShape(14.dp))
                            .clickable {
                                showExportDialog = false
                                runExport(losslessPng = true)
                            }
                            .padding(vertical = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("Lossless PNG", color = GoldAccent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun GlassChip(label: String, active: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (active) GoldAccent else Color.Black.copy(alpha = 0.68f))
            .border(
                0.6.dp,
                if (active) GoldAccent else Color.White.copy(alpha = 0.20f),
                RoundedCornerShape(50)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp)
    ) {
        Text(
            text = label,
            color = if (active) PureBlack else Color.White,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun SmallPillButton(label: String, active: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (active) GoldAccent else Color(0xFF1B1B20))
            .border(
                0.6.dp,
                if (active) GoldAccent else Color.White.copy(alpha = 0.12f),
                RoundedCornerShape(50)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 6.dp)
    ) {
        Text(
            text = label,
            color = if (active) PureBlack else Color.White,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun CompactSlider(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, color = Color(0xFFC8C8D0), fontSize = 11.sp, modifier = Modifier.width(96.dp))
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = GoldAccent,
                activeTrackColor = GoldAccent,
                inactiveTrackColor = Color.White.copy(alpha = 0.14f)
            ),
            modifier = Modifier
                .weight(1f)
                .height(28.dp)
        )
    }
}
