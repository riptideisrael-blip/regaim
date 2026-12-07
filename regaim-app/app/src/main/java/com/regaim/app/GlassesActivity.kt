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
        if (GlassesService.running) { say(L.t("כבר פועל ברקע.", "Already running in the background.")); return }
        lifecycleScope.launch {
            try {
                if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    permit.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS)); return@launch
                }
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
                var mic = Wearables.checkPermissionStatus(Permission.MICROPHONE).getOrNull()
                if (mic != PermissionStatus.Granted) {
                    say(L.t("מבקש הרשאת מיקרופון מ-Meta. אשרו שם וחזרו.", "Asking Meta for microphone permission. Approve there and come back."))
                    val d2 = CompletableDeferred<PermissionStatus>(); permWait = d2
                    camPermit.launch(Permission.MICROPHONE)
                    mic = d2.await()
                }
                GlassesService.start(applicationContext, mic == PermissionStatus.Granted)
                say(L.t("מתחיל...", "Starting..."))
            } catch (e: Throwable) { say("start: ${e.message}") }
        }
    }

    private fun photo() {
        if (!GlassesService.running) { say(L.t("קודם ללחוץ על 2.", "Tap 2 first.")); return }
        GlassesService.photo(this)
    }

    private fun saveMoment() {
        if (!GlassesService.running) { say(L.t("קודם ללחוץ על 2.", "Tap 2 first.")); return }
        GlassesService.moment(this)
    }

    private var withSound = true

    private fun updateGlasses() {
        try {
            val a = Wearables.openDATGlassesAppUpdate(this)
            val f = if (a.isSuccess) null else Wearables.openFirmwareUpdate(this)
            say(if (a.isSuccess) L.t("נפתח מסך העדכון ב-Meta. עדכנו וחזרו.", "Opened the update screen in Meta. Update and come back.")
                else "update: ${a.exceptionOrNull()?.message} / firmware: ${if (f?.isSuccess == true) "opened" else f?.exceptionOrNull()?.message}")
        } catch (e: Throwable) { say("update: ${e.message}") }
    }

    private fun stop() {
        GlassesService.stop(this)
        say(L.t("⏹ עוצר...", "⏹ Stopping..."))
    }

    /** Stop, and remove this app's link to the glasses in Meta AI. Connect again with 1. */
    private fun disconnect() {
        GlassesService.stop(this)
        try {
            Wearables.startUnregistration(this)
            say(L.t("🔌 נשלחה בקשת ניתוק ל-Meta AI. אשרו שם. לחיבור מחדש: 1.", "🔌 Disconnect request sent to Meta AI. Approve there. To connect again: 1."))
        } catch (e: Throwable) { say("disconnect: ${e.message}") }
    }

    private var lastShown: android.graphics.Bitmap? = null
    private var ticker: kotlinx.coroutines.Job? = null

    override fun onResume() {
        super.onResume()
        ticker = lifecycleScope.launch {
            while (true) {
                val st = GlassesService.status
                if (st.isNotEmpty()) status.text = st
                GlassesService.preview?.let { if (it !== lastShown) { lastShown = it; preview.setImageBitmap(it) } }
                kotlinx.coroutines.delay(1000)
            }
        }
    }

    override fun onPause() { ticker?.cancel(); super.onPause() }
}
