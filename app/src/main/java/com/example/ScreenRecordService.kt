package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.MediaScannerConnection
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.service.quicksettings.TileService
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class ScreenRecordService : Service() {

    companion object {
        const val PREFS_NAME = "fast_screen_record_prefs"
        const val KEY_RESOLUTION = "resolution"
        const val KEY_AUDIO_SOURCE = "audio_source"

        const val RES_720P = "720p"
        const val RES_1080P = "1080p"

        const val AUDIO_NONE = "none"
        const val AUDIO_MIC = "mic"
        const val AUDIO_INTERNAL = "internal"

        const val ACTION_START = "com.example.action.START_RECORD"
        const val ACTION_STOP = "com.example.action.STOP_RECORD"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private const val CHANNEL_ID = "fast_screen_record_channel"
        private const val NOTIFICATION_ID = 1001
        private const val SAVED_NOTIFICATION_ID = 1002

        private const val MIME_VIDEO = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val MIME_AUDIO = MediaFormat.MIMETYPE_AUDIO_AAC
        private const val VIDEO_FPS = 60
        private const val BITRATE_720P = 8_000_000
        private const val BITRATE_1080P = 14_000_000
        private const val AUDIO_SAMPLE_RATE = 44100
        private const val AUDIO_BITRATE = 128_000
        private const val TIMEOUT_US = 10_000L
        private const val OUTPUT_FOLDER = "ScreenRecord"

        @Volatile
        var isRecording: Boolean = false
            private set

        @Volatile
        var onStateChanged: ((Boolean) -> Unit)? = null

        fun getSavedResolution(context: Context): String {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getString(KEY_RESOLUTION, RES_720P) ?: RES_720P
        }

        fun getSavedAudioSource(context: Context): String {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val defaultAudio = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) AUDIO_INTERNAL else AUDIO_MIC
            val saved = prefs.getString(KEY_AUDIO_SOURCE, defaultAudio) ?: defaultAudio
            return if (saved == AUDIO_INTERNAL && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                AUDIO_MIC
            } else {
                saved
            }
        }

        fun requestStop(context: Context) {
            val stopIntent = Intent(context, ScreenRecordService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(stopIntent)
        }

        fun updateQuickSettingsTile(context: Context) {
            TileService.requestListeningState(
                context,
                ComponentName(context, ScreenRecordTileService::class.java)
            )
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val isStopping = AtomicBoolean(false)
    private val isEncoding = AtomicBoolean(false)

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var inputSurface: Surface? = null

    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var mediaMuxer: MediaMuxer? = null

    private var outputUri: Uri? = null
    private var outputPfd: ParcelFileDescriptor? = null
    private var outputFile: File? = null

    private val muxerLock = Object()
    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var audioExpected = false
    private var muxerStarted = false
    private var hasWrittenSample = false
    private var videoThread: Thread? = null
    private var audioThread: Thread? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopRecording()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                if (isRecording) return START_NOT_STICKY
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (resultCode == Activity.RESULT_OK && resultData != null) {
                    startRecording(resultCode, resultData)
                } else {
                    showToast(R.string.toast_permission_denied)
                    stopSelf()
                }
            }
            ACTION_STOP -> stopRecording()
        }
        return START_NOT_STICKY
    }

    private fun startRecording(resultCode: Int, resultData: Intent) {
        isStopping.set(false)

        // Android 9: wajib punya izin penyimpanan eksternal
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            showToast(R.string.toast_storage_permission_required)
            stopSelf()
            return
        }

        val resolution = getSavedResolution(this)
        val rawAudioSource = getSavedAudioSource(this)
        val hasRecordAudio = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

        var effectiveAudioSource = rawAudioSource
        if (effectiveAudioSource == AUDIO_INTERNAL && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            effectiveAudioSource = AUDIO_MIC
            showToast(R.string.toast_audio_fallback_mic)
        }
        if (effectiveAudioSource != AUDIO_NONE && !hasRecordAudio) {
            effectiveAudioSource = AUDIO_NONE
            showToast(R.string.toast_audio_fallback_mute)
        }

        // Jalankan foreground service SEBELUM getMediaProjection (wajib Android 10+/14+)
        val notification = buildRecordingNotification(resolution, effectiveAudioSource)
        startForegroundCompat(notification, effectiveAudioSource == AUDIO_MIC && hasRecordAudio)

        try {
            val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = projectionManager.getMediaProjection(resultCode, resultData)
            if (projection == null) {
                failAndStop()
                return
            }
            mediaProjection = projection
            // Wajib dipanggil sebelum createVirtualDisplay di Android 14+
            projection.registerCallback(projectionCallback, mainHandler)

            val displaySpec = resolveVideoDimensions(resolution)
            val bitrate = if (resolution == RES_1080P) BITRATE_1080P else BITRATE_720P

            val fileName = "ScreenRecord_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.mp4"
            val muxer = createMediaMuxer(fileName)
            if (muxer == null) {
                failAndStop()
                return
            }
            mediaMuxer = muxer

            val vEncoder = configureVideoEncoder(displaySpec.width, displaySpec.height, bitrate)
            videoEncoder = vEncoder
            val surface = vEncoder.createInputSurface()
            inputSurface = surface

            virtualDisplay = projection.createVirtualDisplay(
                "FastScreenRecord",
                displaySpec.width,
                displaySpec.height,
                displaySpec.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                mainHandler
            )

            audioExpected = false
            if (effectiveAudioSource != AUDIO_NONE) {
                audioExpected = setupAudioCapture(projection, effectiveAudioSource)
            }

            synchronized(muxerLock) {
                videoTrackIndex = -1
                audioTrackIndex = -1
                muxerStarted = false
                hasWrittenSample = false
            }

            isEncoding.set(true)
            vEncoder.start()
            audioEncoder?.start()
            audioRecord?.startRecording()

            setRecordingState(true)
            showToast(R.string.toast_recording_started)

            val startTimeNs = System.nanoTime()
            videoThread = Thread({ drainVideoEncoder() }, "FSR-VideoEncoder").apply { start() }
            if (audioExpected && audioEncoder != null && audioRecord != null) {
                audioThread = Thread({ runAudioPipeline(startTimeNs) }, "FSR-AudioEncoder").apply { start() }
            }
        } catch (_: Throwable) {
            failAndStop()
        }
    }

    private fun startForegroundCompat(notification: Notification, includeMicType: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            if (includeMicType && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            startForeground(NOTIFICATION_ID, notification, type)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private data class VideoSpec(val width: Int, val height: Int, val densityDpi: Int)

    private fun resolveVideoDimensions(resolution: String): VideoSpec {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val rawWidth: Int
        val rawHeight: Int
        val densityDpi: Int

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            rawWidth = bounds.width()
            rawHeight = bounds.height()
            densityDpi = resources.configuration.densityDpi
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            rawWidth = metrics.widthPixels
            rawHeight = metrics.heightPixels
            densityDpi = metrics.densityDpi
        }

        val targetShortSide = if (resolution == RES_1080P) 1080 else 720
        val screenShortSide = minOf(rawWidth, rawHeight).coerceAtLeast(2)
        val scale = if (screenShortSide > targetShortSide) {
            targetShortSide.toDouble() / screenShortSide.toDouble()
        } else {
            1.0
        }

        var width = roundDownEven((rawWidth * scale).toInt())
        var height = roundDownEven((rawHeight * scale).toInt())

        // Selaraskan dengan alignment hardware codec jika tersedia
        try {
            val tempCodec = MediaCodec.createEncoderByType(MIME_VIDEO)
            val caps = tempCodec.codecInfo.getCapabilitiesForType(MIME_VIDEO).videoCapabilities
            tempCodec.release()
            if (caps != null) {
                val wAlign = caps.widthAlignment.coerceAtLeast(2)
                val hAlign = caps.heightAlignment.coerceAtLeast(2)
                width = (width / wAlign) * wAlign
                height = (height / hAlign) * hAlign
            }
        } catch (_: Throwable) {
            // Tetap gunakan pembulatan genap
        }

        return VideoSpec(width.coerceAtLeast(2), height.coerceAtLeast(2), densityDpi)
    }

    private fun roundDownEven(value: Int): Int {
        val even = value and 1.inv()
        return if (even < 2) 2 else even
    }

    private fun configureVideoEncoder(width: Int, height: Int, bitrate: Int): MediaCodec {
        val format = MediaFormat.createVideoFormat(MIME_VIDEO, width, height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, VIDEO_FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            )
        }

        val codec = MediaCodec.createEncoderByType(MIME_VIDEO)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (_: Throwable) {
            // Fallback tanpa KEY_BITRATE_MODE jika encoder tidak mendukung VBR eksplisit
            val fallbackFormat = MediaFormat.createVideoFormat(MIME_VIDEO, width, height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, VIDEO_FPS)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            }
            codec.configure(fallbackFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        return codec
    }

    @SuppressLint("MissingPermission")
    private fun setupAudioCapture(projection: MediaProjection, source: String): Boolean {
        return try {
            var channelMask = AudioFormat.CHANNEL_IN_STEREO
            var channelCount = 2
            var minBufSize = AudioRecord.getMinBufferSize(
                AUDIO_SAMPLE_RATE,
                channelMask,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBufSize <= 0) {
                channelMask = AudioFormat.CHANNEL_IN_MONO
                channelCount = 1
                minBufSize = AudioRecord.getMinBufferSize(
                    AUDIO_SAMPLE_RATE,
                    channelMask,
                    AudioFormat.ENCODING_PCM_16BIT
                )
            }
            if (minBufSize <= 0) return false
            val bufferSize = (minBufSize * 2).coerceAtLeast(4096)

            val record: AudioRecord = if (source == AUDIO_INTERNAL && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()
                val audioFormat = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(AUDIO_SAMPLE_RATE)
                    .setChannelMask(channelMask)
                    .build()
                AudioRecord.Builder()
                    .setAudioFormat(audioFormat)
                    .setBufferSizeInBytes(bufferSize)
                    .setAudioPlaybackCaptureConfig(captureConfig)
                    .build()
            } else {
                AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    AUDIO_SAMPLE_RATE,
                    channelMask,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize
                )
            }

            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                return false
            }

            val aacFormat = MediaFormat.createAudioFormat(MIME_AUDIO, AUDIO_SAMPLE_RATE, channelCount).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, bufferSize)
            }

            val encoder = MediaCodec.createEncoderByType(MIME_AUDIO)
            encoder.configure(aacFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)

            audioRecord = record
            audioEncoder = encoder
            true
        } catch (_: Throwable) {
            releaseAudioOnly()
            false
        }
    }

    private fun createMediaMuxer(fileName: String): MediaMuxer? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/$OUTPUT_FOLDER")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return null
                val pfd = contentResolver.openFileDescriptor(uri, "rw") ?: run {
                    contentResolver.delete(uri, null, null)
                    return null
                }
                outputUri = uri
                outputPfd = pfd
                MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            } else {
                @Suppress("DEPRECATION")
                val moviesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
                val targetDir = File(moviesDir, OUTPUT_FOLDER)
                if (!targetDir.exists()) targetDir.mkdirs()
                val file = File(targetDir, fileName)
                outputFile = file
                MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun drainVideoEncoder() {
        val encoder = videoEncoder ?: return
        val bufferInfo = MediaCodec.BufferInfo()
        var lastPtsUs = -1L

        while (true) {
            val outIndex = try {
                encoder.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)
            } catch (_: Throwable) {
                break
            }

            when {
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!isEncoding.get()) break
                }
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    registerTrack(isVideo = true, encoder.outputFormat)
                }
                outIndex >= 0 -> {
                    val encodedData = encoder.getOutputBuffer(outIndex)
                    if (encodedData != null && bufferInfo.size > 0 &&
                        (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                    ) {
                        if (bufferInfo.presentationTimeUs <= lastPtsUs) {
                            bufferInfo.presentationTimeUs = lastPtsUs + 1L
                        }
                        lastPtsUs = bufferInfo.presentationTimeUs
                        writeMuxerSample(isVideo = true, encodedData, bufferInfo)
                    }
                    encoder.releaseOutputBuffer(outIndex, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
            }
        }
    }

    private fun runAudioPipeline(startTimeNs: Long) {
        val record = audioRecord ?: return
        val encoder = audioEncoder ?: return
        val bufferInfo = MediaCodec.BufferInfo()
        val channelCount = if (record.channelConfiguration == AudioFormat.CHANNEL_IN_MONO) 1 else 2
        val bytesPerFrame = channelCount * 2 // PCM 16-bit
        var totalFramesWritten = 0L
        var lastPtsUs = -1L
        var eosQueued = false

        val tempBuffer = ByteArray(4096)

        while (true) {
            if (!eosQueued) {
                val inIndex = try {
                    encoder.dequeueInputBuffer(TIMEOUT_US)
                } catch (_: Throwable) {
                    break
                }
                if (inIndex >= 0) {
                    val inputBuffer = encoder.getInputBuffer(inIndex)
                    if (!isEncoding.get()) {
                        val ptsUs = computeAudioPtsUs(totalFramesWritten, startTimeNs)
                        encoder.queueInputBuffer(inIndex, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        eosQueued = true
                    } else if (inputBuffer != null) {
                        val toRead = minOf(tempBuffer.size, inputBuffer.remaining())
                        val readBytes = record.read(tempBuffer, 0, toRead)
                        if (readBytes > 0) {
                            inputBuffer.clear()
                            inputBuffer.put(tempBuffer, 0, readBytes)
                            val ptsUs = computeAudioPtsUs(totalFramesWritten, startTimeNs)
                            totalFramesWritten += readBytes / bytesPerFrame
                            encoder.queueInputBuffer(inIndex, 0, readBytes, ptsUs, 0)
                        } else {
                            encoder.queueInputBuffer(inIndex, 0, 0, computeAudioPtsUs(totalFramesWritten, startTimeNs), 0)
                        }
                    }
                }
            }

            var outIndex = try {
                encoder.dequeueOutputBuffer(bufferInfo, if (eosQueued) TIMEOUT_US else 0L)
            } catch (_: Throwable) {
                break
            }

            var eosReached = false
            while (outIndex >= 0 || outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    registerTrack(isVideo = false, encoder.outputFormat)
                } else {
                    val encodedData = encoder.getOutputBuffer(outIndex)
                    if (encodedData != null && bufferInfo.size > 0 &&
                        (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                    ) {
                        if (bufferInfo.presentationTimeUs <= lastPtsUs) {
                            bufferInfo.presentationTimeUs = lastPtsUs + 1L
                        }
                        lastPtsUs = bufferInfo.presentationTimeUs
                        writeMuxerSample(isVideo = false, encodedData, bufferInfo)
                    }
                    encoder.releaseOutputBuffer(outIndex, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        eosReached = true
                        break
                    }
                }
                outIndex = try {
                    encoder.dequeueOutputBuffer(bufferInfo, 0L)
                } catch (_: Throwable) {
                    break
                }
            }

            if (eosReached) break
        }
    }

    private fun computeAudioPtsUs(totalFrames: Long, startTimeNs: Long): Long {
        return if (totalFrames == 0L) {
            ((System.nanoTime() - startTimeNs) / 1000L).coerceAtLeast(0L)
        } else {
            (totalFrames * 1_000_000L) / AUDIO_SAMPLE_RATE
        }
    }

    private fun registerTrack(isVideo: Boolean, format: MediaFormat) {
        synchronized(muxerLock) {
            val muxer = mediaMuxer ?: return
            if (muxerStarted) return
            val index = muxer.addTrack(format)
            if (isVideo) {
                videoTrackIndex = index
            } else {
                audioTrackIndex = index
            }
            val ready = videoTrackIndex >= 0 && (!audioExpected || audioTrackIndex >= 0)
            if (ready) {
                muxer.start()
                muxerStarted = true
                muxerLock.notifyAll()
            }
        }
    }

    private fun writeMuxerSample(isVideo: Boolean, data: java.nio.ByteBuffer, info: MediaCodec.BufferInfo) {
        synchronized(muxerLock) {
            // Tunggu sebentar jika salah satu track belum selesai mengirim output format
            var waited = 0
            while (!muxerStarted && isEncoding.get() && waited < 40) {
                try {
                    muxerLock.wait(25L)
                } catch (_: InterruptedException) {
                    return
                }
                waited++
            }
            if (!muxerStarted) return
            val trackIndex = if (isVideo) videoTrackIndex else audioTrackIndex
            if (trackIndex < 0) return
            data.position(info.offset)
            data.limit(info.offset + info.size)
            try {
                mediaMuxer?.writeSampleData(trackIndex, data, info)
                hasWrittenSample = true
            } catch (_: Throwable) {
                // Abaikan write error saat proses penghentian
            }
        }
    }

    private fun stopRecording() {
        if (!isStopping.compareAndSet(false, true)) return
        isEncoding.set(false)

        Thread({
            try {
                videoEncoder?.signalEndOfInputStream()
            } catch (_: Throwable) {
            }

            try {
                videoThread?.join(2500L)
            } catch (_: InterruptedException) {
            }
            try {
                audioThread?.join(2000L)
            } catch (_: InterruptedException) {
            }
            videoThread = null
            audioThread = null

            val savedSuccessfully = finalizeOutput()
            releaseAllResources()

            mainHandler.post {
                setRecordingState(false)
                if (savedSuccessfully) {
                    showSavedNotification()
                    showToast(R.string.toast_recording_saved)
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }, "FSR-Stop").start()
    }

    private fun failAndStop() {
        isEncoding.set(false)
        cleanupFailedOutput()
        releaseAllResources()
        setRecordingState(false)
        showToast(R.string.toast_recording_error)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun finalizeOutput(): Boolean {
        val hadData = synchronized(muxerLock) {
            val wrote = muxerStarted && hasWrittenSample
            try {
                if (muxerStarted) {
                    mediaMuxer?.stop()
                }
            } catch (_: Throwable) {
                // Rekaman terlalu pendek / tidak ada frame
            }
            try {
                mediaMuxer?.release()
            } catch (_: Throwable) {
            }
            mediaMuxer = null
            muxerStarted = false
            wrote
        }

        try {
            outputPfd?.close()
        } catch (_: Throwable) {
        }
        outputPfd = null

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val uri = outputUri
            if (uri != null) {
                if (hadData) {
                    val values = ContentValues().apply {
                        put(MediaStore.Video.Media.IS_PENDING, 0)
                    }
                    contentResolver.update(uri, values, null, null)
                    true
                } else {
                    contentResolver.delete(uri, null, null)
                    outputUri = null
                    false
                }
            } else {
                false
            }
        } else {
            val file = outputFile
            if (file != null) {
                if (hadData && file.exists() && file.length() > 0L) {
                    MediaScannerConnection.scanFile(
                        this,
                        arrayOf(file.absolutePath),
                        arrayOf("video/mp4"),
                        null
                    )
                    true
                } else {
                    if (file.exists()) file.delete()
                    outputFile = null
                    false
                }
            } else {
                false
            }
        }
    }

    private fun cleanupFailedOutput() {
        synchronized(muxerLock) {
            try {
                if (muxerStarted) mediaMuxer?.stop()
            } catch (_: Throwable) {
            }
            try {
                mediaMuxer?.release()
            } catch (_: Throwable) {
            }
            mediaMuxer = null
            muxerStarted = false
        }
        try {
            outputPfd?.close()
        } catch (_: Throwable) {
        }
        outputPfd = null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            outputUri?.let {
                try {
                    contentResolver.delete(it, null, null)
                } catch (_: Throwable) {
                }
            }
            outputUri = null
        } else {
            outputFile?.let {
                if (it.exists()) it.delete()
            }
            outputFile = null
        }
    }

    private fun releaseAudioOnly() {
        try {
            audioRecord?.stop()
        } catch (_: Throwable) {
        }
        try {
            audioRecord?.release()
        } catch (_: Throwable) {
        }
        audioRecord = null

        try {
            audioEncoder?.stop()
        } catch (_: Throwable) {
        }
        try {
            audioEncoder?.release()
        } catch (_: Throwable) {
        }
        audioEncoder = null
    }

    private fun releaseAllResources() {
        releaseAudioOnly()

        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
        }
        virtualDisplay = null

        try {
            inputSurface?.release()
        } catch (_: Throwable) {
        }
        inputSurface = null

        try {
            videoEncoder?.stop()
        } catch (_: Throwable) {
        }
        try {
            videoEncoder?.release()
        } catch (_: Throwable) {
        }
        videoEncoder = null

        try {
            mediaProjection?.unregisterCallback(projectionCallback)
            mediaProjection?.stop()
        } catch (_: Throwable) {
        }
        mediaProjection = null
    }

    private fun setRecordingState(recording: Boolean) {
        isRecording = recording
        onStateChanged?.invoke(recording)
        updateQuickSettingsTile(this)
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_desc)
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildRecordingNotification(resolution: String, audioSource: String): Notification {
        val stopIntent = Intent(this, ScreenRecordService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            0,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val openIntent = Intent(this, SettingsActivity::class.java)
        val openPendingIntent = PendingIntent.getActivity(
            this,
            1,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val audioLabel = when (audioSource) {
            AUDIO_INTERNAL -> getString(R.string.audio_internal_title)
            AUDIO_MIC -> getString(R.string.audio_mic_title)
            else -> getString(R.string.audio_none_title)
        }
        val contentText = getString(R.string.notif_recording_text_format, resolution, audioLabel)

        val stopAction = Notification.Action.Builder(
            android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_qs_stop),
            getString(R.string.notif_action_stop),
            stopPendingIntent
        ).build()

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_qs_record)
            .setContentTitle(getString(R.string.notif_recording_title))
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setUsesChronometer(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(openPendingIntent)
            .addAction(stopAction)
            .build()
    }

    private fun showSavedNotification() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val openUri = outputUri
        val viewIntent = if (openUri != null) {
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(openUri, "video/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(this, SettingsActivity::class.java)
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            2,
            viewIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_qs_record)
            .setContentTitle(getString(R.string.notif_saved_title))
            .setContentText(getString(R.string.notif_saved_text))
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        try {
            manager.notify(SAVED_NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // Izin POST_NOTIFICATIONS belum diberikan di Android 13+
        }
    }

    private fun showToast(resId: Int) {
        mainHandler.post {
            Toast.makeText(applicationContext, resId, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        if (isRecording) {
            isEncoding.set(false)
            releaseAllResources()
            setRecordingState(false)
        }
        super.onDestroy()
    }
}
