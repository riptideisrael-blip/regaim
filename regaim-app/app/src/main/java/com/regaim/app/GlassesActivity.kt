package com.regaim.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.meta.wearable.dat.camera.Camera
import com.meta.wearable.dat.camera.Stream
import com.meta.wearable.dat.camera.photo.types.PhotoQuality
import com.meta.wearable.dat.camera.photo.types.PhotoResolution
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
import kotlinx.coroutines.Job
import com.meta.wearable.dat.camera.addCamera
import com.meta.wearable.dat.camera.types.PhotoData
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.VideoQuality
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.session.DeviceSessionState
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch

/**
 * A test screen for the Meta glasses (Developer Mode): connect, open a stream, take a photo from the glasses.
 * Nothing here is saved or uploaded; it only shows that the glasses talk to the app.
 */
class GlassesActivity : AppCompatActivity() {
    companion object {
        fun open(ctx: Context) = ctx.startActivity(Intent(ctx, GlassesActivity::class.java))
    }

    private lateinit var status: TextView
    private lateinit var preview: ImageView
    private var session: DeviceSession? = null
    private var stream: Stream? = null
    private var ready = false

    private val permit = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { say(L.t("ההרשאה עודכנה. לחצו שוב.", "Permission updated. Tap again.")) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 96, 48, 48) }
        status = TextView(this).apply { textSize = 16f; text = L.t("מוכן. לחצו על חיבור.", "Ready. Tap Connect.") }
        preview = ImageView(this).apply { adjustViewBounds = true }
        fun button(text: String, onClick: () -> Unit) = Button(this).apply {
            this.text = text; minimumHeight = 144; setOnClickListener { onClick() }
        }
        col.addView(TextView(this).apply { textSize = 22f; text = L.t("משקפיים (בדיקה)", "Glasses (test)"); gravity = Gravity.START })
        col.addView(status)
        col.addView(button(L.t("1. חיבור למשקפיים", "1. Connect the glasses")) { connect() })
        col.addView(button(L.t("2. ▶ הפעלת תפיסת רגעים", "2. ▶ Start catching moments")) { start() })
        col.addView(button(L.t("⭐ שמור רגע (15 שניות לפני ואחרי)", "⭐ Save the moment (15 s before and after)")) { saveMoment() })
        col.addView(button(L.t("📷 צילום תמונה חדה", "📷 Take a sharp photo")) { photo() })
        col.addView(button(L.t("⏹ עצירה ושחרור המשקפיים", "⏹ Stop and free the glasses")) { stop() })
        col.addView(button(L.t("🔌 ניתוק מלא מהמשקפיים", "🔌 Disconnect from the glasses completely")) { disconnect() })
        col.addView(button(L.t("עדכון תוכנת המשקפיים", "Update the glasses software")) { updateGlasses() })
        col.addView(TextView(this).apply { textSize = 14f; setPadding(0, 24, 0, 24); text = L.t(
            "אפשר לשמור רגע גם בלי לגעת בטלפון:\n• לחיצה קצרה על כפתור הצילום במשקפיים\n• לומר \"שמור רגע\" או \"save moment\"\nבסיום תמיד ללחוץ ⏹ עצירה, כדי שהמשקפיים יהיו פנויים לייבוא ב-Meta AI.",
            "You can save a moment without touching the phone:\n• a short press on the glasses' capture button\n• say \"save moment\"\nWhen done, always tap ⏹ Stop so the glasses are free for importing in Meta AI.") })
        col.addView(preview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(ScrollView(this).apply { addView(col) })
        try {
            val r = Wearables.initialize(applicationContext)
            r.errorOrNull()?.let { if (!it.toString().contains("ALREADY_INITIALIZED")) say("init: $it") }
            lifecycleScope.launch {
                try { Wearables.registrationErrorStream.collect { say("register error: $it") } } catch (_: Throwable) {}
            }
            lifecycleScope.launch {
                try { Wearables.registrationState.collect { diag = "state=$it" } } catch (_: Throwable) {}
            }
        } catch (e: Throwable) { say("init: ${e.message}") }
    }

    private var diag = ""
    private var permWait: CompletableDeferred<PermissionStatus>? = null
    private val camPermit = registerForActivityResult(Wearables.RequestPermissionContract()) { r ->
        permWait?.complete(r.getOrDefault(PermissionStatus.Denied))
    }

    private fun metaAppInstalled(): String {
        val pkgs = listOf("com.facebook.stella", "com.oculus.twilight", "com.meta.ai")
        val found = pkgs.filter { try { packageManager.getPackageInfo(it, 0); true } catch (_: Throwable) { false } }
        return if (found.isEmpty()) "Meta app: not visible" else "Meta app: ${found.joinToString()}"
    }

    private fun say(t: String) { runOnUiThread { status.text = t } }

    private fun connect() {
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            permit.launch(arrayOf(Manifest.permission.BLUETOOTH_CONNECT)); return
        }
        try {
            Wearables.startRegistration(this)
            say(L.t("נשלחה בקשה לאפליקציית Meta. אשרו שם וחזרו.", "Request sent to the Meta app. Approve there and come back.") +
                "\n" + metaAppInstalled() + "\ndevMode=${Wearables.isDevMode} $diag devices=${Wearables.devices.value.size}")
        } catch (e: Throwable) { say("connect: ${e.message}") }
    }

    private fun start() {
        releaseGlasses()
        startJob = lifecycleScope.launch {
            var lastErr = ""
            try {
                if (withSound && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    permit.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                    say(L.t("אשרו גישה למיקרופון ולחצו שוב על 2.", "Allow the microphone and tap 2 again.")); return@launch
                }
                var cam = Wearables.checkPermissionStatus(Permission.CAMERA).getOrNull()
                if (cam != PermissionStatus.Granted) {
                    say(L.t("מבקש הרשאת מצלמה מ-Meta. אשרו שם וחזרו.", "Asking Meta for camera permission. Approve there and come back."))
                    val d = CompletableDeferred<PermissionStatus>(); permWait = d
                    camPermit.launch(Permission.CAMERA)
                    cam = d.await()
                }
                if (cam != PermissionStatus.Granted) { say("camera permission: $cam"); return@launch }
                // Sound from the glasses needs its own approval in Meta (separate from the camera).
                withSound = true
                var mic = Wearables.checkPermissionStatus(Permission.MICROPHONE).getOrNull()
                if (mic != PermissionStatus.Granted) {
                    say(L.t("מבקש הרשאת מיקרופון מ-Meta. אשרו שם וחזרו.", "Asking Meta for microphone permission. Approve there and come back."))
                    val d2 = CompletableDeferred<PermissionStatus>(); permWait = d2
                    camPermit.launch(Permission.MICROPHONE)
                    mic = d2.await()
                }
                if (mic != PermissionStatus.Granted) withSound = false
                val created = Wearables.createSession(AutoDeviceSelector())
                val s = created.getOrElse { throw IllegalStateException(it.message) }
                session = s
                launch { try { s.errors.collect { lastErr = it.toString() } } catch (_: Throwable) {} }
                s.start()
                // The stream can only be added once the session has started: wait a moment.
                var tries = 0
                while (tries++ < 60 && s.state.value != DeviceSessionState.STARTED && s.state.value != DeviceSessionState.STOPPED) kotlinx.coroutines.delay(250)
                if (s.state.value != DeviceSessionState.STARTED) throw IllegalStateException("session ${s.state.value}")
                val camera = s.addCamera(if (withSound) StreamConfiguration(audioCodec = com.meta.wearable.dat.camera.types.AudioCodec.PCM(com.meta.wearable.dat.camera.types.AudioSampleRate.RATE_48000, 1), videoQuality = VideoQuality.HIGH, frameRate = 30, compressVideo = true) else StreamConfiguration(videoQuality = VideoQuality.HIGH, frameRate = 30, compressVideo = true))
                    .getOrElse { throw IllegalStateException(it.message) }
                cam0 = camera
                val st = camera.stream
                stream = st
                st.start().getOrElse { throw IllegalStateException(it.message) }
                ready = true
                window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                val t0 = System.currentTimeMillis()
                var frames = 0L; var bytes = 0L; var size = ""; var lastErr2 = ""
                buffer = GlassesBuffer()
                launch { try { st.audioStream.collect { a -> buffer.pushAudio(a.buffer, a.presentationTimeUs) } } catch (_: Throwable) {} }
                launch { try { st.videoStream.collect { f -> buffer.push(f.buffer, f.width, f.height, f.presentationTimeUs, f.isCodecConfig); frames++; bytes += f.buffer.remaining(); if (size.isEmpty()) size = "${f.width}x${f.height} compressed=${f.isCompressed}" } } catch (_: Throwable) {} }
                launch { try { st.errorStream.collect { e -> lastErr2 = e.toString()
                    // The glasses refused the sound: next start goes without it, so the video still works.
                    if (lastErr2.contains("PERMISSIONS_DENIED") && frames == 0L && withSound) { withSound = false; lastErr2 += L.t(" → לחצו עצירה ואז 2 (בלי קול)", " → tap Stop, then 2 (no sound)") }
                } } catch (_: Throwable) {} }
                launch {
                    while (stream === st) {
                        kotlinx.coroutines.delay(5000)
                        val sec = (System.currentTimeMillis() - t0) / 1000
                        val fps = if (sec > 0) frames / sec else 0
                        say(L.t("הוידאו פועל", "Video on") + " · ${sec / 60}:${"%02d".format(sec % 60)}\n$frames frames · $fps fps · ${bytes / 1_000_000} MB\n$size" +
                            (if (lastErr2.isNotEmpty()) "\nstream error: $lastErr2" else "") + "\nsession: ${s.state.value}" +
                            "\n" + (if (withSound) L.t("עם קול", "with sound") else L.t("בלי קול", "no sound")) + " · ${if (buffer.hevc == true) "HEVC" else "AVC"} · key frames ${buffer.keyFrames} · every ${buffer.lastKeyGapUs / 1000} ms · audio ${buffer.audioChunks}" + (if (momentMsg.isNotEmpty()) "\n$momentMsg" else "") +
                            (if (trigger.isNotEmpty()) "\n$trigger" else "") + (if (heard.isNotEmpty()) "\n" + L.t("שמעתי: ", "Heard: ") + heard.take(80) else ""))
                    }
                }
                // Sharp photos: the camera's full-resolution capture (not a frame from the stream).
                try {
                    val ph = camera.photo
                    launch { try { ph.photoStream.collect { d -> onSharpPhoto(d.imageData) } } catch (_: Throwable) {} }
                    launch { try { ph.errors.collect { e -> say("photo: $e") } } catch (_: Throwable) {} }
                } catch (e: Throwable) { trigger = "photo setup: ${e.message}" }
                // The glasses' capture button saves a moment.
                try {
                    val inp = s.addInputs(InputsConfiguration(setOf(InputSource.CAPTURE_BUTTON), false)).getOrElse { throw IllegalStateException(it.message) }
                    launch { try { inp.events.collect { ev ->
                        if (ev is InputEvent.Capture) {
                            trigger = L.t("🔘 כפתור: ", "🔘 Button: ") + ev.pressType
                            if (ev.pressType == CapturePressType.HOLD) photo() else saveMoment()
                        }
                    } } catch (_: Throwable) {} }
                    launch { try { inp.errors.collect { e -> if (e != null) trigger = "button: $e" } } catch (_: Throwable) {} }
                } catch (e: Throwable) { trigger = "button: ${e.message}" }
                // Speech from the glasses: "save moment" / "שמור רגע" saves a moment.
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
                    launch { try { sp.errors.collect { e -> if (e != null) heard = "speech: $e" } } catch (_: Throwable) {} }
                } catch (e: Throwable) { heard = "speech: ${e.message}" }
                say(L.t("פועל. אפשר לשמור רגע.", "Running. You can save a moment."))
            } catch (e: Throwable) { say("start: ${e.message}" + if (lastErr.isNotEmpty()) "\nerror: $lastErr" else "" + if (lastErr.contains("UPDATE_REQUIRED")) L.t("\nלחצו על 4 לעדכון.", "\nTap 4 to update.") else "") }
        }
    }

    private fun photo() {
        val cam = cam0
        if (cam == null || !ready) { say(L.t("קודם ללחוץ על 2.", "Tap 2 first.")); return }
        try {
            say(L.t("📷 מצלם באיכות מלאה...", "📷 Taking a full-quality photo..."))
            cam.photo.capturePhoto(PhotoResolution.FULL, PhotoQuality.HIGH)
        } catch (e: Throwable) { say("photo: ${e.message}") }
    }

    /** A full-resolution photo arrived: turn it upright and save it straight into the timeline. */
    private fun onSharpPhoto(bytes: ByteArray) {
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: throw IllegalStateException("not an image (${bytes.size} bytes)")
                val orient = try { android.media.ExifInterface(java.io.ByteArrayInputStream(bytes)).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 0) } catch (_: Throwable) { 0 }
                val deg = when (orient) {
                    android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> if (bmp.width > bmp.height) 90f else 0f   // the glasses shoot portrait
                }
                val up = if (deg == 0f) bmp else android.graphics.Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, android.graphics.Matrix().apply { postRotate(deg) }, true)
                val out = java.io.ByteArrayOutputStream()
                up.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, out)
                NewMemory.photo(applicationContext, out.toByteArray())
                val small = android.graphics.Bitmap.createScaledBitmap(up, 720, (720f * up.height / up.width).toInt(), true)
                runOnUiThread { preview.setImageBitmap(small) }
                momentMsg = L.t("✅ תמונה ${up.width}x${up.height} נשמרה בציר הזמן.", "✅ ${up.width}x${up.height} photo saved to the timeline.")
                say(momentMsg)
            } catch (e: Throwable) { say("photo: ${e.message}") }
        }
    }

    private fun isSaveCommand(t: String): Boolean {
        val x = t.lowercase().replace(Regex("[^a-z\u0590-\u05ff ]"), " ").replace(Regex("\\s+"), " ")
        return listOf("save moment", "save the moment", "save a moment", "save this moment", "שמור רגע", "תשמור רגע", "שמור את הרגע", "תשמור את הרגע").any { x.contains(it) }
    }

    private var cam0: Camera? = null
    private var speech: Speech? = null
    private var startJob: Job? = null
    @Volatile private var trigger = ""
    @Volatile private var heard = ""
    @Volatile private var lastVoice = 0L

    private var lastBmp: android.graphics.Bitmap? = null
    private var buffer = GlassesBuffer()
    @Volatile private var withSound = true
    @Volatile private var momentMsg = ""
    @Volatile private var saving = false

    /** Saves 15 s before the tap and 15 s after it from the glasses' running video into the Moments timeline. */
    private fun saveMoment() {
        val st = stream
        if (st == null || !ready) { say(L.t("קודם התחילו וידאו (2).", "Start the video first (2).")); return }
        if (saving) { say(L.t("כבר שומר רגע, רגע...", "Already saving a moment...")); return }
        val b = buffer
        val tap = b.latestPts()
        if (tap < 0) { say(L.t("עוד אין וידאו.", "No video yet.")); return }
        saving = true
        momentMsg = L.t("⭐ רגע נתפס! מקליט עוד 15 שניות...", "⭐ Moment caught! Recording 15 more seconds...")
        say(momentMsg)
        lifecycleScope.launch {
            try {
                var waited = 0
                while (b.latestPts() < tap + 15_000_000L && waited++ < 100 && stream === st) kotlinx.coroutines.delay(250)
                val file = java.io.File(cacheDir, "glasses_moment_${System.currentTimeMillis()}.mp4")
                val ms = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val d = b.save(tap - 15_000_000L, tap + 15_000_000L, file)
                    NewMemory.video(applicationContext, file)
                    d
                }
                momentMsg = L.t("✅ נשמר רגע של ${ms / 1000} שניות בציר הזמן.", "✅ Saved a ${ms / 1000}-second moment to the timeline.")
            } catch (e: Throwable) {
                momentMsg = "moment: ${e.message}"
            } finally { saving = false; say(momentMsg) }
        }
    }
    private fun updateGlasses() {
        try {
            val a = Wearables.openDATGlassesAppUpdate(this)
            val f = if (a.isSuccess) null else Wearables.openFirmwareUpdate(this)
            say(if (a.isSuccess) L.t("נפתח מסך העדכון ב-Meta. עדכנו וחזרו.", "Opened the update screen in Meta. Update and come back.")
                else "update: ${a.exceptionOrNull()?.message} / firmware: ${if (f?.isSuccess == true) "opened" else f?.exceptionOrNull()?.message}")
        } catch (e: Throwable) { say("update: ${e.message}") }
    }

    /** Closes everything this screen opened on the glasses, so Meta AI can use them again (import, calls). */
    private fun releaseGlasses() {
        val s0 = session
        try { speech?.stop() } catch (_: Throwable) {}
        try { s0?.removeSpeech() } catch (_: Throwable) {}
        try { s0?.removeInputs() } catch (_: Throwable) {}
        try { stream?.stop() } catch (_: Throwable) {}
        try { cam0?.stop() } catch (_: Throwable) {}
        try { s0?.stop() } catch (_: Throwable) {}
        try { startJob?.cancel() } catch (_: Throwable) {}
        speech = null; cam0 = null; stream = null; session = null; startJob = null; ready = false
        trigger = ""; heard = ""
        runOnUiThread { window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    private fun stop() {
        releaseGlasses()
        say(L.t("⏹ נעצר. המשקפיים פנויים (אפשר לייבא ב-Meta AI).", "⏹ Stopped. The glasses are free (you can import in Meta AI)."))
    }

    /** Stop, and remove this app's link to the glasses in Meta AI. Connect again with 1. */
    private fun disconnect() {
        releaseGlasses()
        try {
            Wearables.startUnregistration(this)
            say(L.t("🔌 נשלחה בקשת ניתוק ל-Meta AI. אשרו שם. לחיבור מחדש: 1.", "🔌 Disconnect request sent to Meta AI. Approve there. To connect again: 1."))
        } catch (e: Throwable) { say("disconnect: ${e.message}") }
    }

    override fun onDestroy() { releaseGlasses(); super.onDestroy() }
}
