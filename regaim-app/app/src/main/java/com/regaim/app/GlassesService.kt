package com.regaim.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.meta.wearable.dat.camera.Camera
import com.meta.wearable.dat.camera.Stream
import com.meta.wearable.dat.camera.addCamera
import com.meta.wearable.dat.camera.photo.types.PhotoQuality
import com.meta.wearable.dat.camera.photo.types.PhotoResolution
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.VideoQuality
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.session.DeviceSessionState
import com.meta.wearable.dat.inputs.addInputs
import com.meta.wearable.dat.inputs.removeInputs
import com.meta.wearable.dat.inputs.types.CapturePressType
import com.meta.wearable.dat.inputs.types.InputEvent
import com.meta.wearable.dat.inputs.types.InputSource
import com.meta.wearable.dat.inputs.types.InputsConfiguration
import com.meta.wearable.dat.speech.Speech
import com.meta.wearable.dat.speech.SpeechConfiguration
import com.meta.wearable.dat.speech.addSpeech
import com.meta.wearable.dat.speech.removeSpeech
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Keeps the glasses' video running in the background (screen off, other apps open) so a moment can be saved at any
 * time: 15 s before and 15 s after, from the glasses' capture button, the spoken "save moment", the notification or
 * the screen. Everything opened on the glasses is closed when it stops, so Meta AI can import again.
 */
class GlassesService : Service() {
    companion object {
        private const val CHANNEL = "glasses"
        private const val ID = 7311
        private const val ACT_START = "start"
        private const val ACT_MOMENT = "moment"
        private const val ACT_PHOTO = "photo"
        private const val ACT_STOP = "stop"
        private const val EXTRA_SOUND = "sound"
        private const val EXTRA_AUDIO = "audio_only"

        @Volatile var running = false; private set
        @Volatile var status = ""; private set
        @Volatile var preview: Bitmap? = null; private set
        /** Plain words for the screen: what's happening now, and the last thing that happened. */
        @Volatile var headline = ""; private set
        @Volatile var lastEvent = ""; private set
        @Volatile var momentsSaved = 0; private set

        fun start(ctx: Context, sound: Boolean, audioOnly: Boolean = false) =
            androidx.core.content.ContextCompat.startForegroundService(ctx, Intent(ctx, GlassesService::class.java).setAction(ACT_START).putExtra(EXTRA_SOUND, sound).putExtra(EXTRA_AUDIO, audioOnly))
        @Volatile var audioMode = false; private set
        /** Moments saved as sound only (to mark them 🎙). */
        fun audioIds(ctx: Context): Set<String> =
            (ctx.getSharedPreferences("glasses", Context.MODE_PRIVATE).getString("audio_ids", "") ?: "").split(',').filter { it.isNotBlank() }.toSet()
        private fun rememberAudio(ctx: Context, id: String) {
            val p = ctx.getSharedPreferences("glasses", Context.MODE_PRIVATE)
            p.edit().putString("audio_ids", (listOf(id) + audioIds(ctx)).take(500).joinToString(",")).apply()
        }
        fun moment(ctx: Context) { if (running) ctx.startService(Intent(ctx, GlassesService::class.java).setAction(ACT_MOMENT)) }
        fun photo(ctx: Context) { if (running) ctx.startService(Intent(ctx, GlassesService::class.java).setAction(ACT_PHOTO)) }
        /** The moments saved from the glasses, newest first (ids in the timeline). */
        fun savedIds(ctx: Context): List<String> =
            (ctx.getSharedPreferences("glasses", Context.MODE_PRIVATE).getString("ids", "") ?: "").split(',').filter { it.isNotBlank() }
        private fun remember(ctx: Context, id: String) {
            val p = ctx.getSharedPreferences("glasses", Context.MODE_PRIVATE)
            p.edit().putString("ids", (listOf(id) + savedIds(ctx).filter { it != id }).take(500).joinToString(",")).apply()
        }
        fun stop(ctx: Context) { if (running) ctx.startService(Intent(ctx, GlassesService::class.java).setAction(ACT_STOP)) }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var session: DeviceSession? = null
    private var camera: Camera? = null
    private var stream: Stream? = null
    private var speech: Speech? = null
    private var wake: PowerManager.WakeLock? = null
    private var buffer = GlassesBuffer()
    private var withSound = true
    @Volatile private var ready = false
    @Volatile private var saving = false
    @Volatile private var moments = 0
    @Volatile private var info = ""
    @Volatile private var trigger = ""
    @Volatile private var heard = ""
    @Volatile private var lastVoice = 0L
    private var t0 = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACT_MOMENT -> { saveMoment(); return START_NOT_STICKY }
            ACT_PHOTO -> { photo(); return START_NOT_STICKY }
            ACT_STOP -> { stopSelf(); return START_NOT_STICKY }
        }
        if (running) return START_NOT_STICKY
        withSound = intent?.getBooleanExtra(EXTRA_SOUND, true) ?: true
        audioMode = intent?.getBooleanExtra(EXTRA_AUDIO, false) ?: false
        headline = L.t("מתחבר למשקפיים...", "Connecting to the glasses..."); lastEvent = ""; moments = 0; momentsSaved = 0; preview = null
        try {
            var type = 0
            if (Build.VERSION.SDK_INT >= 29) {
                type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                if ((withSound || audioMode) && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                    type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            ServiceCompat.startForeground(this, ID, notification(), type)
        } catch (e: Exception) { status = "service: ${e.message}"; stopSelf(); return START_NOT_STICKY }
        running = true
        wake = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "moments:glasses").apply { setReferenceCounted(false); acquire(3 * 60 * 60 * 1000L) }
        if (audioMode) beginAudio() else begin()
        return START_NOT_STICKY
    }

    private fun notification(): android.app.Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm?.createNotificationChannel(NotificationChannel(CHANNEL, L.t("משקפיים", "Glasses"), NotificationManager.IMPORTANCE_LOW))
        fun pi(act: String, code: Int) = PendingIntent.getService(this, code, Intent(this, GlassesService::class.java).setAction(act), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val open = PendingIntent.getActivity(this, 0, Intent(this, GlassesActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle(if (audioMode) L.t("🎙 מצב רגעים קוליים פועל", "🎙 Voice-moment mode is on") else L.t("🕶 המשקפיים מוכנים לתפוס רגע", "🕶 The glasses are ready to catch a moment"))
            .setContentText(if (audioMode) (audio?.recordedMs()?.let { L.t("מקליט ${it / 60000} דק'", "Recording ${it / 60000} min") } ?: "") else if (moments > 0) L.t("נשמרו $moments רגעים", "$moments moments saved") else L.t("כפתור הצילום במשקפיים או \"save moment\"", "The glasses' capture button or \"save moment\""))
            .setContentIntent(open)
            .apply { if (!audioMode) addAction(0, L.t("⭐ שמור רגע", "⭐ Save moment"), pi(ACT_MOMENT, 1)) }
            .addAction(0, if (audioMode) L.t("⏹ סיים ושמור", "⏹ Finish and save") else L.t("⏹ עצירה", "⏹ Stop"), pi(ACT_STOP, 2))
            .setOngoing(true).setOnlyAlertOnce(true).build()
    }

    private fun refreshNotification() {
        try { getSystemService(NotificationManager::class.java)?.notify(ID, notification()) } catch (_: Exception) {}
    }

    private fun begin() = scope.launch {
        var lastErr = ""
        try {
            status = L.t("מתחבר למשקפיים...", "Connecting to the glasses...")
            val s = Wearables.createSession(AutoDeviceSelector()).getOrElse { throw IllegalStateException(it.message) }
            session = s
            launch { try { s.errors.collect { lastErr = it.toString() } } catch (_: Throwable) {} }
            launch { try { s.state.collect { st -> if (ready && st == DeviceSessionState.STOPPED) { status = L.t("המשקפיים התנתקו.", "The glasses disconnected.") + (if (lastErr.isNotEmpty()) " $lastErr" else ""); stopSelf() } } } catch (_: Throwable) {} }
            s.start()
            var tries = 0
            while (tries++ < 60 && s.state.value != DeviceSessionState.STARTED && s.state.value != DeviceSessionState.STOPPED) delay(250)
            if (s.state.value != DeviceSessionState.STARTED) throw IllegalStateException("session ${s.state.value}" + if (lastErr.isNotEmpty()) "\n$lastErr" else "")
            val cfg = if (withSound) StreamConfiguration(audioCodec = com.meta.wearable.dat.camera.types.AudioCodec.PCM(com.meta.wearable.dat.camera.types.AudioSampleRate.RATE_48000, 1), videoQuality = VideoQuality.HIGH, frameRate = 30, compressVideo = true)
                else StreamConfiguration(videoQuality = VideoQuality.HIGH, frameRate = 30, compressVideo = true)
            val cam = s.addCamera(cfg).getOrElse { throw IllegalStateException(it.message) }
            camera = cam
            val st = cam.stream
            stream = st
            st.start().getOrElse { throw IllegalStateException(it.message) }
            ready = true
            t0 = System.currentTimeMillis()
            var frames = 0L
            buffer = GlassesBuffer()
            launch { try { st.audioStream.collect { a -> buffer.pushAudio(a.buffer, a.presentationTimeUs) } } catch (_: Throwable) {} }
            launch { try { st.videoStream.collect { f -> buffer.push(f.buffer, f.width, f.height, f.presentationTimeUs, f.isCodecConfig); frames++ } } catch (_: Throwable) {} }
            launch { try { st.errorStream.collect { e -> info = "stream: $e"
                if (e.toString().let { it.contains("BATTERY") || it.contains("THERMAL") || it.contains("HINGE") || it.contains("CRITICAL") }) {
                    status = L.t("נעצר: ", "Stopped: ") + e; stopSelf()
                }
            } } catch (_: Throwable) {} }
            // Sharp photos come from the camera's full-resolution capture.
            try {
                val ph = cam.photo
                launch { try { ph.photoStream.collect { d -> onSharpPhoto(d.imageData) } } catch (_: Throwable) {} }
                launch { try { ph.errors.collect { e -> info = "photo: $e" } } catch (_: Throwable) {} }
            } catch (e: Throwable) { info = "photo setup: ${e.message}" }
            // The capture button: short press saves a moment, hold takes a sharp photo.
            try {
                val inp = s.addInputs(InputsConfiguration(setOf(InputSource.CAPTURE_BUTTON), false)).getOrElse { throw IllegalStateException(it.message) }
                launch { try { inp.events.collect { ev ->
                    if (ev is InputEvent.Capture) {
                        trigger = L.t("🔘 כפתור: ", "🔘 Button: ") + ev.pressType
                        if (ev.pressType == CapturePressType.HOLD) photo() else saveMoment()
                    }
                } } catch (_: Throwable) {} }
            } catch (e: Throwable) { trigger = "button: ${e.message}" }
            // Speech: "save moment" / "שמור רגע".
            try {
                val sp = s.addSpeech(SpeechConfiguration()).getOrElse { throw IllegalStateException(it.message) }
                speech = sp
                sp.start().getOrElse { throw IllegalStateException(it.message) }
                launch { try { sp.transcriptions.collect { t ->
                    val text = t?.text ?: return@collect
                    if (text.isNotBlank()) heard = text
                    if (isSaveCommand(text)) {
                        val now = System.currentTimeMillis()
                        if (now - lastVoice > 8000) { lastVoice = now; trigger = L.t("🗣 נשמע: ", "🗣 Heard: ") + text; saveMoment() }
                    }
                } } catch (_: Throwable) {} }
            } catch (e: Throwable) { heard = "speech: ${e.message}" }
            while (running) {
                momentsSaved = moments
                lastEvent = info
                headline = if (frames > 0) L.t("🟢 מוכן לתפוס רגעים", "🟢 Ready to catch moments") else L.t("מתחבר למשקפיים...", "Connecting to the glasses...")
                val sec = (System.currentTimeMillis() - t0) / 1000
                status = L.t("🟢 פועל ברקע", "🟢 Running in the background") + " · ${sec / 60}:${"%02d".format(sec % 60)} · " +
                    L.t("רגעים: ", "moments: ") + moments + "\n" + (if (frames > 0) "${buffer.width}x${buffer.height}" else L.t("ממתין לווידאו...", "waiting for video...")) +
                    (if (withSound) L.t(" · עם קול", " · with sound") else L.t(" · בלי קול", " · no sound")) +
                    (if (info.isNotEmpty()) "\n$info" else "") + (if (trigger.isNotEmpty()) "\n$trigger" else "") +
                    (if (heard.isNotEmpty()) "\n" + L.t("שמעתי: ", "Heard: ") + heard.take(80) else "")
                delay(1000)
            }
        } catch (e: Throwable) {
            headline = L.t("⚠️ לא הצלחתי להתחבר למשקפיים", "⚠️ Couldn't connect to the glasses")
            lastEvent = friendly(e.message + " " + lastErr)
            status = "start: ${e.message}" + (if (lastErr.isNotEmpty() && e.message?.contains(lastErr) != true) "\nerror: $lastErr" else "")
            stopSelf()
        }
    }

    private fun friendly(err: String): String = when {
        err.contains("already exists", true) -> L.t("חיבור ישן נשאר פתוח. סגרו את האפליקציה לגמרי ונסו שוב.", "An old connection is still open. Close the app completely and try again.")
        err.contains("UPDATE_REQUIRED") -> L.t("המשקפיים צריכים רגע להתעדכן. כבו והדליקו אותם ונסו שוב בעוד כמה דקות.", "The glasses need a moment to update. Turn them off and on and try again in a few minutes.")
        err.contains("NO_ELIGIBLE", true) || err.contains("No eligible", true) -> L.t("המשקפיים לא מחוברים. ודאו שהם פתוחים ומחוברים ב-Meta AI.", "The glasses aren't connected. Make sure they're open and connected in Meta AI.")
        else -> err.trim()
    }

    private var audio: GlassesAudio? = null

    /** Sound only: the glasses as a Bluetooth microphone; the camera stays off. */
    private fun beginAudio() = scope.launch {
        try {
            val a = GlassesAudio(applicationContext)
            withContext(Dispatchers.IO) { a.start() }
            audio = a
            recFile = java.io.File(cacheDir, "conversation_${System.currentTimeMillis()}.mp4")
            a.startRecording(recFile!!)
            ready = true
            t0 = System.currentTimeMillis()
            while (running) {
                val sec = a.recordedMs() / 1000
                val clock = "${sec / 3600}:${"%02d".format(sec / 60 % 60)}:${"%02d".format(sec % 60)}".removePrefix("0:")
                headline = L.t("🔴 מקליט · ", "🔴 Recording · ") + clock
                lastEvent = L.t("מקליט דרך ", "Recording through ") + a.source
                status = "audio · $clock · " + a.source
                if (sec % 5 == 0L) refreshNotification()
                delay(1000)
            }
        } catch (e: Throwable) {
            headline = L.t("⚠️ לא הצלחתי להפעיל הקלטה", "⚠️ Couldn't start recording")
            lastEvent = e.message ?: ""
            status = "start: ${e.message}"
            stopSelf()
        }
    }

    private var recFile: java.io.File? = null

    /** Ends the recording and saves it to the timeline (on a background thread). */
    private fun finishAudio() {
        val a = audio ?: return
        val f = recFile ?: return
        audio = null; recFile = null
        Thread {
            try {
                val ms = a.finishRecording()
                a.stop()
                if (ms >= 1000) {
                    val m = NewMemory.video(applicationContext, f)
                    remember(applicationContext, m.id); rememberAudio(applicationContext, m.id)
                    lastEvent = L.t("✅ ההקלטה נשמרה (${ms / 60000} דק' ${ms / 1000 % 60} שנ').", "✅ Recording saved (${ms / 60000} min ${ms / 1000 % 60} s).")
                } else { f.delete(); lastEvent = L.t("ההקלטה הייתה קצרה מדי ולא נשמרה.", "The recording was too short and wasn't saved.") }
            } catch (e: Throwable) { lastEvent = "save: ${e.message}" }
            headline = L.t("⚪ כבוי", "⚪ Off")
        }.start()
    }

    private fun saveAudioMoment(a: GlassesAudio) {
        if (saving) return
        saving = true
        val tap = a.position()
        info = L.t("🎙 רגע נתפס! מקליט עוד 15 שניות...", "🎙 Moment caught! Recording 15 more seconds...")
        scope.launch {
            try {
                val file = java.io.File(cacheDir, "voice_moment_${System.currentTimeMillis()}.mp4")
                val ms = withContext(Dispatchers.IO) {
                    val d = a.saveMoment(tap, 15, 15, file) { running }
                    val m = NewMemory.video(applicationContext, file)
                    remember(applicationContext, m.id); rememberAudio(applicationContext, m.id)
                    d
                }
                moments++
                info = L.t("✅ נשמר רגע קולי של ${ms / 1000} שניות.", "✅ Saved a ${ms / 1000}-second voice moment.")
                refreshNotification()
            } catch (e: Throwable) { info = "moment: ${e.message}" } finally { saving = false }
        }
    }

    private fun isSaveCommand(t: String): Boolean {
        val x = t.lowercase().replace(Regex("[^a-z֐-׿ ]"), " ").replace(Regex("\\s+"), " ")
        return listOf("save moment", "save the moment", "save a moment", "save this moment", "שמור רגע", "תשמור רגע", "שמור את הרגע", "תשמור את הרגע").any { x.contains(it) }
    }

    /** 15 s before and 15 s after, from the running video, into the timeline. */
    private fun saveMoment() {
        if (audioMode) return
        if (!ready || stream == null) return
        if (saving) return
        val b = buffer
        val tap = b.latestPts()
        if (tap < 0) return
        saving = true
        info = L.t("⭐ רגע נתפס! מקליט עוד 15 שניות...", "⭐ Moment caught! Recording 15 more seconds...")
        val st = stream
        scope.launch {
            try {
                var waited = 0
                while (b.latestPts() < tap + 15_000_000L && waited++ < 100 && stream === st) delay(250)
                val file = java.io.File(cacheDir, "glasses_moment_${System.currentTimeMillis()}.mp4")
                val ms = withContext(Dispatchers.IO) {
                    val d = b.save(tap - 15_000_000L, tap + 15_000_000L, file)
                    remember(applicationContext, NewMemory.video(applicationContext, file).id)
                    d
                }
                moments++
                info = L.t("✅ נשמר רגע של ${ms / 1000} שניות.", "✅ Saved a ${ms / 1000}-second moment.")
                refreshNotification()
            } catch (e: Throwable) { info = "moment: ${e.message}" } finally { saving = false }
        }
    }

    private fun photo() {
        val cam = camera ?: return
        try { info = L.t("📷 מצלם באיכות מלאה...", "📷 Taking a full-quality photo..."); cam.photo.capturePhoto(PhotoResolution.FULL, PhotoQuality.HIGH) }
        catch (e: Throwable) { info = "photo: ${e.message}" }
    }

    private fun onSharpPhoto(bytes: ByteArray) {
        scope.launch(Dispatchers.IO) {
            try {
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: throw IllegalStateException("not an image (${bytes.size} bytes)")
                val orient = try { android.media.ExifInterface(java.io.ByteArrayInputStream(bytes)).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 0) } catch (_: Throwable) { 0 }
                val deg = when (orient) {
                    android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> if (bmp.width > bmp.height) 90f else 0f
                }
                val up = if (deg == 0f) bmp else Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, android.graphics.Matrix().apply { postRotate(deg) }, true)
                val out = java.io.ByteArrayOutputStream()
                up.compress(Bitmap.CompressFormat.JPEG, 95, out)
                remember(applicationContext, NewMemory.photo(applicationContext, out.toByteArray()).id)
                preview = Bitmap.createScaledBitmap(up, 720, (720f * up.height / up.width).toInt(), true)
                moments++
                info = L.t("✅ תמונה ${up.width}x${up.height} נשמרה.", "✅ ${up.width}x${up.height} photo saved.")
                refreshNotification()
            } catch (e: Throwable) { info = "photo: ${e.message}" }
        }
    }

    /** Closes everything opened on the glasses, so Meta AI can use them again. */
    private fun release() {
        val s0 = session
        try { speech?.stop() } catch (_: Throwable) {}
        try { s0?.removeSpeech() } catch (_: Throwable) {}
        try { s0?.removeInputs() } catch (_: Throwable) {}
        try { stream?.stop() } catch (_: Throwable) {}
        try { camera?.stop() } catch (_: Throwable) {}
        try { s0?.stop() } catch (_: Throwable) {}
        finishAudio()
        speech = null; camera = null; stream = null; session = null; ready = false
    }

    override fun onDestroy() {
        val wasRunning = running
        running = false
        release()
        scope.cancel()
        try { wake?.release() } catch (_: Throwable) {}
        if (wasRunning && !audioMode && !status.startsWith("start:")) { headline = L.t("⚪ כבוי", "⚪ Off"); lastEvent = if (status.startsWith(L.t("נעצר", "Stopped")) || status.contains(L.t("התנתקו", "disconnected"))) status else L.t("המשקפיים פנויים, אפשר לייבא ב-Meta AI.", "The glasses are free; you can import in Meta AI.") }
        if (wasRunning && !status.startsWith("start:") && !status.startsWith(L.t("נעצר", "Stopped")) && !status.contains(L.t("התנתקו", "disconnected")))
            status = L.t("⏹ נעצר. המשקפיים פנויים (אפשר לייבא ב-Meta AI).", "⏹ Stopped. The glasses are free (you can import in Meta AI).")
        super.onDestroy()
    }

    // Swiping the app away from recents still keeps catching moments; only Stop ends it.
}
