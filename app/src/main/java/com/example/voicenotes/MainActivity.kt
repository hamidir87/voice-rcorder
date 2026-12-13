package com.example.voicenotes

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    data class Rec(val uri: Uri, val name: String, val dur: Long)

    private lateinit var status: TextView
    private lateinit var enableBtn: Button
    private lateinit var recBtn: Button
    private lateinit var list: ListView
    private var recs: List<Rec> = emptyList()
    private var player: MediaPlayer? = null
    private var playingName: String? = null

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Logger.init(this)
        buildUi()
        requestPerms()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(16), dp(28), dp(16), dp(16))
        }
        val title = TextView(this).apply {
            text = "دستیار صوتی (کاملاً آفلاین)"
            textSize = 22f
            gravity = Gravity.CENTER
        }
        status = TextView(this).apply {
            textSize = 15f
            setPadding(0, dp(12), 0, dp(12))
        }
        enableBtn = Button(this).apply { setOnClickListener { onEnableClick() } }
        recBtn = Button(this).apply { setOnClickListener { onRecClick() } }
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(enableBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(recBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        val stopPlay = Button(this).apply {
            text = "توقف پخش"
            setOnClickListener { stopPlay() }
        }
        val logBtn = Button(this).apply {
            text = "نمایش لاگ"
            setOnClickListener { showLog() }
        }
        val batBtn = Button(this).apply {
            text = "تنظیم باتری"
            setOnClickListener {
                try {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                } catch (_: Exception) {
                    toast("باز نشد")
                }
            }
        }
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(stopPlay, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(logBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(batBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        val a11yBtn = Button(this).apply {
            text = "فعال‌سازی دکمه ولوم (دسترسی‌پذیری)"
            setOnClickListener {
                try {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } catch (_: Exception) {
                    toast("باز نشد")
                }
            }
        }
        val keepAwake = Switch(this).apply {
            text = "بیدار نگه داشتن پردازنده وقتی صفحه خاموش است (کلیدها گم نشوند؛ مصرف باتری بیشتر)"
            isChecked = getSharedPreferences("settings", MODE_PRIVATE).getBoolean("keep_awake", false)
            setOnCheckedChangeListener { _, on ->
                getSharedPreferences("settings", MODE_PRIVATE).edit().putBoolean("keep_awake", on).apply()
                Logger.log("SETTING", "keep_awake=$on (applies from next screen-off)")
            }
        }
        val legacy = Switch(this).apply {
            text = "روش قدیمی: صدای بی‌صدا + Media Session (فقط برای مقایسه؛ باتری بیشتر)"
            isChecked = getSharedPreferences("settings", MODE_PRIVATE).getBoolean("legacy_media", false)
            setOnCheckedChangeListener { _, on ->
                getSharedPreferences("settings", MODE_PRIVATE).edit().putBoolean("legacy_media", on).apply()
                Logger.log("SETTING", "legacy_media=$on (applies from next screen-off)")
            }
        }
        val observer = Switch(this).apply {
            text = "مشاهدهٔ تغییر ولوم با صفحهٔ خاموش (آزمایشی؛ یک صدای بی‌صدا پخش می‌شود)"
            isChecked = getSharedPreferences("settings", MODE_PRIVATE).getBoolean("vol_observer", true)
            setOnCheckedChangeListener { _, on ->
                getSharedPreferences("settings", MODE_PRIVATE).edit().putBoolean("vol_observer", on).apply()
                Logger.log("SETTING", "vol_observer=$on (applies from next screen-off)")
            }
        }
        val hint = TextView(this).apply {
            text = "فایل‌ها در پوشه ${RecorderService.DIR} ذخیره می‌شوند. برای پخش، روی هر مورد بزنید."
            textSize = 13f
            setPadding(0, dp(10), 0, dp(6))
        }
        list = ListView(this)
        list.setOnItemClickListener { _, _, pos, _ -> recs.getOrNull(pos)?.let { play(it) } }

        root.addView(title)
        root.addView(status)
        root.addView(row1)
        root.addView(row2)
        root.addView(a11yBtn)
        root.addView(keepAwake)
        root.addView(legacy)
        root.addView(observer)
        root.addView(hint)
        root.addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        RecorderService.onChange = {
            refresh()
            loadList()
        }
        refresh()
        loadList()
    }

    override fun onPause() {
        RecorderService.onChange = null
        super.onPause()
    }

    override fun onDestroy() {
        stopPlay()
        super.onDestroy()
    }

    // ---------- مجوزها ----------
    private fun hasMic() =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requestPerms() {
        val need = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) need += Manifest.permission.POST_NOTIFICATIONS
        val missing = need.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        Logger.log("PERM", "result: " + permissions.zip(grantResults.toList()).joinToString { "${it.first.substringAfterLast('.')}=${it.second}" })
        refresh()
    }

    // ---------- دکمه‌ها ----------
    private fun onEnableClick() {
        if (!hasMic()) {
            requestPerms()
            return
        }
        if (RecorderService.running) {
            stopService(Intent(this, RecorderService::class.java))
        } else {
            startForegroundService(
                Intent(this, RecorderService::class.java).setAction(RecorderService.ACTION_START)
            )
        }
    }

    private fun onRecClick() {
        if (!hasMic()) {
            requestPerms()
            return
        }
        stopPlay()
        startForegroundService(
            Intent(this, RecorderService::class.java).setAction(RecorderService.ACTION_TOGGLE)
        )
    }

    private fun refresh() {
        val svc = if (RecorderService.running) "فعال" else "غیرفعال"
        val rec = if (RecorderService.recording) "در حال ضبط 🔴" else "متوقف"
        val pl = playingName?.let { "\nدر حال پخش: $it" } ?: ""
        val a11y = if (VolumeKeyService.connected) "فعال" else "غیرفعال"
        status.text = "دستیار پس‌زمینه: $svc\nدکمه ولوم (دسترسی‌پذیری): $a11y\nضبط: $rec$pl"
        enableBtn.text = if (RecorderService.running) "غیرفعال کردن دستیار" else "فعال کردن دستیار"
        recBtn.text = if (RecorderService.recording) "توقف ضبط" else "شروع ضبط"
    }

    // ---------- لیست و پخش ----------
    private fun loadList() {
        val out = mutableListOf<Rec>()
        try {
            contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                arrayOf(
                    MediaStore.Audio.Media._ID,
                    MediaStore.Audio.Media.DISPLAY_NAME,
                    MediaStore.Audio.Media.DURATION
                ),
                "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?",
                arrayOf("${RecorderService.DIR}%"),
                "${MediaStore.Audio.Media.DATE_ADDED} DESC"
            )?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    out += Rec(
                        ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id),
                        c.getString(1) ?: "?",
                        if (c.isNull(2)) 0L else c.getLong(2)
                    )
                }
            }
        } catch (e: Exception) {
            Logger.log("ERROR", "loadList: ${e.message}")
        }
        recs = out
        list.adapter = ArrayAdapter(
            this, android.R.layout.simple_list_item_1,
            out.map { "${it.name}   (${fmt(it.dur)})" }
        )
    }

    private fun fmt(ms: Long): String {
        val s = ms / 1000
        return "%d:%02d".format(s / 60, s % 60)
    }

    private fun play(r: Rec) {
        if (RecorderService.recording) {
            toast("ابتدا ضبط را متوقف کنید")
            return
        }
        stopPlay()
        try {
            val mp = MediaPlayer()
            mp.setDataSource(this, r.uri)
            mp.setOnCompletionListener { stopPlay() }
            mp.prepare()
            mp.start()
            player = mp
            playingName = r.name
            Logger.log("PLAY", "playing ${r.name}")
        } catch (e: Exception) {
            Logger.log("ERROR", "play: ${e.message}")
            toast("پخش نشد")
        }
        refresh()
    }

    private fun stopPlay() {
        try { player?.stop() } catch (_: Exception) {}
        try { player?.release() } catch (_: Exception) {}
        player = null
        playingName = null
        if (::status.isInitialized) refresh()
    }

    private fun showLog() {
        val tv = TextView(this).apply {
            text = "${Logger.path()}\n\n${Logger.tail(400, hideHb = true)}"
            textSize = 11f
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setTextIsSelectable(true)
            layoutDirection = View.LAYOUT_DIRECTION_LTR
        }
        val sv = ScrollView(this).apply { addView(tv) }
        AlertDialog.Builder(this).setTitle("لاگ برنامه").setView(sv).setPositiveButton("بستن", null).show()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
