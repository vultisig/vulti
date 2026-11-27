// Every screen of docs/APP-UI.md, built with classic Views in code. One page
// per Screen: a page is rebuilt when the screen changes and refreshed in place
// when only data changes (list contents, link status), so typed text survives.
package com.vulti.app

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.vulti.engine.Sort
import com.vulti.engine.pendingBanner
import com.vulti.engine.updateTarget
import com.vulti.engine.visibleEntries
import uniffi.vulti_ffi.Credential
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.SaveResolution
import java.text.DateFormat
import java.util.Date

const val EXTRA_SAVE_TOKEN = "com.vulti.app.SAVE_TOKEN"

class MainActivity : FragmentActivity(), Ui {
    private lateinit var controller: Controller
    private lateinit var content: FrameLayout
    private var shown: Screen? = null
    private var refresh: (() -> Unit)? = null
    private var scanner: QrScanner? = null
    private var preview: PreviewView? = null

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startScanner() else controller.cancel()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        controller = Controller.get(this)
        controller.onWifi = ::onWifi
        content = FrameLayout(this)
        // targetSdk 36 is edge-to-edge: keep content clear of the system bars and the keyboard.
        content.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(content)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (!controller.back()) finish() }
        })
        handleSaveIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleSaveIntent(intent)
    }

    private fun handleSaveIntent(intent: Intent?) {
        val r = SaveHandoff.take(intent?.getStringExtra(EXTRA_SAVE_TOKEN)) ?: return
        controller.openSave(r.site, r.username, r.password)
    }

    private val wifiWatcher = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = runOnUiThread { render(false) }
        override fun onLost(network: Network) = runOnUiThread { render(false) }
    }

    private fun connectivity() = getSystemService(ConnectivityManager::class.java)

    /** Other devices are found over the local network, so mobile data is no use. */
    @Suppress("DEPRECATION")
    private fun onWifi(): Boolean {
        val cm = connectivity()
        return cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
    }

    private fun noWifi(): String? = if (onWifi()) null else Controller.NO_WIFI

    override fun onStart() {
        super.onStart()
        controller.ui = this
        controller.onChange = { full -> render(full) }
        connectivity().registerNetworkCallback(
            NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), wifiWatcher)
        render(true)
    }

    override fun onStop() {
        if (controller.ui === this) controller.ui = null
        controller.onChange = null
        connectivity().unregisterNetworkCallback(wifiWatcher)
        stopScanner()
        shown = null
        super.onStop()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        controller.touch()
    }

    // ------------------------------------------------------------ biometrics

    override fun authenticate(title: String, done: (Boolean) -> Unit) = Biometrics.prompt(this, title, done)

    // ------------------------------------------------------------- rendering

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun secure(on: Boolean) {
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    private fun render(full: Boolean) {
        val s = controller.screen
        // Same screen: refresh in place (data changed, or the same screen shown again).
        if (s == shown) { refresh?.invoke(); return }
        if (s != Screen.Scan) stopScanner()
        shown = s
        refresh = null
        val keepOn = s is Screen.Busy || s is Screen.ShowCode || s is Screen.Ask || s == Screen.Scan
        if (keepOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Screens that show passwords (or a QR secret) are kept out of screenshots and recents.
        secure(s is Screen.Home || s is Screen.AddLocked || s is Screen.Detail || s is Screen.Edit ||
            s is Screen.Pending || s is Screen.ShowCode || s == Screen.VaultList)
        content.removeAllViews()
        content.addView(when (s) {
            Screen.NoVault -> noVault()
            Screen.Scan -> scan()
            is Screen.Busy -> busy(s)
            is Screen.Ask -> ask(s)
            is Screen.ShowCode -> showCode(s)
            is Screen.Result -> result(s)
            is Screen.Home -> home(s)
            is Screen.AddLocked -> addLocked(s)
            Screen.VaultList -> vaultList()
            is Screen.Detail -> detail(s)
            is Screen.Edit -> edit(s)
            Screen.Pending -> pending()
            Screen.SettingsPage -> settings()
        }, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    // ---------------------------------------------------------- view helpers

    private fun column(gravity: Int = Gravity.CENTER_HORIZONTAL) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        this.gravity = gravity
        setPadding(dp(24), dp(16), dp(24), dp(16))
    }

    private fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }

    private fun scroll(child: View) = ScrollView(this).apply { isFillViewport = true; addView(child) }

    private fun LinearLayout.text(t: String, size: Float = 16f, bold: Boolean = false, center: Boolean = false, top: Int = 8): TextView =
        TextView(this@MainActivity).apply {
            text = t; textSize = size
            if (bold) typeface = Typeface.DEFAULT_BOLD
            if (center) gravity = Gravity.CENTER
        }.also { addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(top) }) }

    /** One short line of guidance; hidden when there is nothing to say. Update it with [set]. */
    private fun LinearLayout.hint(t: String?): TextView = text("", 15f, center = true, top = 12).apply { alpha = 0.75f; set(t) }

    private fun TextView.set(t: String?) {
        text = t ?: ""
        visibility = if (t.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    private fun LinearLayout.title(t: String) = text(t, 22f, bold = true, center = true, top = 8).apply { setPadding(0, dp(8), 0, dp(16)) }

    private fun button(label: String, primary: Boolean = true, action: () -> Unit): Button =
        (if (primary) Button(this) else Button(this, null, android.R.attr.borderlessButtonStyle)).apply {
            text = label; isAllCaps = false; textSize = if (primary) 18f else 16f
            setOnClickListener { action() }
        }

    private fun LinearLayout.add(v: View, height: Int = WRAP_CONTENT, top: Int = 8, weight: Float = 0f): View {
        addView(v, LinearLayout.LayoutParams(if (weight > 0 && orientation == LinearLayout.HORIZONTAL) 0 else MATCH_PARENT,
            if (weight > 0 && orientation == LinearLayout.VERTICAL) 0 else height, weight).apply { topMargin = dp(top) })
        return v
    }

    private fun LinearLayout.primary(label: String, action: () -> Unit) = add(button(label, true, action), dp(56), 12)
    private fun LinearLayout.secondary(label: String, action: () -> Unit) = add(button(label, false, action), dp(48), 4)

    private fun LinearLayout.spacer() = add(View(this@MainActivity), weight = 1f, top = 0)

    private fun field(hint: String, value: String = "", kind: Int = InputType.TYPE_CLASS_TEXT, secret: Boolean = false) = EditText(this).apply {
        this.hint = hint
        setText(value)
        inputType = if (secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else kind
        isSingleLine = true
        // Vulti's own fields must not trigger autofill (including itself).
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
    }

    private fun LinearLayout.label(t: String) = text(t, 13f, top = 16).apply { alpha = 0.6f }

    private fun big(t: String) = TextView(this).apply { text = t; textSize = 72f; gravity = Gravity.CENTER }

    /** A value with Copy (and Show/Hide for a password). */
    private fun LinearLayout.copyRow(value: String, secret: Boolean) {
        val r = row()
        val tv = TextView(this@MainActivity).apply {
            text = value; textSize = 17f
            if (secret) { transformationMethod = PasswordTransformationMethod.getInstance(); typeface = Typeface.MONOSPACE }
        }
        r.addView(tv, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        if (secret) {
            val reveal = button("Show", false) {}
            reveal.setOnClickListener {
                val hidden = tv.transformationMethod != null
                tv.transformationMethod = if (hidden) null else PasswordTransformationMethod.getInstance()
                reveal.text = if (hidden) "Hide" else "Show"
            }
            r.addView(reveal, LinearLayout.LayoutParams(WRAP_CONTENT, dp(48)))
        }
        r.addView(button("Copy", false) { Clip.copy(this@MainActivity, value, secret) }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(48)))
        add(r, top = 2)
    }

    // ------------------------------------------------------------- no vault

    private fun noVault(): View = column().apply {
        title("Vulti")
        spacer()
        val hintView = hint(noWifi() ?: "Click Create vault on your Mac first")
        refresh = { hintView.set(noWifi() ?: "Click Create vault on your Mac first") }
        primary("Scan") { controller.startScan() }
    }

    // ------------------------------------------------------------------ scan

    private fun scan(): View = column().apply {
        val hintView = hint(noWifi() ?: "Point at the QR")
        val pv = PreviewView(this@MainActivity).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
        preview = pv
        add(pv, weight = 1f, top = 12)
        secondary("Cancel") { controller.cancel() }
        refresh = { hintView.set(noWifi() ?: "Point at the QR") }
        post { startScanner() }
    }

    private fun startScanner() {
        val pv = preview ?: return
        if (scanner != null) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            cameraPermission.launch(Manifest.permission.CAMERA)
            return
        }
        scanner = QrScanner(this, this, pv) { qr ->
            stopScanner()
            controller.scanned(qr)
        }.also { it.start() }
    }

    private fun stopScanner() {
        scanner?.stop()
        scanner = null
    }

    // ----------------------------------------------------- busy / ask / result

    private fun busy(s: Screen.Busy): View = column(Gravity.CENTER).apply {
        spacer()
        if (s.done) add(big("✓")) else add(ProgressBar(this@MainActivity).apply { isIndeterminate = true }, top = 0)
        s.title?.let { text(it, 20f, center = true, top = 16) }
        val hintView = hint(noWifi() ?: s.hint)
        refresh = { hintView.set(noWifi() ?: s.hint) }
        spacer()
        secondary("Cancel") { controller.cancel() }
    }

    private fun ask(s: Screen.Ask): View = column(Gravity.CENTER).apply {
        spacer()
        text("Unlock with ${s.name}?", 24f, center = true)
        spacer()
        primary("Unlock") { controller.approve(s.name) }
        secondary("Cancel") { controller.deny() }
    }

    private fun showCode(s: Screen.ShowCode): View = column(Gravity.CENTER).apply {
        spacer()
        val side = minOf(resources.displayMetrics.widthPixels - dp(48), dp(320))
        add(ImageView(this@MainActivity).apply { setImageBitmap(qrBitmap(s.qr, side)) }, side, 0)
        val hintView = hint(noWifi() ?: "Scan with a phone")
        refresh = { hintView.set(noWifi() ?: "Scan with a phone") }
        spacer()
        secondary("Cancel") { controller.cancel() }
    }

    private fun result(s: Screen.Result): View = column(Gravity.CENTER).apply {
        spacer()
        add(big(if (s.ok) "✓" else "✕"))
        text(s.line, 18f, center = true, top = 12)
        spacer()
        primary("Done") { controller.home() }
    }

    // ------------------------------------------------------------ locked home

    private fun home(s: Screen.Home): View = scroll(column().apply {
        title("Vulti")
        val site = field("Site, e.g. bank.com", s.found?.site ?: s.notFound ?: "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        site.imeOptions = EditorInfo.IME_ACTION_GO
        site.setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_GO) { controller.get(site.text.toString()); true } else false }
        val getRow = row()
        getRow.addView(site, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        getRow.addView(button("Get") { controller.get(site.text.toString()) }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(56)))
        add(getRow)
        s.found?.credentials?.forEach { c: Credential ->
            label("Username")
            copyRow(c.username, false)
            label("Password")
            copyRow(c.password, true)
        }
        if (s.notFound != null) {
            text("None found", 17f, top = 16)
            secondary("Add") { controller.openAddLocked(site = s.notFound) }
        }
        s.note?.let { text(it, 16f, top = 16) }
        if (s.notFound == null) secondary("Add") { controller.openAddLocked() }
        spacer()
        label("Unlock").gravity = Gravity.CENTER
        val hintView = hint(noWifi())
        refresh = { hintView.set(noWifi()) }
        primary("Scan") { controller.startScan() }
        secondary("Show code") { controller.showCode() }
    })

    private fun addLocked(s: Screen.AddLocked): View = scroll(column().apply {
        title("Add")
        val site = field("Site", s.site, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val user = field("Username", s.username)
        val pass = field("Password", s.password, secret = true)
        add(site); add(user); add(pass)
        val error = text("", 15f).apply { setTextColor(Color.RED); visibility = View.GONE }
        primary("Save") {
            controller.saveLocked(site.text.toString(), user.text.toString(), pass.text.toString()) {
                error.text = it; error.visibility = View.VISIBLE
            }
        }
    })

    // ----------------------------------------------------------- vault list

    private fun dot(linked: Boolean) = TextView(this).apply {
        text = "●"; textSize = 12f
        setTextColor(if (linked) Color.rgb(0x2e, 0xb8, 0x4f) else Color.GRAY)
    }

    private fun linkStatus(): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val r = row()
        val d = dot(false)
        val t = TextView(this).apply { textSize = 14f; setPadding(dp(6), 0, 0, 0) }
        r.addView(d); r.addView(t)
        val synced = TextView(this).apply { textSize = 12f; alpha = 0.6f }
        box.addView(r); box.addView(synced)
        fun update() {
            val l = controller.link
            val linked = l?.linked == true
            d.setTextColor(if (linked) Color.rgb(0x2e, 0xb8, 0x4f) else Color.GRAY)
            t.text = if (linked) "Linked to ${l.peerName}" else "Not linked"
            val at = l?.syncedAtMs ?: 0L
            synced.text = if (at > 0) "Synced ${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(at))}" else ""
            synced.visibility = if (at > 0) View.VISIBLE else View.GONE
        }
        update()
        box.tag = Runnable { update() }
        return box
    }

    private fun vaultList(): View = column(Gravity.NO_GRAVITY).apply {
        setPadding(dp(16), dp(8), dp(16), dp(8))
        val top = row()
        val status = linkStatus()
        top.addView(status, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        top.addView(button("⚙", false) { controller.openSettings() }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(48)))
        top.addView(button("Lock", false) { controller.lockPressed() }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(48)))
        add(top, top = 0)

        val search = field("Search", controller.query)
        val sort = Spinner(this@MainActivity).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, Sort.entries.map { it.label })
            setSelection(controller.sort.ordinal)
        }
        val bar = row()
        bar.addView(search, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        bar.addView(sort, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        add(bar)

        val banner = button("", false) { controller.openPending() }
        add(banner, dp(48), 4)

        val empty = column(Gravity.CENTER).apply {
            text("No logins yet", 18f, center = true)
            add(button("+") { controller.openEdit(null) }.apply { textSize = 32f }, dp(72), 16)
        }
        val adapter = EntryAdapter()
        val list = ListView(this@MainActivity).apply {
            this.adapter = adapter
            onItemClickListener = AdapterView.OnItemClickListener { _, _, pos, _ -> controller.openDetail(adapter.items[pos].id) }
        }
        val frame = FrameLayout(this@MainActivity)
        frame.addView(list, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        frame.addView(empty, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        val waiting = ProgressBar(this@MainActivity).apply { isIndeterminate = true }
        frame.addView(waiting, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        add(frame, weight = 1f)
        val plus = add(button("+") { controller.openEdit(null) }.apply { textSize = 24f }, dp(56), 8)

        fun update() {
            (status.tag as Runnable).run()
            val v = controller.vault
            val ready = v?.ready == true
            val all = controller.entries()
            adapter.items = visibleEntries(all, controller.query, controller.sort)
            adapter.notifyDataSetChanged()
            waiting.visibility = if (ready) View.GONE else View.VISIBLE
            empty.visibility = if (ready && all.isEmpty()) View.VISIBLE else View.GONE
            list.visibility = if (all.isEmpty()) View.GONE else View.VISIBLE
            plus.visibility = if (ready && all.isEmpty()) View.GONE else View.VISIBLE
            val b = pendingBanner(v?.contents?.pending?.size ?: 0)
            banner.text = b ?: ""
            banner.visibility = if (b == null) View.GONE else View.VISIBLE
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { controller.query = s.toString(); update() }
        })
        sort.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                controller.sort = Sort.entries[position]; update()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        update()
        refresh = ::update
    }

    private inner class EntryAdapter : BaseAdapter() {
        var items: List<Entry> = emptyList()
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val v = (convertView as? LinearLayout) ?: LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(4), dp(10), dp(4), dp(10))
                addView(TextView(this@MainActivity).apply { textSize = 17f })
                addView(TextView(this@MainActivity).apply { textSize = 14f; alpha = 0.7f })
            }
            val e = items[position]
            (v.getChildAt(0) as TextView).text = e.host.ifEmpty { "—" }
            (v.getChildAt(1) as TextView).text = e.username
            return v
        }
    }

    // ---------------------------------------------------------------- detail

    private fun detail(s: Screen.Detail): View {
        val e = controller.vault?.entry(s.id) ?: return column().apply { text("") }
        return scroll(column(Gravity.NO_GRAVITY).apply {
            title(e.host.ifEmpty { "—" })
            label("Username"); copyRow(e.username, false)
            label("Password"); copyRow(e.password, true)
            if (e.notes.isNotEmpty()) { label("Notes"); text(e.notes, 16f, top = 2).setTextIsSelectable(true) }
            if (e.createdAt > 0u) text("Added ${DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(e.createdAt.toLong() * 1000))}", 14f, top = 20).alpha = 0.6f
            spacer()
            primary("Edit") { controller.openEdit(e.id) }
            add(button("Delete", false) {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Delete ${e.host}?")
                    .setPositiveButton("Delete") { _, _ -> controller.delete(e.id) }
                    .setNegativeButton("Cancel", null)
                    .show()
            }.apply { setTextColor(Color.RED) }, dp(48), 4)
            // The entry may change or vanish through the link.
            refresh = { if (controller.vault?.entry(s.id) != e) { shown = null; render(true) } }
        })
    }

    // ------------------------------------------------------------------ edit

    private fun edit(s: Screen.Edit): View = scroll(column(Gravity.NO_GRAVITY).apply {
        val old = s.id?.let { controller.vault?.entry(it) }
        title(if (old == null) "Add" else "Edit")
        val site = field("Site", old?.host ?: s.site, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val user = field("Username", old?.username ?: s.username)
        val pass = field("Password", old?.password ?: s.password, secret = true)
        val notes = field("Notes", old?.notes ?: "").apply {
            isSingleLine = false
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 2
        }
        add(site); add(user); add(pass); add(notes)
        val quick = Switch(this@MainActivity).apply { text = "Quick access"; isChecked = old?.quick ?: true; textSize = 16f }
        add(quick, top = 16)
        val error = text("", 15f).apply { setTextColor(Color.RED); visibility = View.GONE }
        spacer()
        primary("Save") {
            controller.saveEntry(s.id, site.text.toString(), user.text.toString(), pass.text.toString(), notes.text.toString(), quick.isChecked) {
                error.text = it; error.visibility = View.VISIBLE
            }
        }
    })

    // --------------------------------------------------------------- pending

    private fun pending(): View = scroll(column(Gravity.NO_GRAVITY).apply {
        val items = controller.vault?.contents?.pending ?: emptyList()
        title(pendingBanner(items.size) ?: "")
        for (p in items) {
            text(p.host, 18f, bold = true, top = 20)
            text(p.username, 15f, top = 2).alpha = 0.7f
            val r = row()
            val target = updateTarget(p.matches)
            r.addView(button("Update", false) { target?.let { controller.resolve(p, SaveResolution.Update(it)) } }.apply { isEnabled = target != null },
                LinearLayout.LayoutParams(0, dp(48), 1f))
            r.addView(button("Keep both", false) { controller.resolve(p, SaveResolution.AddAsNew) }, LinearLayout.LayoutParams(0, dp(48), 1f))
            r.addView(button("Discard", false) { controller.resolve(p, SaveResolution.Reject) }, LinearLayout.LayoutParams(0, dp(48), 1f))
            add(r, top = 4)
        }
        refresh = { shown = null; render(true) }
    })

    // -------------------------------------------------------------- settings

    private fun settings(): View = scroll(column(Gravity.NO_GRAVITY).apply {
        title("Settings")
        label("Auto-lock")
        val group = RadioGroup(this@MainActivity)
        for (m in listOf(1, 5, 15)) {
            group.addView(RadioButton(this@MainActivity).apply {
                id = View.generateViewId(); text = "$m minutes"; textSize = 16f
                isChecked = controller.autoLockMinutes == m
                setOnClickListener { controller.autoLockMinutes = m }
            })
        }
        add(group, top = 2)
        label("This device")
        text("Device ${controller.deviceId ?: "?"} of 3", 16f, top = 2)
        val storage = text("", 16f, top = 2)
        Thread { val l = keyStorage(); runOnUiThread { storage.text = l.label } }.start()
        spacer()
        add(button("Delete vault") { confirmDelete() }.apply {
            backgroundTintList = ColorStateList.valueOf(Color.rgb(0xd3, 0x2f, 0x2f)); setTextColor(Color.WHITE)
        }, dp(56), 24)
        text("Your other two devices keep the vault.", 14f, center = true, top = 8).alpha = 0.7f
    })

    private fun confirmDelete() {
        val input = EditText(this).apply {
            hint = "DELETE"; isSingleLine = true
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val box = FrameLayout(this).apply { setPadding(dp(24), dp(8), dp(24), 0); addView(input) }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Type DELETE to delete this device's vault")
            .setView(box)
            .setPositiveButton("Delete vault") { _, _ -> controller.deleteVault() }
            .setNegativeButton("Cancel", null)
            .show()
        val ok = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        ok.isEnabled = false
        ok.setTextColor(Color.RED)
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { ok.isEnabled = s.toString() == "DELETE" }
        })
    }
}
