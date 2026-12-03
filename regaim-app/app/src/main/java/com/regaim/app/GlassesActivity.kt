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
import com.meta.wearable.dat.camera.Stream
import com.meta.wearable.dat.camera.addCamera
import com.meta.wearable.dat.camera.types.PhotoData
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.VideoQuality
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.session.DeviceSessionState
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
        col.addView(button(L.t("2. התחלת וידאו", "2. Start video")) { start() })
        col.addView(button(L.t("3. צילום תמונה", "3. Take a photo")) { photo() })
        col.addView(button(L.t("עצירה", "Stop")) { stop() })
        col.addView(preview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(ScrollView(this).apply { addView(col) })
        try {
            val r = Wearables.initialize(applicationContext)
            r.errorOrNull()?.let { say("init: $it") }
            lifecycleScope.launch {
                try { Wearables.registrationErrorStream.collect { say("register error: $it") } } catch (_: Throwable) {}
            }
            lifecycleScope.launch {
                try { Wearables.registrationState.collect { diag = "state=$it" } } catch (_: Throwable) {}
            }
        } catch (e: Throwable) { say("init: ${e.message}") }
    }

    private var diag = ""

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
                "\n" + metaAppInstalled() + "\ndevMode=${Wearables.isDevMode()} $diag devices=${Wearables.devices.value.size}")
        } catch (e: Throwable) { say("connect: ${e.message}") }
    }

    private fun start() {
        lifecycleScope.launch {
            try {
                val created = Wearables.createSession(AutoDeviceSelector())
                val s = created.getOrElse { throw IllegalStateException(it.message) }
                session = s
                s.start()
                // The stream can only be added once the session has started: wait a moment.
                var tries = 0
                while (tries++ < 40 && s.state.value != DeviceSessionState.STARTED) kotlinx.coroutines.delay(250)
                val camera = s.addCamera(StreamConfiguration(videoQuality = VideoQuality.MEDIUM, frameRate = 24))
                    .getOrElse { throw IllegalStateException(it.message) }
                val st = camera.stream
                stream = st
                st.start().getOrElse { throw IllegalStateException(it.message) }
                ready = true
                say(L.t("הוידאו פועל. אפשר לצלם.", "Video is on. You can take a photo."))
            } catch (e: Throwable) { say("start: ${e.message}") }
        }
    }

    private fun photo() {
        val st = stream
        if (st == null || !ready) { say(L.t("קודם התחילו וידאו.", "Start the video first.")); return }
        lifecycleScope.launch {
            try {
                val data = st.capturePhoto().getOrElse { throw IllegalStateException(it.message) }
                val bmp = when (data) {
                    is PhotoData.Bitmap -> data.bitmap
                    is PhotoData.HEIC -> {
                        val buf = data.data.duplicate(); val bytes = ByteArray(buf.remaining()); buf.get(bytes)
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    }
                    else -> null
                }
                if (bmp != null) { preview.setImageBitmap(bmp); say(L.t("התמונה התקבלה מהמשקפיים.", "Got the photo from the glasses.")) }
                else say(L.t("התקבלו נתונים אבל לא תמונה שאפשר להציג.", "Got data, but not a photo that can be shown."))
            } catch (e: Throwable) { say("photo: ${e.message}") }
        }
    }

    private fun stop() {
        try { stream?.stop() } catch (_: Throwable) {}
        try { session?.stop() } catch (_: Throwable) {}
        stream = null; session = null; ready = false
        say(L.t("נעצר.", "Stopped."))
    }

    override fun onDestroy() { stop(); super.onDestroy() }
}
