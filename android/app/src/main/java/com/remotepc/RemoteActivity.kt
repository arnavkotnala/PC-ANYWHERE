package com.remotepc

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONObject

/** The control screen: live desktop, gesture input, and an on-screen key bar. */
class RemoteActivity : AppCompatActivity(), RemoteClient.Listener, ScreenView.InputSink {

    private lateinit var screen: ScreenView
    private lateinit var statusBar: TextView
    private lateinit var sink: EditText
    private lateinit var client: RemoteClient

    private var modeBtn: Button? = null
    private var keyBarScroll: HorizontalScrollView? = null

    /** Sticky modifiers: held until the next key, or until tapped off. */
    private val stickyMods = linkedSetOf<Int>()
    private val modButtons = HashMap<Int, Button>()
    private var suppressWatcher = false
    private var started = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_remote)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        goImmersive()

        screen = findViewById(R.id.screen)
        statusBar = findViewById(R.id.statusBar)
        sink = findViewById(R.id.keyboardSink)
        keyBarScroll = findViewById(R.id.keyBarScroll)
        screen.sink = this

        applyInsets()
        buildKeyBar(findViewById(R.id.keyBar))
        wireToolbar()
        wireKeyboardSink()

        val server = intent.getStringExtra("server") ?: ""
        val key = intent.getStringExtra("key") ?: ""
        client = RemoteClient(server, key, this)
        client.connect()
    }

    private fun goImmersive() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.hide(android.view.WindowInsets.Type.statusBars())
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_FULLSCREEN
        }
    }

    /**
     * Drawing edge to edge is mandatory from targetSdk 35, so the toolbar would
     * otherwise sit underneath the navigation bar -- completely unreachable with
     * 3-button navigation -- and under the soft keyboard once it opens. Pad the
     * bars by whichever inset is larger rather than letting the window shrink.
     */
    private fun applyInsets() {
        val bottom = findViewById<View>(R.id.bottomBar)
        ViewCompat.setOnApplyWindowInsetsListener(bottom) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, maxOf(nav.bottom, ime.bottom))
            insets
        }
        ViewCompat.setOnApplyWindowInsetsListener(statusBar) { v, insets ->
            val bars: Insets = insets.getInsets(
                WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(maxOf(v.paddingLeft, bars.left), bars.top,
                maxOf(v.paddingRight, bars.right), v.paddingBottom)
            insets
        }
        ViewCompat.requestApplyInsets(bottom)
    }

    // ------------------------------------------------------------ toolbar --

    private fun wireToolbar() {
        modeBtn = findViewById(R.id.modeBtn)
        modeBtn?.setOnClickListener {
            screen.mode = if (screen.mode == ScreenView.Mode.TOUCH)
                ScreenView.Mode.PAN else ScreenView.Mode.TOUCH
            modeBtn?.setText(
                if (screen.mode == ScreenView.Mode.TOUCH) R.string.mode_touch else R.string.mode_pan
            )
        }

        findViewById<Button>(R.id.kbBtn).setOnClickListener { toggleKeyboard() }
        findViewById<Button>(R.id.keysBtn).setOnClickListener {
            val s = keyBarScroll ?: return@setOnClickListener
            s.visibility = if (s.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        findViewById<Button>(R.id.fitBtn).setOnClickListener { screen.fitToScreen() }
        findViewById<Button>(R.id.zoomInBtn).setOnClickListener { screen.zoomBy(1.3f) }
        findViewById<Button>(R.id.zoomOutBtn).setOnClickListener { screen.zoomBy(1f / 1.3f) }
        findViewById<Button>(R.id.refreshBtn).setOnClickListener { client.send(Proto.refresh()) }
        findViewById<Button>(R.id.disconnectBtn).setOnClickListener { finish() }
    }

    private fun toggleKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        sink.isFocusableInTouchMode = true
        sink.requestFocus()
        imm.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0)
    }

    // ----------------------------------------------------------- key bar --

    private fun buildKeyBar(bar: LinearLayout) {
        fun btn(label: String, onClick: (Button) -> Unit): Button {
            val b = Button(this, null, 0, R.style.KeyBtn)
            b.text = label
            b.setOnClickListener { onClick(b) }
            bar.addView(b)
            return b
        }

        fun modBtn(label: String, vk: Int) {
            val b = btn(label) { toggleMod(vk) }
            modButtons[vk] = b
        }

        fun tapBtn(label: String, vk: Int) = btn(label) { tapWithMods(vk) }
        fun comboBtn(label: String, vks: IntArray) = btn(label) { client.send(Proto.combo(vks)) }

        modBtn("Ctrl", VK.CONTROL)
        modBtn("Alt", VK.MENU)
        modBtn("Shift", VK.SHIFT)
        modBtn("Win", VK.LWIN)
        tapBtn("Esc", VK.ESCAPE)
        tapBtn("Tab", VK.TAB)
        tapBtn("⏎", VK.RETURN)
        tapBtn("⌫", VK.BACK)
        tapBtn("Del", VK.DELETE)
        tapBtn("←", VK.LEFT)
        tapBtn("↑", VK.UP)
        tapBtn("↓", VK.DOWN)
        tapBtn("→", VK.RIGHT)
        tapBtn("Home", VK.HOME)
        tapBtn("End", VK.END)
        tapBtn("PgUp", VK.PRIOR)
        tapBtn("PgDn", VK.NEXT)
        tapBtn("F5", VK.F5)
        tapBtn("F11", VK.F11)
        comboBtn("Alt+Tab", intArrayOf(VK.MENU, VK.TAB))
        comboBtn("Alt+F4", intArrayOf(VK.MENU, VK.F4))
        comboBtn("Ctrl+C", intArrayOf(VK.CONTROL, 'C'.code))
        comboBtn("Ctrl+V", intArrayOf(VK.CONTROL, 'V'.code))
        comboBtn("Ctrl+Z", intArrayOf(VK.CONTROL, 'Z'.code))
        comboBtn("Win+D", intArrayOf(VK.LWIN, 'D'.code))
    }

    private fun toggleMod(vk: Int) {
        if (stickyMods.contains(vk)) stickyMods.remove(vk) else stickyMods.add(vk)
        modButtons[vk]?.backgroundTintList =
            android.content.res.ColorStateList.valueOf(
                if (stickyMods.contains(vk)) 0xFF3B6EF5.toInt() else 0xFF33333C.toInt()
            )
    }

    private fun clearMods() {
        if (stickyMods.isEmpty()) return
        val copy = stickyMods.toList()
        stickyMods.clear()
        for (vk in copy) modButtons[vk]?.backgroundTintList =
            android.content.res.ColorStateList.valueOf(0xFF33333C.toInt())
    }

    /** Send [vk] with any sticky modifiers applied, then release them. */
    private fun tapWithMods(vk: Int) {
        if (stickyMods.isEmpty()) {
            client.send(Proto.key(true, vk))
            client.send(Proto.key(false, vk))
        } else {
            client.send(Proto.combo((stickyMods + vk).toIntArray()))
            clearMods()
        }
    }

    // ---------------------------------------------------------- keyboard --

    private fun wireKeyboardSink() {
        sink.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (suppressWatcher || s == null) return
                if (count > before) {
                    val added = s.subSequence(start + before, start + count).toString()
                    sendTyped(added)
                } else if (before > count) {
                    repeat(before - count) { tapWithMods(VK.BACK) }
                }
            }

            override fun afterTextChanged(e: Editable?) {
                // The sink is write-only; let it grow a little so the IME has
                // context to delete from, then quietly reset it.
                if (!suppressWatcher && e != null && e.length > 160) {
                    suppressWatcher = true
                    e.clear()
                    suppressWatcher = false
                }
            }
        })

        sink.setOnEditorActionListener { _, _, event ->
            // A single-line field reports Enter as an editor action; without
            // this, Return never reaches the PC from the soft keyboard.
            if (event == null || event.action == KeyEvent.ACTION_DOWN) tapWithMods(VK.RETURN)
            true
        }

        sink.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            // When the sink is empty the IME reports backspace as a key event
            // instead of a text change; handle only that case here so a single
            // press never produces two backspaces.
            if (keyCode == KeyEvent.KEYCODE_DEL) {
                if (sink.text.isEmpty()) { tapWithMods(VK.BACK); true } else false
            } else {
                val vk = VK.fromAndroid(keyCode)
                if (vk != 0) { tapWithMods(vk); true } else false
            }
        }
    }

    /**
     * Typed characters go as Unicode text, so the PC's keyboard layout does not
     * matter -- unless a modifier is held, which only makes sense as a real
     * key combination (Ctrl+C, not the character 'C').
     */
    private fun sendTyped(text: String) {
        if (stickyMods.isEmpty()) {
            client.send(Proto.text(text))
            return
        }
        for (ch in text) {
            val vk = VK.forChar(ch)
            if (vk != 0) client.send(Proto.combo((stickyMods + vk).toIntArray()))
            else client.send(Proto.text(ch.toString()))
        }
        clearMods()
    }

    // ------------------------------------------------- client callbacks --

    override fun sendInput(bytes: ByteArray) = client.send(bytes)

    override fun onStatus(text: String, connected: Boolean) {
        statusBar.text = text
        statusBar.setTextColor(if (connected) 0xFF7BE08A.toInt() else 0xFFE6C06A.toInt())
        if (connected) {
            // Tell the agent what this phone actually wants before it starts
            // encoding at defaults we would immediately have to change.
            client.send(
                Proto.quality(
                    intent.getIntExtra("quality", 55),
                    intent.getIntExtra("fps", 18),
                    intent.getIntExtra("width", 1280)
                )
            )
            statusBar.postDelayed({
                if (statusBar.text == text) statusBar.visibility = View.GONE
            }, 2500)
        } else {
            statusBar.visibility = View.VISIBLE
        }
    }

    override fun onFrame(frame: Proto.Frame) = screen.applyFrame(frame)

    override fun onInfo(json: String) {
        try {
            val o = JSONObject(json)
            statusBar.text = "Connected to ${o.optString("host", "PC")}"
        } catch (_: Exception) { }
    }

    override fun onFatal(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        statusBar.visibility = View.VISIBLE
        statusBar.text = message
        statusBar.setTextColor(0xFFE07B7B.toInt())
    }

    override fun onStop() {
        super.onStop()
        // Backgrounded: keep acking frames nobody can see and the free-tier
        // relay pays for it. Drop the socket and pick it up again in onStart.
        if (!isFinishing) client.close()
    }

    override fun onStart() {
        super.onStart()
        if (!isFinishing && started) client.connect()
        started = true
    }

    override fun onDestroy() {
        super.onDestroy()
        client.close()
        screen.release()
    }
}
