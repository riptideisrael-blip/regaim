package com.regaim.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The glasses screen: one big switch for "catching moments". While it's on, a moment (15 s before and after) is
 * saved by saying "save moment", by a short press on the glasses' capture button, or from the notification; holding
 * the capture button takes a sharp photo. It keeps working in the background until it's switched off.
 */
class GlassesActivity : AppCompatActivity() {
    companion object {
        fun open(ctx: Context) = ctx.startActivity(Intent(ctx, GlassesActivity::class.java))
    }

    private lateinit var headline: TextView
    private lateinit var event: TextView
    private lateinit var count: TextView
    private lateinit var toggle: Button
    private lateinit var saveNow: Button
    private lateinit var preview: ImageView
    private lateinit var details: TextView
    private var note = ""
    private var permWait: CompletableDeferred<PermissionStatus>? = null
    private val permit = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { onToggle() }
    private val metaPermit = registerForActivityResult(Wearables.RequestPermissionContract()) { r -> permWait?.complete(r.getOrDefault(PermissionStatus.Denied)) }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun pill(color: Int) = GradientDrawable().apply { cornerRadius = dp(32).toFloat(); setColor(color) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(24), dp(40), dp(24), dp(24)) }
        col.addView(TextView(this).apply { textSize = 26f; text = L.t("🕶 רגעים מהמשקפיים", "🕶 Moments from the glasses"); gravity = Gravity.CENTER })
        modeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(0, dp(16), 0, 0) }
        listOf(false to L.t("🎥 וידאו", "🎥 Video"), true to L.t("🎙 קול בלבד", "🎙 Sound only")).forEach { (audioOnly, t) ->
            modeRow.addView(TextView(this).apply {
                text = t; textSize = 16f; setPadding(dp(18), dp(10), dp(18), dp(10)); tag = audioOnly
                setOnClickListener { if (!GlassesService.running) { audioPref = audioOnly; drawMode() } }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) })
        }
        col.addView(modeRow)
        modeHint = TextView(this).apply { textSize = 13f; setTextColor(Color.GRAY); gravity = Gravity.CENTER; setPadding(0, dp(6), 0, 0) }
        col.addView(modeHint)
        headline = TextView(this).apply { textSize = 20f; gravity = Gravity.CENTER; setPadding(0, dp(24), 0, dp(4)) }
        count = TextView(this).apply { textSize = 16f; gravity = Gravity.CENTER }
        col.addView(headline); col.addView(count)
        toggle = Button(this).apply {
            textSize = 22f; setTextColor(Color.WHITE); isAllCaps = false
            setOnClickListener { onToggle() }
        }
        col.addView(toggle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(88)).apply { topMargin = dp(24) })
        saveNow = Button(this).apply {
            textSize = 18f; isAllCaps = false; text = L.t("⭐ שמור רגע עכשיו", "⭐ Save a moment now")
            background = pill(Color.parseColor("#FFF3C4")); setOnClickListener { GlassesService.moment(this@GlassesActivity) }
        }
        col.addView(saveNow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(64)).apply { topMargin = dp(12) })
        event = TextView(this).apply { textSize = 16f; gravity = Gravity.CENTER; setPadding(0, dp(16), 0, dp(8)) }
        col.addView(event)
        col.addView(TextView(this).apply {
            textSize = 15f; setPadding(dp(8), dp(16), dp(8), dp(16)); setLineSpacing(0f, 1.25f)
            text = L.t(
                "כשזה פועל, אפשר לשמור רגע (15 שניות לפני ו-15 אחרי) בלי לגעת בטלפון:\n🗣 לומר \"שמור רגע\" או \"save moment\"\n🔘 לחיצה קצרה על כפתור הצילום במשקפיים\n📷 לחיצה ארוכה עליו מצלמת תמונה חדה\n\nזה ממשיך לעבוד גם כשיוצאים מהאפליקציה. לסיום לוחצים על הכפתור הגדול או על \"עצירה\" בהתראה.",
                "While it's on, save a moment (15 s before and after) without touching the phone:\n🗣 say \"save moment\"\n🔘 a short press on the glasses' capture button\n📷 holding it takes a sharp photo\n\nIt keeps working after you leave the app. To finish, tap the big button or \"Stop\" in the notification.")
        })
        preview = ImageView(this).apply { adjustViewBounds = true }
        col.addView(preview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        // The moments saved from the glasses, right here: tap to watch, hold to mark or delete.
        col.addView(TextView(this).apply { textSize = 20f; text = L.t("הרגעים מהמשקפיים", "Moments from the glasses"); setPadding(0, dp(28), 0, dp(8)) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val chips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(0 to L.t("הכל", "All"), 1 to L.t("🎬 סרטונים", "🎬 Videos"), 2 to L.t("📷 תמונות", "📷 Photos"), 3 to L.t("⭐ מועדפים", "⭐ Favorites")).forEach { (k, t) ->
            chips.addView(TextView(this).apply {
                text = t; textSize = 14f; setPadding(dp(14), dp(8), dp(14), dp(8)); tag = k
                setOnClickListener { filter = k; drawChips(chips); drawGallery() }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) })
        }
        chips.addView(TextView(this).apply {
            textSize = 14f; setPadding(dp(14), dp(8), dp(14), dp(8)); text = L.t("↕ חדש קודם", "↕ Newest first")
            setOnClickListener { newestFirst = !newestFirst; text = if (newestFirst) L.t("↕ חדש קודם", "↕ Newest first") else L.t("↕ ישן קודם", "↕ Oldest first"); drawGallery() }
        })
        drawChips(chips)
        col.addView(android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(chips) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        gallery = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8), 0, 0) }
        col.addView(gallery, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        // Rarely needed: kept small at the bottom.
        val more = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        details = TextView(this).apply { textSize = 12f; setTextColor(Color.GRAY); setPadding(0, dp(8), 0, dp(8)) }
        more.addView(details)
        more.addView(link(L.t("🔌 ניתוק המשקפיים מהאפליקציה", "🔌 Disconnect the glasses from the app")) { disconnect() })
        more.addView(link(L.t("עדכון תוכנת המשקפיים", "Update the glasses software")) { updateGlasses() })
        col.addView(link(L.t("עוד אפשרויות ▾", "More options ▾")) { more.visibility = if (more.visibility == View.GONE) View.VISIBLE else View.GONE }.apply { setPadding(0, dp(24), 0, 0) })
        col.addView(more)
        setContentView(ScrollView(this).apply { addView(col) })
        try { Wearables.initialize(applicationContext) } catch (_: Throwable) {}
        render()
    }

    private lateinit var modeRow: LinearLayout
    private lateinit var modeHint: TextView
    private var audioPref: Boolean
        get() = getSharedPreferences("glasses", MODE_PRIVATE).getBoolean("audio_only", false)
        set(v) { getSharedPreferences("glasses", MODE_PRIVATE).edit().putBoolean("audio_only", v).apply() }

    private fun drawMode() {
        val cur = if (GlassesService.running) GlassesService.audioMode else audioPref
        for (i in 0 until modeRow.childCount) {
            val v = modeRow.getChildAt(i) as TextView
            val on = v.tag == cur
            v.background = pill(Color.parseColor(if (on) "#3B2F6B" else "#ECEFF3")).apply { cornerRadius = dp(20).toFloat() }
            v.setTextColor(if (on) Color.WHITE else Color.DKGRAY)
            v.alpha = if (GlassesService.running && !on) 0.4f else 1f
        }
        modeHint.text = if (cur) L.t("רק קול, דרך המשקפיים כמיקרופון. המצלמה כבויה, והסוללה מחזיקה הרבה יותר.", "Sound only, with the glasses as a microphone. The camera stays off and the battery lasts much longer.")
            else L.t("וידאו עם קול מהמצלמה של המשקפיים (נורית הצילום דולקת).", "Video with sound from the glasses' camera (the capture light is on).")
    }

    private lateinit var gallery: LinearLayout
    private var filter = 0
    private var newestFirst = true
    private var shownKey = ""
    private val thumbs = HashMap<String, android.graphics.Bitmap?>()

    private fun drawChips(row: LinearLayout) {
        for (i in 0 until row.childCount) {
            val v = row.getChildAt(i) as TextView
            val on = v.tag == filter
            v.background = pill(Color.parseColor(if (on) "#2E9E5B" else "#ECEFF3")).apply { cornerRadius = dp(18).toFloat() }
            v.setTextColor(if (on) Color.WHITE else Color.DKGRAY)
        }
    }

    /** Redraws the grid of glasses moments (3 across), loading the small pictures in the background. */
    private fun drawGallery(force: Boolean = true) {
        lifecycleScope.launch {
            val list = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val all = MemoryStore.all(applicationContext).associateBy { it.id }
                var ms = GlassesService.savedIds(applicationContext).mapNotNull { all[it] }
                ms = when (filter) {
                    1 -> ms.filter { it.mediaType == "video" }
                    2 -> ms.filter { it.mediaType != "video" }
                    3 -> ms.filter { it.favorite }
                    else -> ms
                }
                ms = if (newestFirst) ms.sortedByDescending { it.time } else ms.sortedBy { it.time }
                ms.forEach { m -> if (!thumbs.containsKey(m.id)) thumbs[m.id] = try {
                    BitmapFactory.Options().let { o -> o.inSampleSize = 2; BitmapFactory.decodeFile(m.thumb, o) }
                } catch (_: Throwable) { null } }
                ms
            }
            val key = list.joinToString { it.id + it.favorite } + filter + newestFirst
            if (!force && key == shownKey) return@launch
            shownKey = key
            gallery.removeAllViews()
            if (list.isEmpty()) {
                gallery.addView(TextView(this@GlassesActivity).apply {
                    textSize = 15f; setTextColor(Color.GRAY); setPadding(0, dp(12), 0, dp(12))
                    text = if (filter == 0) L.t("עוד אין רגעים. הפעילו את מצב הרגעים ואמרו \"שמור רגע\".", "No moments yet. Turn on moment mode and say \"save moment\".")
                        else L.t("אין כאן רגעים.", "Nothing here.")
                })
                return@launch
            }
            val audioSet = GlassesService.audioIds(applicationContext)
            val size = (resources.displayMetrics.widthPixels - dp(48) - dp(12)) / 3
            list.chunked(3).forEach { rowItems ->
                val row = LinearLayout(this@GlassesActivity).apply { orientation = LinearLayout.HORIZONTAL }
                rowItems.forEach { m ->
                    val cell = android.widget.FrameLayout(this@GlassesActivity)
                    cell.addView(ImageView(this@GlassesActivity).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(Color.parseColor("#DDE2E8"))
                        thumbs[m.id]?.let { setImageBitmap(it) }
                    }, android.widget.FrameLayout.LayoutParams(size, size))
                    val badge = (if (m.id in audioSet) "🎙 ${m.durationMs / 1000}″" else if (m.mediaType == "video") "▶ ${m.durationMs / 1000}″" else "📷") + (if (m.favorite) " ⭐" else "")
                    cell.addView(TextView(this@GlassesActivity).apply {
                        text = badge; textSize = 12f; setTextColor(Color.WHITE); setShadowLayer(4f, 0f, 0f, Color.BLACK); setPadding(dp(6), dp(4), dp(6), dp(4))
                    }, android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START))
                    cell.setOnClickListener { MomentActivity.open(this@GlassesActivity, m.id) }
                    cell.setOnLongClickListener { momentMenu(m); true }
                    row.addView(cell, LinearLayout.LayoutParams(size, size).apply { marginEnd = dp(6); bottomMargin = dp(6) })
                }
                gallery.addView(row)
            }
        }
    }

    private fun momentMenu(m: Memory) {
        val fav = if (m.favorite) L.t("הסרה ממועדפים", "Remove from favorites") else L.t("⭐ הוספה למועדפים", "⭐ Add to favorites")
        android.app.AlertDialog.Builder(this)
            .setItems(arrayOf(L.t("▶ צפייה", "▶ Watch"), fav, L.t("🗑 מחיקה (לסל המחזור)", "🗑 Delete (to the trash)"))) { _, w ->
                when (w) {
                    0 -> MomentActivity.open(this, m.id)
                    1 -> { MemoryStore.update(this, m.copy(favorite = !m.favorite)); drawGallery() }
                    2 -> { MemoryStore.moveToTrash(this, setOf(m.id)); thumbs.remove(m.id); drawGallery() }
                }
            }.show()
    }

    private fun link(text: String, onClick: () -> Unit) = TextView(this).apply {
        this.text = text; textSize = 15f; setTextColor(Color.parseColor("#3B6FD8")); gravity = Gravity.CENTER
        setPadding(0, dp(12), 0, dp(12)); setOnClickListener { onClick() }
    }

    private fun render() {
        val on = GlassesService.running
        drawMode()
        toggle.text = if (on) L.t("⏹ כיבוי מצב רגעים", "⏹ Turn off moment mode") else L.t("▶ הפעלת מצב רגעים", "▶ Turn on moment mode")
        toggle.background = pill(Color.parseColor(if (on) "#D9534F" else "#2E9E5B"))
        saveNow.visibility = if (on) View.VISIBLE else View.GONE
        headline.text = when {
            note.isNotEmpty() && !on -> note
            GlassesService.headline.isNotEmpty() -> GlassesService.headline
            else -> L.t("⚪ כבוי", "⚪ Off")
        }
        val n = GlassesService.momentsSaved
        count.text = if (on && n > 0) L.t("נשמרו $n רגעים", "$n moments saved") else ""
        event.text = GlassesService.lastEvent
        details.text = GlassesService.status
        GlassesService.preview?.let { if (preview.tag !== it) { preview.tag = it; preview.setImageBitmap(it) } }
    }

    private fun onToggle() {
        if (GlassesService.running) { GlassesService.stop(this); note = ""; return }
        lifecycleScope.launch {
            try {
                if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                    permit.launch(arrayOf(Manifest.permission.BLUETOOTH_CONNECT)); return@launch
                }
                if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    permit.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS)); return@launch
                }
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    permit.launch(arrayOf(Manifest.permission.RECORD_AUDIO)); return@launch
                }
                if (audioPref) { note = ""; GlassesService.start(applicationContext, true, audioOnly = true); return@launch }
                // First time (or after disconnecting): link the app to the glasses in Meta AI.
                if (Wearables.registrationState.value.toString().uppercase() != "REGISTERED") {
                    note = L.t("אשרו את החיבור באפליקציית Meta AI וחזרו ללחוץ שוב.", "Approve the connection in the Meta AI app, then tap again.")
                    Wearables.startRegistration(this@GlassesActivity); render(); return@launch
                }
                val cam = ask(Permission.CAMERA)
                if (cam != PermissionStatus.Granted) { note = L.t("צריך לאשר גישה למצלמה של המשקפיים ב-Meta AI.", "Allow the glasses' camera in Meta AI."); render(); return@launch }
                val mic = ask(Permission.MICROPHONE)
                note = ""
                GlassesService.start(applicationContext, mic == PermissionStatus.Granted)
            } catch (e: Throwable) { note = "⚠️ ${e.message}"; render() }
        }
    }

    private suspend fun ask(p: Permission): PermissionStatus {
        val now = Wearables.checkPermissionStatus(p).getOrNull()
        if (now == PermissionStatus.Granted) return now
        val d = CompletableDeferred<PermissionStatus>(); permWait = d
        metaPermit.launch(p)
        return d.await()
    }

    private fun disconnect() {
        GlassesService.stop(this)
        try {
            Wearables.startUnregistration(this)
            note = L.t("🔌 אשרו את הניתוק ב-Meta AI. לחיבור מחדש פשוט מפעילים שוב.", "🔌 Approve the disconnect in Meta AI. To reconnect, just turn it on again.")
        } catch (e: Throwable) { note = "disconnect: ${e.message}" }
        render()
    }

    private fun updateGlasses() {
        try {
            val a = Wearables.openDATGlassesAppUpdate(this)
            if (!a.isSuccess) Wearables.openFirmwareUpdate(this)
        } catch (_: Throwable) {}
    }

    private var ticker: Job? = null
    override fun onResume() {
        super.onResume()
        drawGallery()
        ticker = lifecycleScope.launch {
            var seen = GlassesService.savedIds(applicationContext).size
            while (true) {
                render()
                val n = GlassesService.savedIds(applicationContext).size
                if (n != seen) { seen = n; drawGallery() }
                delay(1000)
            }
        }
    }
    override fun onPause() { ticker?.cancel(); super.onPause() }
}
