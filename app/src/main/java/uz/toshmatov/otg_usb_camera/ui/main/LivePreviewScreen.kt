package uz.toshmatov.otg_usb_camera.ui.main

import android.content.res.Configuration
import android.view.SurfaceHolder
import android.widget.Toast
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.NetworkWifi
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.pedro.library.view.OpenGlView
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import uz.toshmatov.otg_usb_camera.ui.theme.OtgAccent
import uz.toshmatov.otg_usb_camera.ui.theme.OtgGood
import uz.toshmatov.otg_usb_camera.ui.theme.OtgHairline
import uz.toshmatov.otg_usb_camera.ui.theme.OtgHairline2
import uz.toshmatov.otg_usb_camera.ui.theme.OtgTextDim
import uz.toshmatov.otg_usb_camera.ui.theme.OtgTextMute
import uz.toshmatov.strem_lib.CameraState
import uz.toshmatov.strem_lib.StreamService

@Composable
fun LivePreviewScreen(
    mService: StreamService?,
    viewModel: MainViewModel,
    onOpenSettings: () -> Unit,
    onOpenStreamSettings: () -> Unit,
    onOpenPlayer: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val isStreaming by viewModel.isStreaming.collectAsStateWithLifecycle()
    val cameraState by viewModel.cameraState.collectAsStateWithLifecycle()
    val rtmpUrl by viewModel.rtmpUrl.collectAsStateWithLifecycle()
    val snapshotState by viewModel.snapshotState.collectAsStateWithLifecycle()
    val phoneCameraFacing by viewModel.phoneCameraFacing.collectAsStateWithLifecycle()

    var openGlViewRef by remember { mutableStateOf<OpenGlView?>(null) }

    // ── mService uchun "har doim eng so'nggi qiymatni ko'rsatuvchi" State ──────
    // BUG (real qurilmada tasdiqlangan, Samsung Galaxy A16 logcat: kamera 18:11:31'da
    // ochiladi va 18:12'gacha — Home tugmasi bosilib qaytilgandan keyin ham — hech qachon
    // CAMERA_STATE_CLOSED holatiga qaytmaydi, ya'ni hech qachon qayta ochilmaydi ham;
    // shu bilan birga tizim SurfaceView Surface'ini backgroundda albatta yo'q qiladi:
    // "BufferQueue has been abandoned" xatosi va keyin yangi surfaceCreated chaqiruvi
    // logcat'da aniq ko'rinadi):
    // Pastdagi AndroidView `factory` lambda faqat BIR MARTA chaqiriladi (AndroidView shunday
    // ishlaydi — keyingi recompositionlarda yangi `factory` lambda e'tiborga olinmaydi).
    // Xuddi shunday, quyidagi DisposableEffect(lifecycleOwner) ham faqat BIR MARTA ishga
    // tushadi, chunki uning kaliti (lifecycleOwner) hech qachon o'zgarmaydi. Demak ikkala
    // joydagi ichki closure'lar (SurfaceHolder.Callback va LifecycleEventObserver) `mService`
    // parametrining ANA O'SHA BIRINCHI compositiondagi qiymatini abadiy "muzlatib" ushlab
    // qoladi — agar birinchi composition paytida servis hali ulanmagan bo'lsa (odatiy holat,
    // chunki bind faqat shu ekranga kirilgach LaunchedEffect(Unit){onStartService()} orqali
    // boshlanadi), bu qiymat NULL bo'lib qoladi. Natijada surfaceCreated/surfaceDestroyed va
    // ON_PAUSE/ON_RESUME callback'lari servis allaqachon ulangan bo'lsa ham doim
    // `mService?.xxx()` = no-op bo'lib ishlaydi — kamera va GL preview background'dan
    // qaytganda hech qachon qayta ulanmaydi, natija: qora ekran.
    // rememberUpdatedState — closure qayta yaratilmasa ham, `.value` orqali har doim ENG
    // SO'NGGI mService qiymatini o'qishni ta'minlaydi (standart Compose patterni).
    val currentService = rememberUpdatedState(mService)

    // ── Service ulanishi bilanoq view'ni qayta ulash ─────────────
    // surfaceCreated vaqtida mService null bo'lishi mumkin,
    // shuning uchun service tayyor bo'lganda setView + startPreview qayta chaqiriladi
    LaunchedEffect(mService, openGlViewRef) {
        val service = mService ?: return@LaunchedEffect
        val view = openGlViewRef ?: return@LaunchedEffect
        service.setView(view)
        service.startPreview()
    }

    // ── Timer ────────────────────────────────────────────────────
    var elapsedSeconds by remember { mutableLongStateOf(0L) }
    var timerRunning by remember { mutableStateOf(false) }

    LaunchedEffect(isStreaming) {
        if (isStreaming) {
            timerRunning = true
            elapsedSeconds = 0L
        } else {
            timerRunning = false
            elapsedSeconds = 0L
        }
    }

    LaunchedEffect(timerRunning) {
        while (timerRunning) {
            delay(1000L)
            elapsedSeconds++
        }
    }

    val timerText = remember(elapsedSeconds) {
        val h = elapsedSeconds / 3600
        val m = (elapsedSeconds % 3600) / 60
        val s = elapsedSeconds % 60
        "%02d:%02d:%02d".format(h, m, s)
    }

    // ── Stream button animation ──────────────────────────────────
    // Har doim QIZIL. IDLE = katta doira, LIVE = kichik to'rtburchak (stop)
    val streamInteraction = remember { MutableInteractionSource() }
    val isPressed by streamInteraction.collectIsPressedAsState()

    // Bosganda kichrayish
    val buttonScale by animateFloatAsState(
        targetValue = if (isPressed) 0.87f else 1f,
        animationSpec = tween(100),
        label = "buttonScale"
    )
    // Streaming holatida ichki shape o'zgaradi
    val innerSize by animateDpAsState(
        targetValue = if (isStreaming) 30.dp else 54.dp,
        animationSpec = tween(250),
        label = "innerSize"
    )
    val innerCorner by animateDpAsState(
        targetValue = if (isStreaming) 7.dp else 27.dp,
        animationSpec = tween(250),
        label = "innerCorner"
    )
    // Rang HAR DOIM qizil
    val innerColor = OtgAccent

    // Kamera aspect ratio — har ikkala holat ham HAQIQIY kamera/kodlangan o'lchamdan olinadi
    // (avval Phone uchun 16:9 hardcode qilingan edi — bu StreamSettings'da tanlangan
    // videoWidth/videoHeight (masalan 640x480 = 4:3) bilan mos kelmasa, tasvir siqilib/
    // cho'zilib ko'rinardi — "tabbak" effekt). phoneCameraFacing ham remember kaliti sifatida
    // qo'shilgan: front/back almashtirilganda StreamService.phoneCameraVideoWidth/Height
    // qiymati o'zgarmasa ham (bir xil StreamConfig ishlatiladi), bu safety-net sifatida aspect
    // qayta hisoblanishini kafolatlaydi — agar kelajakda kutubxona ikki kamera uchun boshqacha
    // haqiqiy o'lcham qaytarsa, UI shu zahoti moslashadi.
    // Configuration.orientation — required for the Phone-camera invert check below (see comment
    // there). Read via remember key so cameraAspect recomputes on rotation, matching the other
    // remember keys already used for the same purpose.
    val configurationOrientation = LocalConfiguration.current.orientation
    val cameraAspect = remember(cameraState, mService, phoneCameraFacing, configurationOrientation) {
        when (cameraState) {
            CameraState.USB -> {
                val w = mService?.cameraWidth ?: 1280
                val h = mService?.cameraHeight ?: 960
                if (h != 0) w.toFloat() / h.toFloat() else 4f / 3f
            }
            CameraState.Phone -> {
                // StreamService.currentCameraRotation() passes the device's real display
                // rotation (90/270 when the phone is held upright) into
                // Camera2Base.prepareVideo(), which makes VideoEncoder.prepareVideoEncoder()
                // swap the MediaCodec's actual encoding buffer to portrait internally. BUT
                // Camera2Base.getStreamWidth()/getStreamHeight() (exposed here as
                // phoneCameraVideoWidth/Height) always report the PRE-rotation encoder-config
                // values (e.g. still 1280x720 landscape-shaped) regardless of that swap — so
                // when the device is held in portrait or the encoder config is landscape-shaped,
                // invert width/height here to match what the GL surface actually renders.
                // Otherwise the portrait frame gets forced into a landscape-shaped Compose box
                // and stretches — the same visual bug this rotation fix addresses upstream.
                val encW = mService?.phoneCameraVideoWidth ?: 1280
                val encH = mService?.phoneCameraVideoHeight ?: 720
                if (encH != 0) {
                    val isPortraitDevice =
                        configurationOrientation == Configuration.ORIENTATION_PORTRAIT
                    val landscapeShapedConfig = encW > encH
                    if (isPortraitDevice && landscapeShapedConfig) {
                        encH.toFloat() / encW.toFloat()
                    } else {
                        encW.toFloat() / encH.toFloat()
                    }
                } else {
                    9f / 16f
                }
            }
            CameraState.Disconnected -> 16f / 9f
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        // ── Camera feed — crop bo'lmay, aspect ratio saqlanib ko'rsatiladi ──
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            AndroidView(
                factory = { ctx ->
                    OpenGlView(ctx).apply {
                        openGlViewRef = this
                        holder.addCallback(object : SurfaceHolder.Callback {
                            override fun surfaceCreated(h: SurfaceHolder) {
                                lifecycleOwner.lifecycleScope.launch {
                                    currentService.value?.setView(this@apply)
                                    currentService.value?.startPreview()
                                }
                            }
                            override fun surfaceDestroyed(h: SurfaceHolder) {
                                lifecycleOwner.lifecycleScope.launch { currentService.value?.clearView() }
                            }
                            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) {}
                        })
                    }
                },
                modifier = Modifier
                    .fillMaxSize()
                    .aspectRatio(cameraAspect, matchHeightConstraintsFirst = false)
            )
        }

        // ── Gradients ────────────────────────────────────────────
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(220.dp)
                .background(Brush.verticalGradient(listOf(Color(0xAA000000), Color.Transparent)))
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(320.dp)
                .align(Alignment.BottomCenter)
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xCC000000))))
        )

        // ── TOP overlay ──────────────────────────────────────────
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.statusBars)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Status pill — LIVE = yashil, IDLE = shaffof
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(99.dp))
                    .background(
                        if (isStreaming) OtgAccent else Color(0x8C000000)
                    )
                    .border(
                        1.dp,
                        if (isStreaming) Color.Transparent else OtgHairline2,
                        RoundedCornerShape(99.dp)
                    )
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(
                            when {
                                isStreaming -> Color.White
                                cameraState != CameraState.Disconnected -> OtgGood
                                else -> OtgTextMute
                            }
                        )
                )
                Text(
                    text = when {
                        isStreaming -> "ON AIR"
                        cameraState != CameraState.Disconnected -> "READY"
                        else -> "OFFLINE"
                    },
                    color = Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.2.sp
                )
                // Timer — faqat streaming holatda
                if (isStreaming) {
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .height(11.dp)
                            .background(Color.White.copy(alpha = 0.4f))
                    )
                    Text(
                        timerText,
                        color = Color.White.copy(alpha = 0.9f),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            Spacer(modifier = Modifier.weight(1f))

            // Front/back kamera almashtirish — faqat telefon kamerasi ishlatilayotganda
            if (cameraState == CameraState.Phone) {
                IconButton(
                    onClick = { viewModel.switchPhoneCamera() },
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(Color(0x8C000000))
                ) {
                    Icon(
                        Icons.Default.Cameraswitch,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(18.dp)
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
            }

            // Settings
            IconButton(
                onClick = onOpenSettings,
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(Color(0x8C000000))
            ) {
                Icon(Icons.Default.Settings, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
            }
        }

        // ── BOTTOM controls ──────────────────────────────────────
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(horizontal = 16.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // RTMP URL bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0x8C000000))
                    .border(1.dp, OtgHairline, RoundedCornerShape(12.dp))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(Icons.Default.NetworkWifi, contentDescription = null, tint = OtgTextDim, modifier = Modifier.size(16.dp))
                Text(
                    text = rtmpUrl.ifBlank { "rtmp://server/live/stream" },
                    color = if (rtmpUrl.isBlank()) OtgTextMute else OtgTextDim,
                    fontSize = 12.sp,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                IconButton(onClick = onOpenStreamSettings, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Default.Edit, contentDescription = null, tint = OtgTextDim, modifier = Modifier.size(16.dp))
                }
            }

            // Main controls row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // RTSP Player button
                IconButton(
                    onClick = onOpenPlayer,
                    modifier = Modifier
                        .size(50.dp)
                        .clip(CircleShape)
                        .background(Color(0x80000000))
                        .border(1.dp, OtgHairline2, CircleShape)
                ) {
                    Icon(Icons.Default.Cast, contentDescription = null, tint = Color.White)
                }

                // ── PRIMARY stream button ────────────────────────
                // Tashqi: oq doira (clip YO'Q → ichki shape ishlaydi)
                // Idle  → katta QIZIL doira  ●
                // Live  → kichik QIZIL square ■ (stop belgisi)
                // Press → kichrayadi (scale animatsiya)
                Box(
                    modifier = Modifier
                        .size(78.dp)
                        .graphicsLayer {
                            scaleX = buttonScale
                            scaleY = buttonScale
                        }
                        .border(3.5.dp, Color.White.copy(alpha = 0.88f), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(innerSize)
                            .clip(RoundedCornerShape(innerCorner))
                            .background(innerColor)
                            // Root cause (confirmed via real-device logcat, Samsung Galaxy A16):
                            // a single accidental/incidental touch (screen kept on + unlocked the
                            // whole time streaming — see MainActivity's FLAG_KEEP_SCREEN_ON) landed
                            // on this button while ON AIR and instantly force-stopped a live
                            // broadcast via a plain tap, with zero confirmation. The user perceived
                            // this as the stream "closing/opening by itself" even though the app
                            // was behaving exactly as coded — the code had no bug, the single-tap
                            // STOP affordance itself was the hazard. Starting a stream from idle is
                            // low-risk (nothing bad happens if it fires accidentally), so only the
                            // destructive STOP action is hardened here: it now requires a deliberate
                            // long-press. A plain tap while live is a no-op with a hint instead.
                            .combinedClickable(
                                interactionSource = streamInteraction,
                                indication = null,
                                onLongClick = {
                                    if (isStreaming) {
                                        viewModel.onStreamControlButtonClick(rtmpUrl)
                                    }
                                }
                            ) {
                                if (isStreaming) {
                                    // Plain tap while live no longer stops the stream — see comment
                                    // above. Nudge the user toward the long-press instead of doing
                                    // nothing silently.
                                    Toast.makeText(
                                        context,
                                        "TO'XTATISH UCHUN BOSIB TURING",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                } else if (rtmpUrl.isNotBlank()) {
                                    viewModel.onStreamControlButtonClick(rtmpUrl)
                                } else {
                                    // Oldin bu yerda hech qanday feedback yo'q edi — tugma
                                    // bosilganda mutlaqo "hech narsa bo'lmagandek" tuyulardi
                                    // (hint matni juda kichik/xira, bosishga reaktsiya emas).
                                    // Endi aniq xabar chiqadi va foydalanuvchi to'g'ridan-to'g'ri
                                    // RTMP sozlamalariga yo'naltiriladi.
                                    Toast.makeText(
                                        context,
                                        "RTMP URL manzilini kiriting",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                    onOpenStreamSettings()
                                }
                            }
                    )
                }

                // Camera snapshot
                IconButton(
                    onClick = {
                        if (snapshotState == SnapshotState.Idle) {
                            viewModel.takeSnapshot(context)
                        }
                    },
                    modifier = Modifier
                        .size(50.dp)
                        .clip(CircleShape)
                        .background(
                            when (snapshotState) {
                                SnapshotState.Success -> OtgGood.copy(alpha = 0.25f)
                                SnapshotState.Error   -> OtgAccent.copy(alpha = 0.25f)
                                else                  -> Color(0x80000000)
                            }
                        )
                        .border(
                            1.dp,
                            when (snapshotState) {
                                SnapshotState.Success -> OtgGood
                                SnapshotState.Error   -> OtgAccent
                                else                  -> OtgHairline2
                            },
                            CircleShape
                        )
                ) {
                    Icon(
                        Icons.Default.CameraAlt,
                        contentDescription = null,
                        tint = when (snapshotState) {
                            SnapshotState.Success -> OtgGood
                            SnapshotState.Error   -> OtgAccent
                            SnapshotState.Saving  -> Color.White.copy(alpha = 0.4f)
                            else                  -> Color.White
                        }
                    )
                }
            }

            // Hint
            Text(
                text = when {
                    // Hold-to-stop (see the stream button's combinedClickable above) — guards
                    // against an accidental/incidental single tap silently killing a live
                    // broadcast while the screen is kept on and unlocked during streaming.
                    isStreaming -> "TO'XTATISH UCHUN BOSIB TURING"
                    rtmpUrl.isBlank() -> "RTMP URL KIRITING"
                    else -> "LIVE UCHUN BOSING"
                },
                color = Color.White.copy(alpha = 0.55f),
                fontSize = 10.sp,
                letterSpacing = 1.5.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.fillMaxWidth(),
                textAlign = TextAlign.Center
            )
        }
    }

    // Lifecycle observer
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    lifecycleOwner.lifecycleScope.launch {
                        openGlViewRef?.let { view ->
                            currentService.value?.setView(view)
                            currentService.value?.startPreview()
                        }
                    }
                }
                Lifecycle.Event.ON_PAUSE -> {
                    // Streaming davom etayotgan bo'lsa preview to'xtatilmaydi —
                    // background'da ham stream uzilmasin
                    lifecycleOwner.lifecycleScope.launch {
                        if (currentService.value?.isStreaming != true) {
                            currentService.value?.stopPreview()
                        }
                    }
                }
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
}
