package uz.toshmatov.strem_lib

import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import com.pedro.encoder.Frame
import com.pedro.encoder.audio.AudioEncoder
import com.pedro.encoder.audio.GetAudioData
import com.pedro.encoder.input.audio.GetMicrophoneData
import com.pedro.encoder.input.audio.MicrophoneManager
import com.pedro.encoder.input.audio.MicrophoneManagerManual
import com.pedro.encoder.input.video.GetCameraData
import com.pedro.encoder.utils.CodecUtil
import com.pedro.encoder.video.FormatVideoEncoder
import com.pedro.encoder.video.GetVideoData
import com.pedro.encoder.video.VideoEncoder
import com.pedro.library.view.GlInterface
import com.pedro.library.view.GlStreamInterface
import com.pedro.library.view.OpenGlView
import com.serenegiant.usb.UVCCamera
import java.io.IOException
import java.nio.ByteBuffer

abstract class USBBaseNew : GetAudioData, GetCameraData, GetVideoData, GetMicrophoneData {

    companion object {
        private const val TAG = "Camera1Base"
    }

    private val context: Context
    protected lateinit var videoEncoder: VideoEncoder
    private lateinit var microphoneManager: MicrophoneManager
    private lateinit var audioEncoder: AudioEncoder
    private var glInterface: GlInterface? = null

    private var streaming = false
    private var videoEnabled = true

    // record
    private var mediaMuxer: MediaMuxer? = null
    private var videoTrack = -1
    private var audioTrack = -1
    private var recording = false
    private var canRecord = false
    private var onPreview = false
    private var videoFormat: MediaFormat? = null
    private var audioFormat: MediaFormat? = null

    constructor(openGlView: OpenGlView) {
        context = openGlView.context
        glInterface = openGlView
        init()
    }

    // RootEncoder 2.7.5 removed LightOpenGlView entirely — GlStreamInterface (used below for the
    // headless/background constructor) now covers what it used to provide, and GlInterface no
    // longer exposes an init() method: Camera2Base's own constructors (decompiled 2.7.5 source)
    // just assign glInterface directly with no init() call, so we mirror that here.
    constructor(context: Context) {
        this.context = context
        glInterface = GlStreamInterface(context)
        init()
    }

    // RootEncoder 2.7.5 dropped the old MicrophoneMode(SYNC/ASYNC/BUFFER) enum from
    // com.pedro.encoder.input.audio — only the manual/sync flavor was ever used here,
    // so it's inlined directly.
    private fun init() {
        videoEncoder = VideoEncoder(this)
        microphoneManager = MicrophoneManagerManual()
        audioEncoder = AudioEncoder(this)
        audioEncoder.setGetFrame((microphoneManager as MicrophoneManagerManual).getGetFrame())
    }

    abstract fun setAuthorization(user: String, password: String)

    fun prepareVideo(
        width: Int,
        height: Int,
        fps: Int,
        bitrate: Int,
        iFrameInterval: Int,
        rotation: Int,
        uvcCamera: UVCCamera?
    ): Boolean {
        if (onPreview) {
            stopPreview(uvcCamera)
            onPreview = true
        }
        return videoEncoder.prepareVideoEncoder(
            width,
            height,
            fps,
            bitrate,
            rotation,
            iFrameInterval,
            FormatVideoEncoder.SURFACE
        )
    }

    fun prepareVideo(
        width: Int,
        height: Int,
        fps: Int,
        bitrate: Int,
        rotation: Int,
        uvcCamera: UVCCamera?
    ): Boolean = prepareVideo(width, height, fps, bitrate, 2, rotation, uvcCamera)

    protected abstract fun prepareAudioRtp(isStereo: Boolean, sampleRate: Int)

    fun prepareAudio(
        bitrate: Int,
        sampleRate: Int,
        isStereo: Boolean,
        echoCanceler: Boolean,
        noiseSuppressor: Boolean
    ): Boolean {
        microphoneManager.createMicrophone(sampleRate, isStereo, echoCanceler, noiseSuppressor)
        prepareAudioRtp(isStereo, sampleRate)
        // RootEncoder 2.7.5: AudioEncoder.prepareAudioEncoder() dropped the maxInputSize param
        // (MicrophoneManager.maxInputSize no longer exists either).
        return audioEncoder.prepareAudioEncoder(bitrate, sampleRate, isStereo)
    }

    fun prepareAudio(): Boolean = prepareAudio(64 * 1024, 32000, true, false, false)

    // RootEncoder 2.7.5 renamed BaseEncoder.setForce(CodecUtil.Force) -> forceCodecType(CodecUtil.CodecType)
    fun setForce(forceVideo: CodecUtil.CodecType, forceAudio: CodecUtil.CodecType) {
        videoEncoder.forceCodecType(forceVideo)
        audioEncoder.forceCodecType(forceAudio)
    }

    @Throws(IOException::class)
    fun startRecord(uvcCamera: UVCCamera, path: String) {
        mediaMuxer = MediaMuxer(path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        recording = true
        if (!streaming) {
            startEncoders(uvcCamera)
        } else if (videoEncoder.isRunning) {
            resetVideoEncoder()
        }
    }

    fun stopRecord(uvcCamera: UVCCamera) {
        recording = false
        mediaMuxer?.let {
            if (canRecord) {
                it.stop()
                it.release()
                canRecord = false
            }
            mediaMuxer = null
        }
        videoTrack = -1
        audioTrack = -1
        if (!streaming) stopStream(uvcCamera)
    }

    fun startPreview(uvcCamera: UVCCamera?, width: Int, height: Int) {
        if (!isStreaming() && !onPreview && glInterface !is GlStreamInterface) {
            glInterface?.apply {
                setEncoderSize(width, height)
                setRotation(0)
                start()
            }
            uvcCamera?.setPreviewTexture(glInterface?.surfaceTexture)
            uvcCamera?.startPreview()
            onPreview = true
        } else {
            Log.e(TAG, "Streaming or preview started, ignored")
        }
    }

    fun stopPreview(uvcCamera: UVCCamera?) {
        if (!isStreaming() && onPreview && glInterface !is GlStreamInterface) {
            glInterface?.stop()
            uvcCamera?.stopPreview()
            onPreview = false
        } else {
            Log.e(TAG, "Streaming or preview stopped, ignored")
        }
    }

    protected abstract fun startStreamRtp(url: String)

    fun startStream(uvcCamera: UVCCamera?, url: String) {
        streaming = true
        if (!recording) {
            startEncoders(uvcCamera)
        } else {
            resetVideoEncoder()
        }
        startStreamRtp(url)
        onPreview = true
    }

    private fun startEncoders(uvcCamera: UVCCamera?) {
        videoEncoder.start()
        audioEncoder.start()
        microphoneManager.start()

        uvcCamera?.stopPreview()
        glInterface?.stop()
        glInterface?.apply {
            setEncoderSize(videoEncoder.width, videoEncoder.height)
            setRotation(0)
            start()
            videoEncoder.inputSurface?.let { addMediaCodecSurface(it) }
        }
        uvcCamera?.setPreviewTexture(glInterface?.surfaceTexture)
        uvcCamera?.startPreview()
        onPreview = true
    }

    private fun resetVideoEncoder() {
        glInterface?.removeMediaCodecSurface()
        videoEncoder.reset()
        videoEncoder.inputSurface?.let { glInterface?.addMediaCodecSurface(it) }
    }

    protected abstract fun stopStreamRtp()

    fun stopStream(uvcCamera: UVCCamera?) {
        if (streaming) {
            streaming = false
            stopStreamRtp()
        }
        if (!recording) {
            microphoneManager.stop()
            glInterface?.apply {
                removeMediaCodecSurface()
                if (this is GlStreamInterface) {
                    stop()
                    uvcCamera?.stopPreview()
                }
            }
            videoEncoder.stop()
            audioEncoder.stop()
            videoFormat = null
            audioFormat = null
        }
    }

    fun disableAudio() = microphoneManager.mute()
    fun enableAudio() = microphoneManager.unMute()
    fun isAudioMuted(): Boolean = microphoneManager.isMuted
    fun isVideoEnabled(): Boolean = videoEnabled
    fun getBitrate(): Int = videoEncoder.bitRate
    fun getResolutionValue(): Int = videoEncoder.width * videoEncoder.height
    fun getStreamWidth(): Int = videoEncoder.width
    fun getStreamHeight(): Int = videoEncoder.height

    fun getGlInterface(): GlInterface =
        glInterface ?: throw RuntimeException("You can't do it. You are not using Opengl")

    fun setVideoBitrateOnFly(bitrate: Int) = videoEncoder.setVideoBitrateOnFly(bitrate)
    fun setLimitFPSOnFly(fps: Int) = videoEncoder.apply { this.fps = fps }
    fun isStreaming(): Boolean = streaming
    fun isOnPreview(): Boolean = onPreview
    fun isRecording(): Boolean = recording

    protected abstract fun getAacDataRtp(aacBuffer: ByteBuffer, info: MediaCodec.BufferInfo)
    override fun getAudioData(aacBuffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (recording && canRecord) {
            mediaMuxer?.writeSampleData(audioTrack, aacBuffer, info)
        }
        if (streaming) getAacDataRtp(aacBuffer, info)
    }

    protected abstract fun onVideoInfoRtp(sps: ByteBuffer, pps: ByteBuffer?, vps: ByteBuffer?)

    // GetVideoData.onVideoInfo()'s pps/vps are natively nullable in RootEncoder 2.7.5
    // (H265 has a vps, H264 doesn't) — no more empty-ByteBuffer workaround needed.
    override fun onVideoInfo(sps: ByteBuffer, pps: ByteBuffer?, vps: ByteBuffer?) {
        if (streaming) {
            onVideoInfoRtp(sps, pps, vps)
        }
    }


    protected abstract fun getH264DataRtp(h264Buffer: ByteBuffer, info: MediaCodec.BufferInfo)
    override fun getVideoData(h264Buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (recording) {
            if (info.flags == MediaCodec.BUFFER_FLAG_KEY_FRAME &&
                !canRecord &&
                videoFormat != null &&
                audioFormat != null
            ) {
                videoTrack = mediaMuxer!!.addTrack(videoFormat!!)
                audioTrack = mediaMuxer!!.addTrack(audioFormat!!)
                mediaMuxer!!.start()
                canRecord = true
            }
            if (canRecord) {
                mediaMuxer?.writeSampleData(videoTrack, h264Buffer, info)
            }
        }
        if (streaming) getH264DataRtp(h264Buffer, info)
    }

    override fun inputPCMData(frame: Frame) {
        audioEncoder.inputPCMData(frame)
    }

    override fun inputYUVData(frame: Frame) {
        videoEncoder.inputYUVData(frame)
    }

    override fun onVideoFormat(mediaFormat: MediaFormat) {
        videoFormat = mediaFormat
    }

    override fun onAudioFormat(mediaFormat: MediaFormat) {
        audioFormat = mediaFormat
    }


    fun replaceView(context: Context, uvcCamera: UVCCamera?) {
        replaceGlInterface(GlStreamInterface(context), uvcCamera)
    }

    fun replaceView(openGlView: OpenGlView, uvcCamera: UVCCamera?) {
        replaceGlInterface(openGlView, uvcCamera)
    }

    private fun replaceGlInterface(glInterface: GlInterface, uvcCamera: UVCCamera?) {
        this.glInterface?.let {
            if (isStreaming() || isRecording() || isOnPreview()) {
                uvcCamera?.stopPreview()
                it.removeMediaCodecSurface()
                it.stop()
                this.glInterface = glInterface
                this.glInterface!!.setEncoderSize(videoEncoder.width, videoEncoder.height)
                this.glInterface!!.setRotation(0)
                this.glInterface!!.start()
                if (isStreaming() || isRecording()) {
                    this.glInterface!!.addMediaCodecSurface(videoEncoder.inputSurface)
                }
                uvcCamera?.setPreviewTexture(glInterface.surfaceTexture)
                uvcCamera?.startPreview()
            } else {
                this.glInterface = glInterface
            }
        }
    }
}
