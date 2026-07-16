package uz.toshmatov.strem_lib

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.hardware.usb.UsbDevice
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.PixelCopy
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import com.pedro.common.ConnectChecker
import com.pedro.encoder.input.video.CameraHelper
import com.pedro.library.rtmp.RtmpCamera2
import com.pedro.library.view.OpenGlView
import com.serenegiant.usb.USBMonitor
import com.serenegiant.usb.UVCCamera
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

enum class CameraState {
    Disconnected, USB, Phone
}

class StreamService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var rtmpUSB: RtmpUSB? = null
    private var uvcCamera: UVCCamera? = null
    private var usbMonitor: USBMonitor? = null
    private var endpoint: String? = null
    private var isServiceDestroying = false

    // OpenGlView stored as instance field — avoids Context leak from static companion object
    private var openGlView: OpenGlView? = null

    // Phone camera streaming via RtmpCamera2
    private var rtmpCamera2: RtmpCamera2? = null
    private var isUsingPhoneCamera = false

    // true once prepareVideo()/prepareAudio() succeeded for the current rtmpCamera2 instance.
    // Camera2Base.prepareVideo() only calls its internal stopPreview() when the requested
    // width/height/fps/rotation differ from what's already running — so as long as we only
    // call prepareVideo() once (before startPreview) and reuse it, starting/stopping the
    // RTMP stream never touches the camera or the GL thread a second time.
    private var phoneCameraPrepared = false
    private var preparedConfig: StreamConfig? = null

    // Restart-loop guard for phone-camera preview errors — see handlePhoneCameraPreviewFailure().
    private var phoneCameraRestartAttempts = 0
    private var lastPhoneCameraRestartAtMs = 0L

    // True when the phone-camera RTMP stream was actively LIVE at the moment the OpenGlView's
    // surface was lost (see clearView()). Camera2Base has no replaceView() for the phone camera
    // (unlike RtmpUSB), so losing the surface — e.g. the screen turning off/locking while
    // streaming, which is the normal way a handheld/mounted phone behaves after a few seconds
    // without a touch — forces a full teardown via cleanupPhoneCamera() to avoid a GL crash.
    // Previously, when the surface came back (screen on again), only startPreview() re-ran —
    // the RTMP publish itself was silently NOT resumed, so the user saw the live preview
    // "come back" a while later while actually no longer being on air, with no obvious
    // indication anything had stopped. startPhoneCameraPreview() consults this flag to also
    // resume the actual stream (not just the local preview) once the surface returns.
    private var resumePhoneStreamOnSurfaceReturn = false

    var cameraWidth = 1280
    var cameraHeight = 960

    private var lastConfig: StreamConfig = StreamConfig()

    // Public read access to the phone-camera's actual prepared resolution, used by the UI to
    // compute the correct aspect ratio for CameraState.Phone (previously hardcoded to 16:9,
    // which didn't match the resolution actually configured via StreamSettings, causing a
    // stretched/squeezed "tabbak" preview whenever the user picked e.g. a 4:3 resolution).
    // Camera2Base.getStreamWidth()/getStreamHeight() report the VideoEncoder's actual
    // configured size — more reliable than lastConfig alone since it reflects what the
    // library actually prepared, not just what was requested. Falls back to lastConfig (the
    // requested StreamSettings resolution) before the encoder has been prepared yet (e.g. the
    // very first composition before startPreview() runs).
    val phoneCameraVideoWidth: Int
        get() = rtmpCamera2
            ?.let { cam -> runCatching { cam.streamWidth }.getOrNull()?.takeIf { it > 0 } }
            ?: lastConfig.videoWidth

    val phoneCameraVideoHeight: Int
        get() = rtmpCamera2
            ?.let { cam -> runCatching { cam.streamHeight }.getOrNull()?.takeIf { it > 0 } }
            ?: lastConfig.videoHeight

    private val _isStreamingFlow = MutableStateFlow(false)
    val isStreamingFlow = _isStreamingFlow.asStateFlow()

    private val _cameraStateFlow = MutableStateFlow<CameraState>(CameraState.Disconnected)
    val cameraStateFlow = _cameraStateFlow.asStateFlow()

    // 0 = FRONT, 1 = BACK — reflects the ACTUAL live phone camera facing (post fallback/switch),
    // not just the requested preference.
    private val _phoneCameraFacingFlow = MutableStateFlow(1)
    val phoneCameraFacingFlow = _phoneCameraFacingFlow.asStateFlow()

    val isStreaming: Boolean
        get() {
            return if (isUsingPhoneCamera) {
                rtmpCamera2?.isStreaming == true && !isServiceDestroying
            } else {
                rtmpUSB?.isStreaming == true && !isServiceDestroying
            }
        }

    private val notificationManager: NotificationManager by lazy {
        getSystemService(NOTIFICATION_SERVICE) as NotificationManager
    }

    private val binder = LocalBinder()

    inner class LocalBinder : Binder() {
        fun getService(): StreamService = this@StreamService
        fun streamingFlow() = isStreamingFlow
        fun cameraStateFlow() = cameraStateFlow
        fun phoneCameraFacingFlow() = phoneCameraFacingFlow
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForegroundServiceNotification()
        initializeUSBMonitor()

        val savedEndpoint = getSharedPreferences("stream_prefs", MODE_PRIVATE)
            .getString("endpoint", null)
        if (savedEndpoint != null) {
            endpoint = savedEndpoint
            serviceScope.launch {
                delay(1000.milliseconds)
                startStreamRtp(savedEndpoint, lastConfig)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val url = intent?.getStringExtra("endpoint")
        if (url != null) {
            endpoint = url
            getSharedPreferences("stream_prefs", MODE_PRIVATE).edit {
                putString("endpoint", url)
            }

            serviceScope.launch {
                delay(500.milliseconds)
                startStreamRtp(url, lastConfig)
            }
        }

        return START_STICKY
    }

    // Intentionally empty: app swiped from Recent Apps must NOT stop monitoring —
    // streaming continues in background, so stopSelf()/cleanup is deliberately not called here.
    override fun onTaskRemoved(rootIntent: Intent?) {}

    override fun onDestroy() {
        isServiceDestroying = true
        cleanupResources()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "RTP Stream",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "RTP Streaming Service"
            setShowBadge(true)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun startForegroundServiceNotification() {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_video_replay)
            .setContentTitle("RTP Stream")
            .setContentText("Streaming service running…")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(contentPendingIntent())

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            builder.setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        }

        val notification = builder.build()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFY_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIFY_ID, notification)
            }
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed: ${e.message}")
            stopSelf()
        }
    }

    private fun showNotification(text: String) {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_video_replay)
            .setContentTitle("RTP Stream")
            .setContentText(text)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(contentPendingIntent())
            .build()
        notificationManager.notify(NOTIFY_ID, notification)
    }

    // Tapping the notification opens the host app's launcher activity.
    // strem_lib can't reference uz.toshmatov.otg_usb_camera.ui.MainActivity directly
    // (it lives in the app module), so resolve the launch intent via the package manager.
    private fun contentPendingIntent(): PendingIntent? {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
            ?.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP) }
            ?: return null

        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)

        return PendingIntent.getActivity(this, NOTIFY_ID, launchIntent, flags)
    }

    private fun initializeUSBMonitor() {
        if (usbMonitor == null) {
            usbMonitor = USBMonitor(this, onDeviceConnectListener).apply { register() }
        }
    }

    private val onDeviceConnectListener = object : USBMonitor.OnDeviceConnectListener {
        override fun onConnect(
            device: UsbDevice?,
            ctrlBlock: USBMonitor.UsbControlBlock?,
            createNew: Boolean
        ) {
            if (isServiceDestroying) return
            Log.d(TAG, "USB onConnect")
            cleanupCamera()

            val camera = UVCCamera()
            try {
                camera.open(ctrlBlock)
                val sizes = runCatching { camera.supportedSizeList }.getOrNull()
                val maxSize = sizes?.maxByOrNull { it.width * it.height }
                cameraWidth = maxSize?.width ?: 1280
                cameraHeight = maxSize?.height ?: 960

                runCatching {
                    camera.setPreviewSize(cameraWidth, cameraHeight, UVCCamera.FRAME_FORMAT_MJPEG)
                }.onFailure {
                    camera.setPreviewSize(cameraWidth, cameraHeight, UVCCamera.DEFAULT_PREVIEW_MODE)
                }

                uvcCamera = camera
                serviceScope.launch { _cameraStateFlow.emit(CameraState.USB) }

                // Coroutine bilan ishlash
                serviceScope.launch {
                    delay(300.milliseconds)
                    prepareRtmpUSB()
                    runCatching { rtmpUSB?.startPreview(camera, cameraWidth, cameraHeight) }
                    endpoint?.let { url ->
                        delay(350.milliseconds)
                        startStreamRtp(url, lastConfig)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Camera connect error: ${e.message}")
                camera.destroy()
            }
        }

        override fun onDisconnect(device: UsbDevice?, ctrlBlock: USBMonitor.UsbControlBlock?) {
            Log.w(TAG, "USB onDisconnect")
            stopStream(false)
            cleanupCamera()
            serviceScope.launch {
                _isStreamingFlow.emit(false)
                _cameraStateFlow.emit(CameraState.Phone)
                delay(300.milliseconds)
                startPreview() // phone camera preview'ga qaytish
            }
        }

        override fun onAttach(device: UsbDevice?) {
            Log.d(TAG, "USB onAttach -> requestPermission")
            usbMonitor?.requestPermission(device)
        }

        override fun onCancel(device: UsbDevice?) {
            Log.d(TAG, "USB permission cancelled")
        }

        override fun onDettach(device: UsbDevice?) {
            Log.w(TAG, "USB onDettach")
            stopStream(false)
            cleanupCamera()
            serviceScope.launch {
                _isStreamingFlow.emit(false)
                _cameraStateFlow.emit(CameraState.Phone)
                delay(300.milliseconds)
                startPreview() // phone camera preview'ga qaytish
            }
        }
    }

    private fun cleanupCamera() {
        uvcCamera?.apply {
            runCatching { stopPreview() }
            runCatching { close() }
            runCatching { destroy() }
        }
        uvcCamera = null
    }

    private fun prepareRtmpUSB() {
        stopStream()
        stopPreview()
        // Phone camera renderer ni to'xtatish — ikki renderer bir OpenGlView'da bo'lmasin
        cleanupPhoneCamera()
        rtmpUSB = if (openGlView == null) {
            RtmpUSB(this, connectCheckerRtmp)
        } else {
            RtmpUSB(openGlView!!, connectCheckerRtmp)
        }
    }

    // Camera2Base.prepareVideo(w, h, fps, bitrate, iFrameInterval, rotation)'s LAST int param
    // is the sensor rotation used by VideoEncoder.prepareVideoEncoder() to decide whether the
    // underlying MediaCodec's actual encoding format needs width/height swapped (rotation ==
    // 90 || 270 -> swapped). It must reflect the device's real display rotation, never a
    // hardcoded constant, otherwise the MediaCodec is configured with a landscape-shaped
    // buffer while the GL layer renders/reports a portrait-shaped one (via startPreview()'s
    // own — correct — CameraHelper.getCameraOrientation() call), producing a width/height
    // mismatch that shows up as a horizontally-stretched preview/stream.
    // Prefer the OpenGlView's own context (same context Camera2Base itself uses internally,
    // via view.getContext()) over the bare Service context, since it is reliably attached to
    // a window/display for CameraHelper.getCameraOrientation()'s rotation lookup.
    private fun currentCameraRotation(): Int =
        CameraHelper.getCameraOrientation(openGlView?.context ?: this)

    private fun cleanupPhoneCamera() {
        val cam2 = rtmpCamera2 ?: run {
            isUsingPhoneCamera = false
            phoneCameraPrepared = false
            preparedConfig = null
            return
        }
        rtmpCamera2 = null
        isUsingPhoneCamera = false
        phoneCameraPrepared = false
        preparedConfig = null
        // stopPreview first — GL thread stops.
        // Sleep 100 ms — GL thread fully exits before Camera2 session closes.
        // Reverse order (stopStream → stopPreview) would close the Camera2 session while
        // GL thread still calls updateTexImage() → EGL_BAD_ACCESS → native abort.
        runCatching { if (cam2.isOnPreview) cam2.stopPreview() }
        try { Thread.sleep(100) } catch (_: InterruptedException) {}
        runCatching { if (cam2.isStreaming) cam2.stopStream() }
    }

    fun startStreamRtp(endpoint: String, config: StreamConfig = StreamConfig()): Boolean {
        if (isServiceDestroying) return false
        this.endpoint = endpoint
        lastConfig = config

        return if (uvcCamera != null) {
            startUSBStream(endpoint, config)
        } else {
            startPhoneCameraStream(endpoint, config)
        }
    }

    private fun startUSBStream(endpoint: String, config: StreamConfig): Boolean {
        if (uvcCamera == null) {
            Log.e(TAG, "Camera not ready for streaming")
            return false
        }

        return try {
            prepareRtmpUSB()
            rtmpUSB?.let { r ->
                val ok = r.prepareVideo(
                    cameraWidth, cameraHeight,
                    config.fps,
                    config.videoBitrateKbps * 1000,
                    0, uvcCamera
                ) && r.prepareAudio(
                    config.audioBitrateKbps * 1000,
                    44_100, true, false, false
                )
                if (ok) {
                    r.startStream(uvcCamera, endpoint)
                    isUsingPhoneCamera = false
                    serviceScope.launch { _isStreamingFlow.emit(true) }
                    showNotification("USB Camera Streaming")
                    true
                } else {
                    // Bu tarmoq avval hech qanday log yozmasdi — prepareVideo()/prepareAudio()
                    // xatosiz (istisnosiz) false qaytarsa, chaqiruvchi tomonda ("hech narsa
                    // bo'lmaydi, xato ham chiqmaydi") aniq shu holat yuz bergan bo'lishi mumkin.
                    // startPhoneCameraStreamFullRebuild() bilan bir xil darajada logga yozamiz.
                    Log.e(TAG, "USB stream prepare failed: prepareVideo/prepareAudio returned false")
                    false
                }
            } ?: false
        } catch (e: Exception) {
            Log.e(TAG, "Error starting USB stream: ${e.message}", e)
            serviceScope.launch { _isStreamingFlow.emit(false) }
            false
        }
    }

    // Only the fields that matter to Camera2Base.prepareVideo()'s internal "did the config
    // change" check. preferredFacing is intentionally excluded — flipping camera is handled
    // live via switchCamera() and never requires re-preparing the encoder.
    private fun encoderConfigMatches(a: StreamConfig, b: StreamConfig): Boolean =
        a.videoWidth == b.videoWidth && a.videoHeight == b.videoHeight &&
            a.fps == b.fps && a.videoBitrateKbps == b.videoBitrateKbps &&
            a.audioBitrateKbps == b.audioBitrateKbps

    private fun startPhoneCameraStream(endpoint: String, config: StreamConfig): Boolean {
        val camera2 = rtmpCamera2
        return try {
            if (camera2 != null && camera2.isOnPreview && phoneCameraPrepared &&
                preparedConfig?.let { encoderConfigMatches(it, config) } == true
            ) {
                // Fast path: preview (camera + GL thread) is already running from
                // startPreview() AND was prepared with this exact encoder config, so no
                // prepareVideo()/prepareAudio() call is needed here at all. This is the
                // ONLY safe way to "reuse" a running preview: Camera2Base.prepareVideo()
                // (decompiled rtplibrary-2.2.4 bytecode, Camera2Base.class) internally
                // calls its OWN stopPreview() whenever the requested width/height/fps/
                // rotation differ from what's already running — with NO synchronization
                // delay before returning, unlike every other stopPreview() call in this
                // file (see cleanupPhoneCamera()/startPhoneCameraStreamFullRebuild(),
                // which always insert Thread.sleep(100-150ms) before touching the camera
                // session again specifically to avoid the GL thread still calling
                // updateTexImage() on a just-closed surface -> EGL_BAD_ACCESS -> native
                // abort). Calling prepareVideo() here with a mismatched config used to
                // silently trigger that same unguarded internal stopPreview() right
                // before startStream() — i.e. exactly the race this file otherwise goes
                // out of its way to prevent. If the config doesn't match, fall through to
                // the guarded full-rebuild path below instead of re-preparing in place.
                camera2.startStream(endpoint)
                isUsingPhoneCamera = true
                showNotification("Phone Camera Streaming")
                Log.d(TAG, "Phone camera stream started (reusing live preview, no camera restart)")
                true
            } else {
                startPhoneCameraStreamFullRebuild(endpoint, config)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error starting phone camera stream: ${e.message}", e)
            rtmpCamera2 = null
            phoneCameraPrepared = false
            preparedConfig = null
            isUsingPhoneCamera = false
            serviceScope.launch { _isStreamingFlow.emit(false) }
            false
        }
    }

    /**
     * Fallback for when there is no live preview to reuse (e.g. preview was never started,
     * the view wasn't ready yet, or a previous instance is in an unknown state).
     * Always tears down any existing instance before creating a new one — reusing an old
     * instance means prepareVideo() could call stopPreview() internally, which would race
     * with a still-running GL thread → EGL_BAD_ACCESS → native abort. A brand-new instance
     * always has onPreview == false, so prepareVideo() never triggers that internal
     * stopPreview() path.
     */
    private fun startPhoneCameraStreamFullRebuild(endpoint: String, config: StreamConfig): Boolean {
        Log.d(TAG, "Starting phone camera stream (full rebuild) to $endpoint")

        val view = openGlView ?: run {
            Log.e(TAG, "Cannot start phone camera stream: OpenGlView not attached")
            return false
        }

        val oldCam = rtmpCamera2
        if (oldCam != null) {
            rtmpCamera2 = null
            phoneCameraPrepared = false
            preparedConfig = null
            isUsingPhoneCamera = false
            runCatching { if (oldCam.isOnPreview) oldCam.stopPreview() }
            Thread.sleep(150) // wait for GL thread to fully stop (called on IO thread)
            runCatching { if (oldCam.isStreaming) oldCam.stopStream() }
            Thread.sleep(50)
        }

        // Fresh instance — no lingering GL thread from a previous session
        val camera2 = RtmpCamera2(view, phoneCameraConnectChecker).also {
            rtmpCamera2 = it
        }

        val videoReady = camera2.prepareVideo(
            config.videoWidth,
            config.videoHeight,
            config.fps,
            config.videoBitrateKbps * 1000,
            2,
            currentCameraRotation()
        )
        val audioReady = camera2.prepareAudio(
            config.audioBitrateKbps * 1000,
            44_100,
            true,
            false,
            false
        )

        if (!videoReady || !audioReady) {
            Log.e(TAG, "RtmpCamera2 prepare failed: video=$videoReady audio=$audioReady")
            rtmpCamera2 = null
            return false
        }
        phoneCameraPrepared = true
        preparedConfig = config

        // config.preferredFacing: 0=FRONT, 1=BACK
        val primary = if (config.preferredFacing == 0) CameraHelper.Facing.FRONT else CameraHelper.Facing.BACK
        val fallback = if (primary == CameraHelper.Facing.FRONT)
            CameraHelper.Facing.BACK else CameraHelper.Facing.FRONT

        try {
            camera2.startPreview(primary)
        } catch (e: Exception) {
            Log.w(TAG, "$primary camera failed, trying $fallback: ${e.message}")
            try {
                camera2.startPreview(fallback)
            } catch (e2: Exception) {
                Log.e(TAG, "Both cameras failed: ${e2.message}")
                rtmpCamera2 = null
                phoneCameraPrepared = false
                preparedConfig = null
                return false
            }
        }

        camera2.startStream(endpoint)
        isUsingPhoneCamera = true
        showNotification("Phone Camera Streaming")
        Log.d(TAG, "Phone camera stream started (full rebuild)")
        resetPhoneCameraRestartGuard()
        serviceScope.launch { _phoneCameraFacingFlow.emit(if (camera2.cameraFacing == CameraHelper.Facing.FRONT) 0 else 1) }
        return true
    }

    /**
     * Front/back kamera almashtirish — faqat telefon kamerasi ishlatilayotganda chaqiriladi.
     * Camera2Base.switchCamera() kutubxonaning birinchi darajali qo'llab-quvvatlanadigan
     * operatsiyasi — preview yoki stream paytida xavfsiz, GL thread qayta yaratilmaydi.
     */
    fun switchPhoneCamera() {
        if (uvcCamera != null) return // USB rejimida kerak emas
        val camera2 = rtmpCamera2 ?: return
        try {
            camera2.switchCamera()
            val newFacing = if (camera2.cameraFacing == CameraHelper.Facing.FRONT) 0 else 1
            lastConfig = lastConfig.copy(preferredFacing = newFacing)
            resetPhoneCameraRestartGuard()
            serviceScope.launch { _phoneCameraFacingFlow.emit(newFacing) }
        } catch (e: Exception) {
            Log.e(TAG, "switchCamera failed: ${e.message}")
        }
    }

    private val phoneCameraConnectChecker = object : ConnectChecker {
        override fun onConnectionSuccess() {
            showNotification("Phone camera connected")
            resetPhoneCameraRestartGuard()
            serviceScope.launch { _isStreamingFlow.emit(true) }
        }

        // NOTE on the three handlers below: they used to just null out `rtmpCamera2` without
        // ever calling stopPreview() on the old instance — orphaning its camera + GL thread
        // (still alive, still rendering) while the service believed no phone camera existed.
        // That was tolerable when preview was never shown before a stream started (nothing
        // was watching the orphaned surface), but now that startPreview() opens a persistent,
        // always-visible preview, an orphaned GL thread here would collide with the next
        // startPreview() call creating a second one on the same OpenGlView →
        // EGL_BAD_ACCESS. cleanupPhoneCamera() performs the same guarded
        // stopPreview()+sleep+stopStream() teardown used everywhere else in this file, then
        // we restore a plain (stream-less) preview so the user isn't left on a black screen
        // after a failed/dropped connection.
        //
        // IMPORTANT: this checker instance is passed into RtmpCamera2's constructor
        // (see startPhoneCameraPreview()/startPhoneCameraStreamFullRebuild()), so these
        // callbacks can in principle fire even while only a plain preview is running (no RTMP
        // stream active yet), not just during an active stream. If the underlying cause is
        // persistent (camera permanently busy, hardware fault, etc.), calling startPreview()
        // again unconditionally after every callback would open/close the camera + GL thread
        // forever — visible to the user as constant flicker/auto-restart. All three delegate
        // to handlePhoneCameraPreviewFailure(), which caps consecutive retries.
        override fun onConnectionFailed(reason: String) {
            Log.e(TAG, "Phone camera connection failed: $reason")
            showNotification("Phone camera failed: $reason")
            handlePhoneCameraPreviewFailure(reason)
        }

        override fun onConnectionStarted(url: String) = showNotification("Phone camera connecting...")
        override fun onNewBitrate(bitrate: Long) {}

        override fun onDisconnect() {
            showNotification("Phone camera disconnected")
            handlePhoneCameraPreviewFailure("disconnect")
        }

        override fun onAuthError() {
            showNotification("Phone camera auth error")
            handlePhoneCameraPreviewFailure("auth error")
        }

        override fun onAuthSuccess() = showNotification("Phone camera auth success")
    }

    /**
     * Guards against an infinite restart loop when the phone-camera preview/stream keeps
     * failing. Tears down the (possibly half-broken) RtmpCamera2 instance via
     * cleanupPhoneCamera() — same guarded stopPreview()+sleep+stopStream() teardown used
     * everywhere else in this file — then either schedules a fresh startPreview() or, if
     * failures keep repeating in a short window, gives up and surfaces
     * CameraState.Disconnected so the UI shows a clear state instead of a silently
     * flickering camera.
     *
     * Rolling window: if the previous failure was more than PHONE_PREVIEW_RESTART_WINDOW_MS
     * ago, this is treated as a fresh incident (counter resets to 1) rather than a continuation
     * of an old one — e.g. the user unplugged/replugged USB hours apart shouldn't inherit an
     * old failure count.
     */
    private fun handlePhoneCameraPreviewFailure(reason: String) {
        cleanupPhoneCamera()

        val now = System.currentTimeMillis()
        if (now - lastPhoneCameraRestartAtMs > PHONE_PREVIEW_RESTART_WINDOW_MS) {
            phoneCameraRestartAttempts = 0
        }
        lastPhoneCameraRestartAtMs = now
        phoneCameraRestartAttempts++

        serviceScope.launch {
            _isStreamingFlow.emit(false)
            if (phoneCameraRestartAttempts > MAX_PHONE_PREVIEW_RESTART_ATTEMPTS) {
                Log.e(
                    TAG,
                    "Phone camera preview failed $phoneCameraRestartAttempts times in a row " +
                        "(last reason: $reason) — stopping auto-restart to avoid an infinite loop"
                )
                _cameraStateFlow.emit(CameraState.Disconnected)
                return@launch
            }
            _cameraStateFlow.emit(CameraState.Phone)
            delay(300.milliseconds)
            startPreview()
        }
    }

    // Called after any confirmed-healthy phone-camera transition (successful preview start,
    // successful stream connection, successful camera switch) so an old, unrelated failure
    // streak never blocks a legitimate future retry.
    private fun resetPhoneCameraRestartGuard() {
        phoneCameraRestartAttempts = 0
    }

    fun stopStream(force: Boolean = false) {
        if (force) {
            endpoint = null
            // User/system explicitly stopped — don't let a later surface-return auto-resume it.
            resumePhoneStreamOnSurfaceReturn = false
        }
        try {
            if (isUsingPhoneCamera) {
                rtmpCamera2?.let { cam ->
                    if (force) {
                        // Force stop: GL thread avval to'xtatiladi, keyin Camera2 sessiya
                        runCatching { if (cam.isOnPreview) cam.stopPreview() }
                        runCatching { if (cam.isStreaming) cam.stopStream() }
                        rtmpCamera2 = null
                        phoneCameraPrepared = false
                        preparedConfig = null
                    } else {
                        // Normal stop: faqat stream to'xtaydi, preview (kamera + GL thread)
                        // davom etadi. cam.stopStream() video/audio encoder kodeklarini
                        // release qiladi — shuning uchun keyingi startStream() dan oldin
                        // startPhoneCameraStream() qayta prepareVideo/prepareAudio chaqiradi.
                        runCatching { if (cam.isStreaming) cam.stopStream() }
                        phoneCameraPrepared = false
                    }
                }
                isUsingPhoneCamera = false
            } else {
                rtmpUSB?.stopStream(uvcCamera)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping stream: ${e.message}")
        }
        serviceScope.launch { _isStreamingFlow.emit(false) }
        if (!isServiceDestroying) showNotification("Streaming stopped")
    }

    fun startPreview() {
        if (uvcCamera != null) {
            // USB camera preview — unchanged
            uvcCamera?.let { cam ->
                runCatching { rtmpUSB?.startPreview(cam, cameraWidth, cameraHeight) }
            }
        } else {
            startPhoneCameraPreview()
        }
    }

    /**
     * Phone camera: opens the camera + GL preview WITHOUT starting the RTMP stream, so the
     * user sees a live feed as soon as they land on the screen (matches USB camera UX).
     *
     * Safe by construction: prepareVideo()/prepareAudio() are called ONCE per RtmpCamera2
     * instance, BEFORE startPreview(). At that point onPreview is always false, so
     * Camera2Base.prepareVideo()'s internal "config changed → stopPreview()" branch is never
     * taken. startStream() later reuses this same running camera + GL thread (see
     * startPhoneCameraStream()) — it never calls stopPreview()/startPreview() again, so there
     * is only ever one GL thread on the OpenGlView.
     */
    private fun startPhoneCameraPreview() {
        val view = openGlView ?: run {
            // No view attached yet — nothing to render into. The caller (setView) always
            // triggers startPreview() again once a view is available.
            serviceScope.launch { _cameraStateFlow.emit(CameraState.Phone) }
            return
        }
        try {
            val camera2 = rtmpCamera2 ?: RtmpCamera2(view, phoneCameraConnectChecker).also {
                rtmpCamera2 = it
                phoneCameraPrepared = false
            }

            if (!phoneCameraPrepared) {
                val videoReady = camera2.prepareVideo(
                    lastConfig.videoWidth, lastConfig.videoHeight, lastConfig.fps,
                    lastConfig.videoBitrateKbps * 1000, 2, currentCameraRotation()
                )
                val audioReady = camera2.prepareAudio(
                    lastConfig.audioBitrateKbps * 1000, 44_100, true, false, false
                )
                phoneCameraPrepared = videoReady && audioReady
                preparedConfig = lastConfig
                if (!phoneCameraPrepared) {
                    Log.e(TAG, "Phone camera preview prepare failed: video=$videoReady audio=$audioReady")
                }
            }

            if (!camera2.isOnPreview) {
                // lastConfig.preferredFacing: 0=FRONT, 1=BACK
                val primary = if (lastConfig.preferredFacing == 0) CameraHelper.Facing.FRONT else CameraHelper.Facing.BACK
                val fallback = if (primary == CameraHelper.Facing.FRONT)
                    CameraHelper.Facing.BACK else CameraHelper.Facing.FRONT
                try {
                    camera2.startPreview(primary)
                } catch (e: Exception) {
                    Log.w(TAG, "$primary camera preview failed, trying $fallback: ${e.message}")
                    camera2.startPreview(fallback)
                }
            }

            resetPhoneCameraRestartGuard()
            serviceScope.launch {
                _phoneCameraFacingFlow.emit(if (camera2.cameraFacing == CameraHelper.Facing.FRONT) 0 else 1)
                _cameraStateFlow.emit(CameraState.Phone)
            }

            // We were actually LIVE when the surface got torn down (see clearView()) — resume
            // the real RTMP publish now that preview is back up, not just the local preview.
            // Fast path in startPhoneCameraStream() applies here: preview is on, prepared with
            // the same lastConfig we just used above, so this reuses the running camera/GL
            // thread and only reopens the RTMP connection — no second camera restart.
            if (resumePhoneStreamOnSurfaceReturn) {
                resumePhoneStreamOnSurfaceReturn = false
                endpoint?.let { url ->
                    Log.d(TAG, "startPhoneCameraPreview: surface returned while previously live — resuming stream")
                    startPhoneCameraStream(url, lastConfig)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error starting phone camera preview: ${e.message}")
            resumePhoneStreamOnSurfaceReturn = false
            serviceScope.launch { _cameraStateFlow.emit(CameraState.Phone) }
        }
    }

    fun stopPreview() {
        runCatching { rtmpUSB?.stopPreview(uvcCamera) }
        // Phone camera: only close the camera + GL preview when NOT actively streaming
        // (e.g. app backgrounded — don't leave the camera light on). The RtmpCamera2
        // instance and its prepared encoders are kept alive so a later startPreview() can
        // reopen the camera cheaply, without calling prepareVideo()/prepareAudio() again.
        if (uvcCamera == null && !isUsingPhoneCamera) {
            runCatching { rtmpCamera2?.let { if (it.isOnPreview) it.stopPreview() } }
        }
    }

    fun setView(view: OpenGlView) {
        if (openGlView != view) {
            openGlView = view
            if (uvcCamera != null) {
                // USB camera ulangan: RtmpUSB ni qayta yarat.
                // replaceView() ishlatilmaydi — u preview/stream bo'lmasa init() chaqirmaydi,
                // startPreview init bo'lmagan view da ishlamaydi.
                runCatching { rtmpUSB?.stopPreview(uvcCamera) }
                rtmpUSB = RtmpUSB(view, connectCheckerRtmp)
                runCatching { rtmpUSB!!.startPreview(uvcCamera!!, cameraWidth, cameraHeight) }
            } else if (rtmpCamera2 != null && !isUsingPhoneCamera) {
                // View changed (e.g. Activity recreated) while NOT streaming — the existing
                // RtmpCamera2 is bound to the OLD OpenGlView and can't be reused for a new
                // one. Tear it down; the caller always calls startPreview() right after
                // setView(), which will build a fresh instance for the new view.
                // If a stream IS active, we deliberately leave it alone here — recreating
                // this instance mid-stream is out of scope and riskier than doing nothing.
                cleanupPhoneCamera()
            }
            // Phone camera (no existing instance, or already handled above):
            // the caller's follow-up startPreview() call resolves it.
        }
    }

    fun clearView() {
        openGlView = null

        // USB camera: offscreen rejimga o'tish — streaming to'xtatilmaydi.
        // Camera2Base (RtmpCamera2) uchun replaceView yo'q, shuning uchun phone camera
        // streaming background'da to'xtatilishi kerak (GL crash + audio native abort oldini olish).
        if (uvcCamera != null) {
            // USB: OffScreenGlThread ga o'tish → stream background'da davom etadi
            runCatching { rtmpUSB?.replaceView(applicationContext, uvcCamera) }
            if (rtmpUSB?.isStreaming != true) {
                runCatching { rtmpUSB?.stopPreview(uvcCamera) }
            }
        } else {
            // Phone camera: Camera2Base replaceView yo'q → surface yo'q bo'lsa GL crash + audio abort.
            // Surface yo'qoldi → streamni to'xtatish xavfsizroq.
            // Capture BEFORE cleanupPhoneCamera() (which nulls rtmpCamera2) whether we were
            // actually live, so startPhoneCameraPreview() can resume the real stream — not
            // just the preview — once the surface comes back.
            resumePhoneStreamOnSurfaceReturn = isUsingPhoneCamera && rtmpCamera2?.isStreaming == true
            cleanupPhoneCamera()
            Log.d(TAG, "clearView: phone camera stopped (surface destroyed)")
        }
    }

    private val connectCheckerRtmp = object : ConnectChecker {
        override fun onConnectionSuccess() {
            showNotification("Stream connected")
            serviceScope.launch { _isStreamingFlow.emit(true) }
        }

        override fun onConnectionFailed(reason: String) {
            showNotification("Failed: $reason")
            stopStream(true)
            serviceScope.launch { _isStreamingFlow.emit(false) }
        }

        override fun onConnectionStarted(url: String) = showNotification("Connecting…")
        override fun onNewBitrate(bitrate: Long) {}
        override fun onDisconnect() {
            showNotification("Disconnected")
            stopStream(true)
            serviceScope.launch { _isStreamingFlow.emit(false) }
        }

        override fun onAuthError() {
            showNotification("Auth error")
            stopStream(true)
            serviceScope.launch { _isStreamingFlow.emit(false) }
        }

        override fun onAuthSuccess() = showNotification("Auth success")
    }

    /**
     * Joriy kadrdan rasm oladi (PixelCopy — API 26+, minSdk bilan mos).
     * callback: Bitmap (muvaffaqiyatli) yoki null (xato / view yo'q).
     */
    fun takeSnapshot(callback: (Bitmap?) -> Unit) {
        val view = openGlView
        if (view == null || !view.isAttachedToWindow || view.width == 0 || view.height == 0) {
            Log.w(TAG, "takeSnapshot: view not ready")
            callback(null)
            return
        }
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        PixelCopy.request(view, bitmap, { result ->
            if (result == PixelCopy.SUCCESS) callback(bitmap)
            else {
                Log.w(TAG, "takeSnapshot: PixelCopy failed, result=$result")
                callback(null)
            }
        }, Handler(Looper.getMainLooper()))
    }

    private fun cleanupResources() {
        stopStream(true)
        stopPreview()
        cleanupCamera()
        cleanupPhoneCamera()

        runCatching { usbMonitor?.unregister() }
        usbMonitor = null

        rtmpUSB = null
        openGlView = null
        endpoint = null

        notificationManager.cancel(NOTIFY_ID)
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
    }

    companion object {
        private const val TAG = "StreamService -->"
        private const val CHANNEL_ID = "rtpStreamChannel"
        private const val NOTIFY_ID = 123456

        // See handlePhoneCameraPreviewFailure(): after this many consecutive phone-camera
        // preview/stream failures within PHONE_PREVIEW_RESTART_WINDOW_MS, auto-restart stops.
        private const val MAX_PHONE_PREVIEW_RESTART_ATTEMPTS = 3
        private const val PHONE_PREVIEW_RESTART_WINDOW_MS = 10_000L
    }
}
