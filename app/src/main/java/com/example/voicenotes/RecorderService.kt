package com.example.voicenotes

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.MediaStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RecorderService : Service() {

    companion object {
        const val ACTION_START = "com.example.voicenotes.START"
        const val ACTION_TOGGLE = "com.example.voicenotes.TOGGLE"
        const val DIR = "Music/VoiceNotes"
        private const val CHANNEL = "voicenotes"
        private const val NOTIF_ID = 1

        @Volatile var running = false
        @Volatile var recording = false
        @Volatile private var instance: RecorderService? = null
        @Volatile var screenOffAt = 0L
        @Volatile var screenOnAt = 0L
        var onChange: (() -> Unit)? = null

        /** از سرویس دسترسی‌پذیری صدا زده می‌شود. اگر دستیار فعال نباشد false برمی‌گرداند. */
        fun hotKey(src: String): Boolean {
            val s = instance ?: return false
            s.handleKey(src)
            return true
        }
    }

    private val main = Handler(Looper.getMainLooper())
    // کارهای سنگین ضبط روی ترد جدا انجام می‌شود تا ترد اصلی (و دریافت کلیدها) قفل نشود
    private val worker = HandlerThread("rec-worker").apply { start() }
    private val bg = Handler(worker.looper)
    private val recLock = Any()
    @Volatile private var trigger = ""
    private var wakeLock: PowerManager.WakeLock? = null

    // تشخیصی: هر ۵ ثانیه با صفحه خاموش یک خط در لاگ می‌نویسد
    private val heartbeat = object : Runnable {
        override fun run() {
            if (!keyCapture) return
            val slept = (SystemClock.elapsedRealtime() - SystemClock.uptimeMillis()) / 1000
            val locked = getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked
            Logger.log("HB", "alive, cpuSleptTotal=${slept}s locked=$locked")
            bg.postDelayed(this, 5000)
        }
    }
    private var recorder: MediaRecorder? = null
    private var pfd: ParcelFileDescriptor? = null
    private var uri: Uri? = null
    private var session: MediaSession? = null
    private var track: AudioTrack? = null
    @Volatile private var keyCapture = false
    private var lastKey = 0L

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenOffAt = SystemClock.elapsedRealtime()
                    val locked = getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked
                    Logger.log("SCREEN", "OFF (recording=$recording, locked=$locked) -> volume key capture ON")
                    enableKeyCapture()
                }
                Intent.ACTION_SCREEN_ON -> {
                    screenOnAt = SystemClock.elapsedRealtime()
                    val secs = if (screenOffAt > 0) (SystemClock.elapsedRealtime() - screenOffAt) / 1000 else -1
                    Logger.log("SCREEN", "ON after ${secs}s off (recording=$recording) -> volume key capture OFF")
                    disableKeyCapture()
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Logger.init(this)
        running = true
        instance = this
        val ch = NotificationChannel(CHANNEL, "دستیار صوتی", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(screenReceiver, filter)
        }
        if (!getSystemService(PowerManager::class.java).isInteractive) {
            screenOffAt = SystemClock.elapsedRealtime()
            enableKeyCapture()
        }
        Logger.log("SERVICE", "created")
        notifyChange()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!startFg(recording)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_TOGGLE) bg.post { toggle("ui-button") }
        return START_STICKY
    }

    override fun onDestroy() {
        synchronized(recLock) { if (recording) { trigger = "service destroyed"; stopRec() } }
        worker.quitSafely()
        disableKeyCapture()
        try { unregisterReceiver(screenReceiver) } catch (_: Exception) {}
        running = false
        instance = null
        Logger.log("SERVICE", "destroyed")
        notifyChange()
        super.onDestroy()
    }

    // ---------- اعلان سرویس ----------
    private fun startFg(rec: Boolean): Boolean {
        return try {
            val pi = PendingIntent.getActivity(
                this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
            )
            val n = Notification.Builder(this, CHANNEL)
                .setContentTitle("دستیار صوتی")
                .setContentText(if (rec) "در حال ضبط…" else "آماده است (با خاموش بودن صفحه، دکمه ولوم = ضبط)")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setOngoing(true)
                .setContentIntent(pi)
                .build()
            startForeground(
                NOTIF_ID, n,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
            true
        } catch (e: Exception) {
            Logger.log("ERROR", "startForeground failed: ${e.message}")
            false
        }
    }

    // ---------- گرفتن دکمه‌های ولوم وقتی صفحه خاموش است ----------
    @Synchronized
    private fun enableKeyCapture() {
        if (keyCapture) return
        try {
            keyCapture = true
            val keepAwake = getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean("keep_awake", false)
            if (keepAwake) {
                try {
                    val wl = getSystemService(PowerManager::class.java)
                        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "voicenotes:keys")
                    wl.setReferenceCounted(false)
                    wl.acquire()
                    wakeLock = wl
                    Logger.log("SCREEN", "wake lock acquired (CPU stays awake)")
                } catch (e: Exception) {
                    Logger.log("ERROR", "wake lock: ${e.message}")
                }
            } else {
                Logger.log("SCREEN", "keep_awake is OFF (CPU may sleep)")
            }
            val s = MediaSession(this, "VoiceNotesKeys")
            s.setPlaybackState(
                PlaybackState.Builder().setState(PlaybackState.STATE_PLAYING, 0L, 1f).build()
            )
            s.setPlaybackToRemote(object : VolumeProvider(VOLUME_CONTROL_RELATIVE, 100, 50) {
                override fun onAdjustVolume(direction: Int) {
                    onVolumeKey(direction)
                }
            })
            s.isActive = true
            session = s

            // یک صدای کاملاً بی‌صدا، تا سیستم دکمه‌های ولوم را به برنامه بدهد
            val rate = 8000
            val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val t = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(min * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            t.play()
            track = t
            Logger.log("SCREEN", "media session active=${s.isActive}, silent track playState=${t.playState}")
            bg.postDelayed(heartbeat, 5000)
            Thread {
                val buf = ShortArray(1024)
                try {
                    while (keyCapture) {
                        if (t.write(buf, 0, buf.size) < 0) break
                    }
                } catch (_: Exception) {}
            }.start()
        } catch (e: Exception) {
            Logger.log("ERROR", "enableKeyCapture: ${e.message}")
        }
    }

    @Synchronized
    private fun disableKeyCapture() {
        if (!keyCapture) return
        keyCapture = false
        bg.removeCallbacks(heartbeat)
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        wakeLock = null
        try { track?.stop() } catch (_: Exception) {}
        try { track?.release() } catch (_: Exception) {}
        track = null
        try { session?.isActive = false } catch (_: Exception) {}
        try { session?.release() } catch (_: Exception) {}
        session = null
    }

    private fun onVolumeKey(direction: Int) {
        if (direction == 0) return
        handleKey("media-session")
    }

    fun handleKey(src: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastKey < 400) {
            Logger.log("KEY", "volume key ($src) ignored: too close to previous (${now - lastKey} ms)")
            return
        }
        lastKey = now
        Logger.log("KEY", "volume key ($src)")
        bg.post { toggle("volume-key/$src") }
    }

    // ---------- ضبط ----------
    private fun toggle(src: String) {
        val t0 = SystemClock.elapsedRealtime()
        val screen = if (getSystemService(PowerManager::class.java).isInteractive) "ON" else "OFF"
        synchronized(recLock) {
            trigger = "$src, screen=$screen"
            if (recording) stopRec() else startRec()
        }
        Logger.log("REC", "toggle finished in ${SystemClock.elapsedRealtime() - t0} ms")
    }

    @Suppress("DEPRECATION")
    private fun startRec() {
        if (recording) return
        try {
            val name = "note_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, "$name.m4a")
                put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4")
                put(MediaStore.Audio.Media.RELATIVE_PATH, DIR)
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            val u = contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("cannot create file")
            val p = contentResolver.openFileDescriptor(u, "w")
                ?: throw IllegalStateException("cannot open file")
            val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()
            try {
                r.setAudioSource(MediaRecorder.AudioSource.MIC)
                r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                r.setAudioSamplingRate(44100)
                r.setAudioEncodingBitRate(64000)
                r.setOutputFile(p.fileDescriptor)
                r.prepare()
                r.start()
            } catch (e: Exception) {
                try { r.release() } catch (_: Exception) {}
                try { p.close() } catch (_: Exception) {}
                contentResolver.delete(u, null, null)
                throw e
            }
            recorder = r
            pfd = p
            uri = u
            recording = true
            Logger.log("REC", "STARTED: $name.m4a [by $trigger]")
            vibrate(1)
            startFg(true)
            notifyChange()
        } catch (e: Exception) {
            recording = false
            Logger.log("ERROR", "startRec: ${e.javaClass.simpleName}: ${e.message}")
            vibrate(3)
            notifyChange()
        }
    }

    private fun stopRec() {
        val r = recorder ?: return
        var ok = true
        try {
            r.stop()
        } catch (e: RuntimeException) {
            ok = false
            Logger.log("ERROR", "stop failed (too short?): ${e.message}")
        }
        try { r.release() } catch (_: Exception) {}
        recorder = null
        try { pfd?.close() } catch (_: Exception) {}
        pfd = null
        val u = uri
        uri = null
        if (u != null) {
            try {
                if (ok) {
                    val v = ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }
                    contentResolver.update(u, v, null, null)
                } else {
                    contentResolver.delete(u, null, null)
                }
            } catch (e: Exception) {
                Logger.log("ERROR", "finalize file: ${e.message}")
            }
        }
        recording = false
        Logger.log("REC", (if (ok) "STOPPED and saved" else "STOPPED, file discarded") + " [by $trigger]")
        vibrate(2)
        startFg(false)
        notifyChange()
    }

    @Suppress("DEPRECATION")
    private fun vibrate(times: Int) {
        try {
            val v = getSystemService(Vibrator::class.java)
            val pattern = when (times) {
                1 -> longArrayOf(0, 200)
                2 -> longArrayOf(0, 100, 100, 100)
                else -> longArrayOf(0, 100, 80, 100, 80, 100)
            }
            v.vibrate(VibrationEffect.createWaveform(pattern, -1))
        } catch (_: Exception) {}
    }

    private fun notifyChange() {
        main.post { onChange?.invoke() }
    }
}
