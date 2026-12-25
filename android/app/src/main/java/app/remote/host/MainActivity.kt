package app.remote.host

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.widget.ScrollView
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var url: EditText
    private lateinit var status: TextView
    private lateinit var home: LinearLayout
    private lateinit var share: LinearLayout
    private var sharing = false
    private val buttons = mutableMapOf<String, Button>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("app", MODE_PRIVATE)
        fun shape(color: String) = GradientDrawable().apply {
            setColor(Color.parseColor(color))
            cornerRadius = 64f
        }
        fun space() = LinearLayout.LayoutParams(-1, -2).apply { topMargin = 36 }
        fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun text(value: String, size: Float) = TextView(this).apply {
            text = value
            textSize = size
            setTextColor(Color.parseColor("#14142B"))
        }
        fun button(parent: LinearLayout, label: String, color: String, action: () -> Unit) = Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 20f
            minHeight = 180
            setTextColor(Color.parseColor(if (color == "#F1F1F7") "#14142B" else "#FFFFFF"))
            background = shape(color)
            setOnClickListener { action() }
            parent.addView(this, space())
        }
        val box = column().apply { setPadding(56, 112, 56, 56) }
        home = column()
        share = column()
        box.addView(home)
        box.addView(share)

        home.addView(text("What do you want to do?", 32f))
        url = EditText(this).apply {
            hint = "https://your server address"
            setText(prefs.getString("url", ""))
            setSingleLine()
            setTextColor(Color.parseColor("#14142B"))
        }
        home.addView(url, space())
        fun address(): String? {
            val value = url.text.toString().trim().trimEnd('/')
            if (!value.startsWith("https://")) {
                url.error = "Enter your https:// server address"
                return null
            }
            prefs.edit().putString("url", value).apply()
            return value
        }
        button(home, "\u2197  Share my screen", "#3A36E0") {
            if (address() != null) { sharing = true; render() }
        }.minHeight = 420
        button(home, "\u2199  Receive a screen", "#FF5A4E") {
            address()?.let { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("$it/#receive"))) }
        }.minHeight = 420

        share.addView(text("Share my screen", 32f))
        status = text("", 28f).apply {
            gravity = Gravity.CENTER
            setPadding(40, 96, 40, 96)
            background = shape("#F1F1F7")
        }
        share.addView(status, space())
        buttons["start"] = button(share, "Get a code", "#3A36E0") {
            val manager = getSystemService(MediaProjectionManager::class.java)
            startActivityForResult(manager.createScreenCaptureIntent(), 1)
        }
        buttons["approve"] = button(share, "Approve viewer", "#3A36E0") { send(ShareService.APPROVE) }
        buttons["reject"] = button(share, "Reject", "#FF5A4E") { send(ShareService.REJECT) }
        buttons["new"] = button(share, "New code", "#F1F1F7") { send(ShareService.NEW_CODE) }
        buttons["stop"] = button(share, "Stop sharing", "#FF5A4E") { send(ShareService.STOP) }
        buttons["back"] = button(share, "Back", "#F1F1F7") { sharing = false; render() }
        window.statusBarColor = Color.parseColor("#3A36E0")
        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.WHITE)
            addView(box)
        })

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 2)
        }
    }

    private fun send(action: String) {
        if (ShareService.running) {
            startService(Intent(this, ShareService::class.java).setAction(action))
        }
    }

    private fun render() {
        if (ShareService.running) sharing = true
        home.visibility = if (sharing) View.GONE else View.VISIBLE
        share.visibility = if (sharing) View.VISIBLE else View.GONE
        status.text = ShareService.status
        fun show(key: String, visible: Boolean) {
            buttons[key]?.visibility = if (visible) View.VISIBLE else View.GONE
        }
        show("start", !ShareService.running)
        show("approve", ShareService.pending)
        show("reject", ShareService.pending)
        show("new", ShareService.running && !ShareService.pending)
        show("stop", ShareService.running)
        show("back", !ShareService.running)
    }

    override fun onResume() {
        super.onResume()
        ShareService.listener = { runOnUiThread { render() } }
        render()
    }

    override fun onPause() {
        ShareService.listener = null
        super.onPause()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != 1 || resultCode != RESULT_OK || data == null) return
        val intent = Intent(this, ShareService::class.java)
            .putExtra("data", data)
            .putExtra("url", url.text.toString().trim().trimEnd('/'))
        startForegroundService(intent)
    }
}
