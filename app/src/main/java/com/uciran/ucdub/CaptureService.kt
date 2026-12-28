package com.uciran.ucdub

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import com.uciran.ucdub.audio.Downsampler
import com.uciran.ucdub.audio.DubPlayer
import com.uciran.ucdub.data.ApiKeyPool
import com.uciran.ucdub.data.OutputMode
import com.uciran.ucdub.data.SettingsStore
import com.uciran.ucdub.data.TranscriptSession
import com.uciran.ucdub.data.TranscriptStore
import com.uciran.ucdub.live.SpeechLanguage
import com.uciran.ucdub.live.FailureKind
import com.uciran.ucdub.live.GeminiLiveClient
import com.uciran.ucdub.ui.AppState
import com.uciran.ucdub.ui.SubtitleOverlay

/**
 * Captures device audio (AudioPlaybackCapture), streams it to Gemini Live, plays the dub
 * and shows subtitles. When a key runs out of quota, the next key is used automatically.
 */
class CaptureService : Service(), GeminiLiveClient.Listener {

    private val main = Handler(Looper.getMainLooper())
    private val downsampler = Downsampler()
    private val reconnectTask = Runnable { connectLive() }

    private lateinit var store: SettingsStore
    private lateinit var pool: ApiKeyPool

    private var projection: MediaProjection? = null
    private var audioRecord: AudioRecord? = null
    private var captureThread: Thread? = null
    private var dub: DubPlayer? = null
    private var overlay: SubtitleOverlay? = null
    private lateinit var speech: SpeechLanguage
    private var keepCodes: List<String> = emptyList()
    @Volatile private var speechKept = false
    private var lastDetectLen = 0
    private lateinit var transcriptStore: TranscriptStore
    private lateinit var transcripts: TranscriptSession

    @Volatile
    private var client: GeminiLiveClient? = null

    @Volatile
    private var running = false

    private var activeKey: String? = null
    /** true = the original 3.5 translate model (no voice choice or style). */
    private var legacyModel = true
    @Volatile
    private var sessionReady = false

    /** Audio heard while reconnecting, sent once the session is back (capture thread only). */
    private val backlog = ArrayDeque<ByteArray>()
    private var backlogBytes = 0
    private var setupFailures = 0
    private var targetLanguage = "ar"
    private var output = OutputMode.BOTH
    /** Lower the original audio while dubbing. Always on. */
    private val autoDuck = true
    private var retryDelayMs = 300L

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(arabic(newBase))
    }

    override fun onCreate() {
        super.onCreate()
        store = SettingsStore(this)
        pool = ApiKeyPool(store)
        transcriptStore = TranscriptStore(this)
        transcripts = TranscriptSession(transcriptStore)
        speech = SpeechLanguage()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopAll()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_TOGGLE_MUTE) {
            toggleMute()
            if (!running) stopSelf()
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY

        AppState.reset()
        backlog.clear()
        backlogBytes = 0
        sessionReady = false
        legacyModel = store.useOldModel
        setupFailures = 0
        AppState.legacyModel = false
        // Each activation starts a fresh transcript history.
        transcripts.reset()
        transcriptStore.clear()
        AppState.connection = "connecting"
        createChannel()
        // Must run promptly after the service starts (Android 14+ rule), even if we exit early.
        startForeground(
            NOTIF_ID,
            buildNotification(connected = false),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        )

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val data = readDataExtra(intent)
        if (resultCode != Activity.RESULT_OK || data == null) {
            fail("screen capture denied")
            return START_NOT_STICKY
        }

        targetLanguage = store.targetLanguage
        output = store.output
        keepCodes = store.keepLanguages.toList()
        speechKept = false
        lastDetectLen = 0

        if (store.geminiKeys.isEmpty()) {
            fail("api key missing")
            return START_NOT_STICKY
        }

        val proj = getSystemService(MediaProjectionManager::class.java)
            .getMediaProjection(resultCode, data)
        projection = proj
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopAll()
            }
        }, null)

        running = true
        dub = DubPlayer(this, autoDuck, DUB_QUEUE_LIMIT)
        if (output != OutputMode.DUB && Settings.canDrawOverlays(this)) {
            overlay = SubtitleOverlay(this, targetLanguage).also { it.show() }
        }
        connectLive()
        startCapture(proj)
        return START_NOT_STICKY
    }

    private fun toggleMute() {
        store.dubMuted = !store.dubMuted
        if (!running) return
        if (store.dubMuted) dub?.silence()
        updateNotification(connected = AppState.connection == "ready")
    }

    // region Engine

    private fun connectLive() {
        if (!running) return
        main.removeCallbacks(reconnectTask)
        client?.stop()
        client = null

        val key = pool.current()
        if (key == null) {
            // Every key is cooling down. Try again when the first one is usable.
            AppState.connection = "waiting_keys"
            main.postDelayed(reconnectTask, pool.waitMs().coerceAtLeast(1000L))
            return
        }

        activeKey = key
        sessionReady = false
        AppState.connection = "connecting"
        client = GeminiLiveClient(
            key, targetLanguage, store.dubVoice, store.dubStyle, legacyModel, this
        ).also { it.connect() }
    }

    override fun onReady() {
        sessionReady = true
        setupFailures = 0
        retryDelayMs = 300L
        AppState.connection = "ready"
        updateNotification(connected = true)
    }

    override fun onDubAudio(pcm24k: ByteArray) {
        AppState.dubChunks++
        if (output != OutputMode.SUBS && !speechKept && !store.dubMuted) dub?.play(pcm24k)
    }

    override fun onInterrupted() {
        dub?.clear()
    }

    override fun onTranscript(source: Boolean, text: String, finished: Boolean) {
        if (source) transcripts.onSource(text, finished) else transcripts.onTranslated(text, finished)
        // A new sentence may be in another language: never carry the "kept" state over to it.
        if (source && finished) main.post { speechKept = false }
        if (source && keepCodes.any { !it.equals(targetLanguage, ignoreCase = true) }) maybeDetectLanguage(transcripts.currentSource(), finished)
        if (text.isBlank()) return
        if (speechKept) {
            overlay?.clear()
            return
        }
        overlay?.append(source, text)
    }

    /** Checks the spoken language now and then while a sentence grows. */
    private fun maybeDetectLanguage(current: String, finished: Boolean) {
        val len = current.length
        if (len < lastDetectLen) lastDetectLen = 0 // a new sentence started
        if (len < MIN_DETECT_CHARS) return
        if (!finished && len - lastDetectLen < DETECT_STEP_CHARS) return
        lastDetectLen = len
        main.post {
            speech.identify(current) { code -> speechKept = isKept(code) }
        }
    }

    private fun isKept(code: String): Boolean {
        val base = code.substringBefore('-').lowercase()
        if (base == "und") return false
        return keepCodes.any { it.substringBefore('-').equals(base, ignoreCase = true) }
    }

    override fun onClosed(reason: String, kind: FailureKind) {
        Log.w(TAG, "Session closed: $reason ($kind)")
        sessionReady = false
        if (!running) return
        // The new model never accepted the session: after two refusals, use the old one.
        val text = reason.lowercase()
        // A dropped or missing internet connection is not the model refusing us.
        val offline = listOf("resolve", "connect", "timeout", "timed out", "abort", "unreachable", "reset")
            .any { text.contains(it) }
        val refused = !offline && (kind == FailureKind.NETWORK || kind == FailureKind.AUTH)
        if (!legacyModel && !sessionReady && refused && ++setupFailures >= 2) {
            legacyModel = true
            AppState.legacyModel = true
            activeKey?.let { pool.markExhausted(it, 0L) }
            main.postDelayed(reconnectTask, 300L)
            return
        }
        if (!legacyModel && !sessionReady && refused) {
            main.postDelayed(reconnectTask, 1000L)
            return
        }
        when (kind) {
            FailureKind.QUOTA -> {
                markActiveKey(COOLDOWN_QUOTA_MS)
                switchKeySoon()
            }
            FailureKind.AUTH -> {
                markActiveKey(COOLDOWN_AUTH_MS)
                switchKeySoon()
            }
            FailureKind.RECONNECT -> main.post(reconnectTask)
            FailureKind.NETWORK -> {
                AppState.connection = "reconnecting"
                main.postDelayed(reconnectTask, retryDelayMs)
                retryDelayMs = (retryDelayMs * 2).coerceAtMost(2_000L)
            }
        }
    }

    private fun markActiveKey(durationMs: Long) {
        activeKey?.let { pool.markExhausted(it, durationMs) }
    }

    private fun switchKeySoon() {
        retryDelayMs = 300L
        main.postDelayed(reconnectTask, 300L)
    }

    // endregion

    // region Capture

    private fun startCapture(proj: MediaProjection) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            fail("microphone permission missing")
            return
        }
        try {
            val config = AudioPlaybackCaptureConfiguration.Builder(proj)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(CAPTURE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()

            val minBuf = AudioRecord.getMinBufferSize(
                CAPTURE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT
            )
            val record = AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(config)
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBuf * 2)
                .build()

            audioRecord = record
            record.startRecording()
            captureThread = Thread({ captureLoop(record, minBuf) }, "ucdub-capture").apply { start() }
        } catch (e: Exception) {
            Log.e(TAG, "Capture failed to start", e)
            fail("capture failed: ${e.message}")
        }
    }

    private fun deliver(chunk: ByteArray) {
        val live = client
        if (live == null || !sessionReady) {
            backlog.addLast(chunk.copyOf())
            backlogBytes += chunk.size
            while (backlogBytes > MAX_BACKLOG_BYTES) backlogBytes -= backlog.removeFirst().size
            return
        }
        while (backlog.isNotEmpty()) {
            live.sendAudio(backlog.removeFirst())
            AppState.sentChunks++
        }
        backlogBytes = 0
        live.sendAudio(chunk)
        AppState.sentChunks++
    }

    private fun captureLoop(record: AudioRecord, bufSize: Int) {
        // Send small pieces (at most 40 ms of 48 kHz stereo) so speech reaches the model sooner.
        val buffer = ByteArray(minOf(bufSize, CAPTURE_RATE * 4 / 25))
        try {
            while (running) {
                val read = record.read(buffer, 0, buffer.size)
                if (read < 0) break
                if (read == 0) continue
                AppState.peak = peakOf(buffer, read)
                val chunk = downsampler.process(buffer, read)
                if (chunk.isNotEmpty()) {
                    deliver(chunk)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Capture loop stopped", e)
        }
    }

    // endregion

    private fun fail(reason: String) {
        Log.w(TAG, "Failed: $reason")
        stopAll(reason)
    }

    private fun stopAll(finalState: String = "stopped") {
        running = false
        main.removeCallbacks(reconnectTask)
        captureThread?.interrupt()
        captureThread = null
        try {
            audioRecord?.stop()
        } catch (_: IllegalStateException) {
        }
        audioRecord?.release()
        audioRecord = null
        client?.stop()
        client = null
        dub?.release()
        dub = null
        transcripts.flush()
        overlay?.hide()
        overlay = null
        projection?.stop()
        projection = null
        AppState.connection = finalState
        AppState.peak = 0
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        overlay?.onScreenChanged()
    }

    override fun onDestroy() {
        stopAll()
        speech.close()
        super.onDestroy()
    }

    private fun readDataExtra(intent: Intent?): Intent? {
        return if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra<Intent>(EXTRA_DATA)
        }
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(connected: Boolean): Notification {
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, CaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val muteIntent = PendingIntent.getService(
            this, 2,
            Intent(this, CaptureService::class.java).setAction(ACTION_TOGGLE_MUTE),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(
                getString(if (connected) R.string.notif_connected else R.string.notif_connecting)
            )
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .addAction(
                android.R.drawable.ic_lock_silent_mode,
                getString(if (store.dubMuted) R.string.unmute_dub else R.string.mute_dub),
                muteIntent
            )
            .addAction(android.R.drawable.ic_media_pause, getString(R.string.stop), stopIntent)
            .build()
    }

    private fun updateNotification(connected: Boolean) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIF_ID, buildNotification(connected))
    }

    companion object {
        const val ACTION_STOP = "com.uciran.ucdub.STOP"
        const val ACTION_TOGGLE_MUTE = "com.uciran.ucdub.TOGGLE_MUTE"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        private const val CHANNEL_ID = "capture"
        private const val NOTIF_ID = 1
        private const val CAPTURE_RATE = 48000
        /** About 5 seconds of 16 kHz mono PCM16. */
        private const val MAX_BACKLOG_BYTES = 160_000
        private const val DUB_QUEUE_LIMIT = 50
        private const val MIN_DETECT_CHARS = 12
        private const val DETECT_STEP_CHARS = 20
        private const val COOLDOWN_QUOTA_MS = 60 * 60 * 1000L
        private const val COOLDOWN_AUTH_MS = 24 * 60 * 60 * 1000L
        private const val TAG = "UCDub"

        /** Loudest absolute sample value in a PCM16 buffer. */
        fun peakOf(buf: ByteArray, len: Int): Int {
            var peak = 0
            var i = 0
            while (i + 1 < len) {
                val sample = (buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xff)
                val a = if (sample < 0) -sample else sample
                if (a > peak) peak = a
                i += 2
            }
            return peak
        }
    }
}
