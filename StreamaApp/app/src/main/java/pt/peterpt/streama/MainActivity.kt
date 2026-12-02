package pt.peterpt.streama

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.Executors
import javax.net.ssl.SSLException

class MainActivity : Activity() {
    private val ui by lazy { Ui(this) }
    private val prefs by lazy { Prefs(this) }
    private val main = Handler(Looper.getMainLooper())
    private val bg = Executors.newFixedThreadPool(3)

    private lateinit var root: FrameLayout
    private lateinit var content: FrameLayout
    private lateinit var noticeView: TextView

    /** Screen stack: back goes to the previous screen. */
    private class Screen(val view: View, val key: String, val refresh: (() -> Unit)? = null)
    private val stack = ArrayList<Screen>()

    private var profileName = ""

    // ------------------------------------------------------------ lifecycle
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        L.res = resources
        Images.init(this)
        window.statusBarColor = Col.BG
        window.navigationBarColor = Col.BG
        root = FrameLayout(this).apply { setBackgroundColor(Col.BG) }
        content = FrameLayout(this)
        root.addView(content, FrameLayout.LayoutParams(MATCH, MATCH))
        noticeView = ui.tv("", 14f, Color.WHITE).apply {
            setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12))
            visibility = View.GONE
            setOnClickListener { visibility = View.GONE }
        }
        root.addView(noticeView, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM).apply {
            setMargins(ui.dp(12), 0, ui.dp(12), ui.dp(16))
        })
        setContentView(root)

        if (prefs.configured) {
            splash(t(R.string.connecting_to))
            val ports = if (prefs.knock) parsePorts(prefs.knockPorts) ?: emptyList() else emptyList()
            connect(prefs.server, prefs.user, prefs.pass, prefs.insecure, ports, null)
        } else {
            setupScreen(null)
        }
    }

    override fun onResume() {
        super.onResume()
        Session.listen { text, color -> notice(text, color) }
        // Back from the player: refresh the screen on top (resume position, Continue Watching).
        stack.lastOrNull()?.refresh?.invoke()
    }

    override fun onPause() {
        super.onPause()
        Session.listen(null)
    }

    override fun onDestroy() {
        super.onDestroy()
        bg.shutdown()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (stack.size > 1) {
            stack.removeAt(stack.size - 1)
            content.removeAllViews()
            content.addView(stack.last().view)
            stack.last().refresh?.invoke()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    // ------------------------------------------------------------ helpers
    private fun show(view: View, key: String, replaceAll: Boolean = false, refresh: (() -> Unit)? = null) {
        hideKeyboard()
        if (replaceAll) stack.clear()
        if (stack.isNotEmpty() && stack.last().key == key) stack.removeAt(stack.size - 1)
        stack.add(Screen(view, key, refresh))
        content.removeAllViews()
        content.addView(view)
    }

    private fun <T> task(work: () -> T, done: (T?, Exception?) -> Unit) {
        bg.execute {
            var r: T? = null
            var err: Exception? = null
            try {
                r = work()
            } catch (e: Exception) {
                err = e
            }
            val rr = r
            val ee = err
            main.post { if (!isFinishing) done(rr, ee) }
        }
    }

    private fun errText(e: Exception?): String = when {
        e == null -> ""
        e is ApiException && e.kind == "login" -> t(R.string.login_refused) + (e.message ?: "")
        e is ApiException && e.kind == "session" -> t(R.string.err_session)
        e is UnknownHostException -> t(R.string.err_host)
        e is ConnectException -> t(R.string.err_connect)
        e is SocketTimeoutException -> t(R.string.err_timeout)
        e is SSLException -> t(R.string.err_ssl)
        else -> e.message ?: e.javaClass.simpleName
    }

    private val hideNotice = Runnable { noticeView.visibility = View.GONE }

    fun notice(text: String, color: Int) {
        noticeView.text = text
        noticeView.background = ui.round(Col.PANEL, 12, color)
        noticeView.setTextColor(color)
        noticeView.visibility = View.VISIBLE
        main.removeCallbacks(hideNotice)
        main.postDelayed(hideNotice, if (color == Col.RED) 9000L else 5000L)
    }

    private fun hideKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        currentFocus?.let { imm.hideSoftInputFromWindow(it.windowToken, 0) }
    }

    private fun splash(text: String) {
        val box = ui.vbox(24).apply { gravity = Gravity.CENTER }
        box.addView(logo(96), ui.lp(ui.dp(96), ui.dp(96)))
        box.addView(ui.tv("Streama", 34f, Col.TEXT, true).apply { gravity = Gravity.CENTER }, ui.lpm(WRAP, WRAP, 0, 8, 0, 0))
        box.addView(ProgressBar(this).apply {
            indeterminateTintList = ColorStateList.valueOf(Col.ACCENT)
        }, ui.lpm(ui.dp(48), ui.dp(48), 0, 24, 0, 12))
        box.addView(ui.tv(text, 14f, Col.DIM).apply { gravity = Gravity.CENTER })
        show(box, "splash", replaceAll = true)
    }

    private fun topBar(title: String, back: Boolean): LinearLayout {
        val bar = ui.hbox().apply {
            setBackgroundColor(Col.PANEL)
            setPadding(ui.dp(4), ui.dp(4), ui.dp(8), ui.dp(4))
        }
        if (back) bar.addView(ui.icon(R.drawable.ic_back) { onBackPressedCompat() })
        else bar.addView(View(this), ui.lp(ui.dp(12), 1))
        bar.addView(ui.tv(title, 19f, Col.TEXT, true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }, ui.lp(0, WRAP, 1f))
        return bar
    }

    @Suppress("DEPRECATION")
    private fun onBackPressedCompat() = onBackPressed()

    private fun logo(sizeDp: Int): ImageView = ImageView(this).apply {
        setImageResource(R.drawable.ic_logo)
        scaleType = ImageView.ScaleType.FIT_CENTER
        layoutParams = LinearLayout.LayoutParams(ui.dp(sizeDp), ui.dp(sizeDp))
    }

    // ------------------------------------------------------------ about
    private fun aboutScreen() {
        val box = ui.vbox()
        box.addView(topBar(t(R.string.about), back = true), ui.lp(MATCH, WRAP))
        val scroll = ScrollView(this)
        val body = ui.vbox(24).apply { gravity = Gravity.CENTER_HORIZONTAL }
        scroll.addView(body)
        box.addView(scroll, ui.lp(MATCH, 0, 1f))

        val icon = ImageView(this).apply { setImageResource(R.mipmap.ic_launcher) }
        body.addView(icon, ui.lpm(ui.dp(104), ui.dp(104), 0, 12, 0, 12))
        body.addView(ui.tv("Streama", 28f, Col.TEXT, true).apply { gravity = Gravity.CENTER })
        val version = try {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        } catch (e: Exception) { "" }
        body.addView(ui.tv(t(R.string.version) + " " + version, 14f, Col.DIM).apply { gravity = Gravity.CENTER },
            ui.lpm(WRAP, WRAP, 0, 4, 0, 0))
        body.addView(ui.tv(t(R.string.about_desc), 15f, Col.TEXT).apply { gravity = Gravity.CENTER },
            ui.lpm(MATCH, WRAP, 0, 16, 0, 20))

        fun link(title: String, url: String) {
            val card = ui.vbox().apply {
                background = ui.round(Col.PANEL, 12, Col.LINE)
                setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)))
                    } catch (e: android.content.ActivityNotFoundException) {
                        notice(t(R.string.no_browser), Col.RED)
                    }
                }
            }
            card.addView(ui.tv(title, 13f, Col.DIM))
            card.addView(ui.tv(url, 15f, Col.ACCENT), ui.lpm(WRAP, WRAP, 0, 3, 0, 0))
            body.addView(card, ui.lpm(MATCH, WRAP, 0, 0, 0, 12))
        }
        body.addView(ui.tv(t(R.string.made_by) + " Pedro (peterpt)", 15f, Col.TEXT, true).apply { gravity = Gravity.CENTER },
            ui.lpm(MATCH, WRAP, 0, 0, 0, 12))
        link(t(R.string.app_source), "https://github.com/peterpt/streamap")
        link(t(R.string.streama_official), "https://github.com/streamaserver/streama")
        body.addView(ui.tv(t(R.string.language_note), 13f, Col.DIM).apply { gravity = Gravity.CENTER },
            ui.lpm(MATCH, WRAP, 0, 12, 0, 0))
        show(box, "about")
    }

    // ------------------------------------------------------------ setup / login
    private fun setupScreen(error: String?) {
        val scroll = ScrollView(this).apply { isFillViewport = true }
        val box = ui.vbox(24)
        scroll.addView(box)
        val head = ui.hbox()
        head.addView(logo(56), ui.lp(ui.dp(56), ui.dp(56)))
        head.addView(ui.tv("Streama", 34f, Col.TEXT, true), ui.lpm(WRAP, WRAP, 12, 0, 0, 0))
        box.addView(head, ui.lpm(WRAP, WRAP, 0, 24, 0, 6))
        box.addView(ui.tv(t(R.string.setup_subtitle), 15f, Col.DIM),
            ui.lpm(WRAP, WRAP, 0, 0, 0, 24))

        fun label(t: String) = box.addView(ui.tv(t, 13f, Col.DIM), ui.lpm(WRAP, WRAP, 2, 12, 0, 6))
        label(t(R.string.server_address))
        val server = ui.edit("http://192.168.1.10:8080", prefs.server)
        box.addView(server, ui.lp(MATCH, WRAP))
        label(t(R.string.username))
        val user = ui.edit(t(R.string.username_hint), prefs.user)
        box.addView(user, ui.lp(MATCH, WRAP))
        label(t(R.string.password))
        val pass = ui.edit("••••••", prefs.pass, password = true)
        box.addView(pass, ui.lp(MATCH, WRAP))
        val insecure = CheckBox(this).apply {
            text = t(R.string.accept_self_signed)
            setTextColor(Col.DIM)
            buttonTintList = ColorStateList.valueOf(Col.ACCENT)
            isChecked = prefs.insecure
        }
        box.addView(insecure, ui.lpm(WRAP, WRAP, 0, 12, 0, 0))

        // Port knocking: opens the Streama port for this phone's IP before login.
        val knock = CheckBox(this).apply {
            text = t(R.string.knock_enable)
            setTextColor(Col.DIM)
            buttonTintList = ColorStateList.valueOf(Col.ACCENT)
            isChecked = prefs.knock
        }
        box.addView(knock, ui.lpm(WRAP, WRAP, 0, 4, 0, 0))
        val knockBox = ui.vbox().apply { visibility = if (prefs.knock) View.VISIBLE else View.GONE }
        knockBox.addView(ui.tv(t(R.string.knock_ports), 13f, Col.DIM), ui.lpm(WRAP, WRAP, 2, 6, 0, 6))
        val knockPorts = ui.edit(t(R.string.knock_hint), prefs.knockPorts).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        knockBox.addView(knockPorts, ui.lp(MATCH, WRAP))
        knockBox.addView(ui.tv(t(R.string.knock_note), 12f, Col.DIM), ui.lpm(MATCH, WRAP, 2, 6, 0, 0))
        box.addView(knockBox, ui.lp(MATCH, WRAP))
        knock.setOnCheckedChangeListener { _, on -> knockBox.visibility = if (on) View.VISIBLE else View.GONE }

        val status = ui.tv(error ?: "", 14f, if (error != null) Col.RED else Col.DIM)
        box.addView(status, ui.lpm(MATCH, WRAP, 2, 16, 0, 8))
        lateinit var go: TextView
        go = ui.btn(t(R.string.connect)) {
            val s = server.text.toString().trim()
            val u = user.text.toString().trim()
            val p = pass.text.toString()
            if (s.isEmpty() || u.isEmpty()) {
                status.setTextColor(Col.RED)
                status.text = t(R.string.fill_server_user)
                return@btn
            }
            val ports = if (knock.isChecked) parsePorts(knockPorts.text.toString()) else emptyList()
            if (ports == null) {
                status.setTextColor(Col.RED)
                status.text = t(R.string.knock_bad_ports)
                return@btn
            }
            prefs.knock = knock.isChecked
            prefs.knockPorts = knockPorts.text.toString().trim()
            // Keep what was typed even if this connection attempt fails.
            prefs.server = s
            prefs.user = u
            prefs.pass = p
            prefs.insecure = insecure.isChecked
            go.isEnabled = false
            go.alpha = 0.5f
            status.setTextColor(Col.AMBER)
            status.text = if (ports.isNotEmpty()) t(R.string.knocking) else t(R.string.connecting)
            connect(s, u, p, insecure.isChecked, ports) { err ->
                go.isEnabled = true
                go.alpha = 1f
                status.setTextColor(Col.RED)
                status.text = err
            }
        }
        box.addView(go, ui.lpm(MATCH, WRAP, 0, 8, 0, 0))
        box.addView(ui.tv(t(R.string.password_note),
            12f, Col.DIM), ui.lpm(MATCH, WRAP, 2, 18, 0, 0))
        show(scroll, "setup", replaceAll = true)
    }

    /**
     * Login, confirmed by the server's success:true, then TMDB settings and
     * profiles. onError == null means auto-connect at start-up (errors go to setup).
     */
    private fun connect(server: String, user: String, pass: String, insecure: Boolean, ports: List<Int>,
                        onError: ((String) -> Unit)?) {
        task({
            Api.configure(server, insecure)
            Api.knockPorts = ports
            Api.knock()          // port knock first (when set), then login
            Api.login(user, pass)
            Api.loadTmdbConfig()
            Api.profiles()
        }) { profiles, err ->
            if (err != null || profiles == null) {
                val msg = errText(err)
                if (onError != null) onError(msg) else setupScreen(msg)
                return@task
            }
            prefs.server = server
            prefs.user = user
            prefs.pass = pass
            prefs.insecure = insecure
            pickProfile(profiles, auto = true)
        }
    }

    // ------------------------------------------------------------ profiles
    private fun pickProfile(profiles: List<JSONObject>, auto: Boolean) {
        if (profiles.isEmpty()) {
            Api.profileId = null
            profileName = ""
            browseScreen()
            return
        }
        if (auto && profiles.size == 1) {
            useProfile(profiles[0])
            return
        }
        val box = ui.vbox(24).apply { gravity = Gravity.CENTER_HORIZONTAL }
        box.addView(ui.tv(t(R.string.whos_watching), 26f, Col.TEXT, true).apply {
            gravity = Gravity.CENTER
        }, ui.lpm(MATCH, WRAP, 0, 40, 0, 28))
        val colors = intArrayOf(Col.ACCENT, 0xFF94A3B8.toInt(), Col.GREEN, Col.AMBER, 0xFFC4B5FD.toInt(), 0xFFF9A8D4.toInt())
        var row: LinearLayout? = null
        profiles.forEachIndexed { i, p ->
            if (i % 3 == 0) {
                row = ui.hbox().apply { gravity = Gravity.CENTER }
                box.addView(row, ui.lp(MATCH, WRAP))
            }
            val name = p.str("profileName") ?: p.str("name") ?: "${t(R.string.profile)} ${p.idStr()}"
            val tile = ui.vbox().apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(ui.dp(10), ui.dp(10), ui.dp(10), ui.dp(10))
                isClickable = true
                setOnClickListener { useProfile(p) }
            }
            val faceColor = colors[i % colors.size]
            val face = ui.tv(name.take(1).uppercase(), 34f, if (isLight(faceColor)) Col.ON_ACCENT else Color.WHITE, true).apply {
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(faceColor)
                }
            }
            tile.addView(face, ui.lp(ui.dp(84), ui.dp(84)))
            tile.addView(ui.tv(name, 15f, Col.TEXT).apply { gravity = Gravity.CENTER }, ui.lpm(ui.dp(100), WRAP, 0, 8, 0, 0))
            row?.addView(tile)
        }
        val scroll = ScrollView(this)
        scroll.addView(box)
        show(scroll, "profiles", replaceAll = true)
    }

    private fun useProfile(p: JSONObject) {
        Api.profileId = p.idStr()
        profileName = p.str("profileName") ?: p.str("name") ?: ""
        prefs.profile = Api.profileId ?: ""
        browseScreen()
    }

    // ------------------------------------------------------------ browse
    private val tabs get() = listOf(
        "continue" to t(R.string.tab_continue),
        "movies" to t(R.string.tab_movies),
        "shows" to t(R.string.tab_shows),
        "generic" to t(R.string.tab_videos),
        "search" to t(R.string.tab_search),
    )
    private var tab = "continue"
    private val items = ArrayList<JSONObject>()
    private var total = 0
    private var loading = false
    private var generation = 0
    private lateinit var grid: GridView
    private lateinit var gridStatus: TextView
    private lateinit var searchBox: android.widget.EditText
    private val tabViews = HashMap<String, TextView>()
    private val adapter = PosterAdapter()
    private val searchRun = Runnable { runSearch() }

    private fun browseScreen() {
        val box = ui.vbox()
        val bar = ui.hbox().apply {
            setBackgroundColor(Col.PANEL)
            setPadding(ui.dp(16), ui.dp(6), ui.dp(4), ui.dp(6))
        }
        bar.addView(logo(30), ui.lp(ui.dp(30), ui.dp(30)))
        bar.addView(ui.tv("Streama", 21f, Col.TEXT, true), ui.lpm(0, WRAP, 10, 0, 0, 0).apply { weight = 1f })
        if (profileName.isNotEmpty()) bar.addView(ui.tv(profileName, 13f, Col.DIM))
        bar.addView(ui.icon(R.drawable.ic_search) { selectTab("search") })
        bar.addView(ui.icon(R.drawable.ic_more) { menu() })
        box.addView(bar, ui.lp(MATCH, WRAP))

        val tabRow = ui.hbox().apply { setPadding(ui.dp(8), ui.dp(6), ui.dp(8), ui.dp(6)) }
        tabViews.clear()
        for ((k, label) in tabs) {
            val t = ui.tv(label, 14f, Col.DIM, true).apply {
                setPadding(ui.dp(14), ui.dp(8), ui.dp(14), ui.dp(8))
                isClickable = true
                setOnClickListener { selectTab(k) }
            }
            tabViews[k] = t
            tabRow.addView(t, ui.lpm(WRAP, WRAP, 0, 0, 6, 0))
        }
        val tabScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        tabScroll.addView(tabRow)
        box.addView(tabScroll, ui.lp(MATCH, WRAP))

        searchBox = ui.edit(t(R.string.search_hint)).apply {
            visibility = View.GONE
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    main.removeCallbacks(searchRun)
                    main.postDelayed(searchRun, 350)
                }
            })
        }
        box.addView(searchBox, ui.lpm(MATCH, WRAP, 12, 0, 12, 6))

        val frame = FrameLayout(this)
        grid = GridView(this).apply {
            numColumns = GridView.AUTO_FIT
            columnWidth = ui.dp(112)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            horizontalSpacing = ui.dp(10)
            verticalSpacing = ui.dp(14)
            setPadding(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(16))
            clipToPadding = false
            selector = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            adapter = this@MainActivity.adapter
            setOnItemClickListener { _, _, pos, _ -> if (pos < items.size) openDetails(items[pos]) }
            setOnScrollListener(object : AbsListView.OnScrollListener {
                override fun onScrollStateChanged(view: AbsListView?, state: Int) {}
                override fun onScroll(view: AbsListView?, first: Int, visible: Int, count: Int) {
                    if (!loading && count > 0 && first + visible >= count - 6 && items.size < total &&
                        tab in listOf("movies", "shows", "generic")) loadPage(false)
                }
            })
        }
        frame.addView(grid, FrameLayout.LayoutParams(MATCH, MATCH))
        gridStatus = ui.tv("", 15f, Col.DIM).apply {
            gravity = Gravity.CENTER
            setPadding(ui.dp(24), ui.dp(24), ui.dp(24), ui.dp(24))
        }
        frame.addView(gridStatus, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.CENTER))
        box.addView(frame, ui.lp(MATCH, 0, 1f))

        show(box, "browse", replaceAll = true) {
            // Coming back to the browser: Continue Watching may have changed.
            if (tab == "continue") loadPage(true)
            else adapter.notifyDataSetChanged()
        }
        selectTab(tab)
    }

    private fun selectTab(k: String) {
        tab = k
        for ((key, v) in tabViews) {
            val on = key == k
            v.setTextColor(if (on) Col.ON_ACCENT else Col.DIM)
            v.background = if (on) ui.round(Col.ACCENT, 18) else null
        }
        if (k == "search") {
            searchBox.visibility = View.VISIBLE
            searchBox.requestFocus()
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(searchBox, InputMethodManager.SHOW_IMPLICIT)
            runSearch()
        } else {
            searchBox.visibility = View.GONE
            hideKeyboard()
            loadPage(true)
        }
    }

    private fun setGridStatus(text: String, color: Int = Col.DIM) {
        gridStatus.text = text
        gridStatus.setTextColor(color)
        gridStatus.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun loadPage(reset: Boolean) {
        val gen = if (reset) ++generation else generation
        val k = tab
        if (reset) {
            items.clear()
            total = 0
            adapter.notifyDataSetChanged()
            setGridStatus(t(R.string.loading))
        }
        loading = true
        val offset = items.size
        task({
            if (k == "continue") {
                val l = Api.continueWatching()
                Pair(l.size, l)
            } else Api.list(k, offset)
        }) { r, err ->
            if (gen != generation) return@task
            loading = false
            if (err != null || r == null) {
                setGridStatus(errText(err), Col.RED)
                return@task
            }
            total = r.first
            items.addAll(r.second)
            if (k == "continue") total = items.size
            adapter.notifyDataSetChanged()
            setGridStatus(if (items.isEmpty()) {
                if (k == "continue") t(R.string.empty_continue)
                else t(R.string.empty_list)
            } else "")
        }
    }

    private fun runSearch() {
        if (tab != "search") return
        val q = searchBox.text.toString().trim()
        val gen = ++generation
        items.clear()
        adapter.notifyDataSetChanged()
        if (q.length < 2) {
            total = 0
            setGridStatus(t(R.string.type_two_letters))
            return
        }
        setGridStatus(t(R.string.searching))
        task({ Api.search(q) }) { r, err ->
            if (gen != generation) return@task
            if (err != null || r == null) {
                setGridStatus(errText(err), Col.RED)
                return@task
            }
            items.addAll(r)
            total = items.size
            adapter.notifyDataSetChanged()
            setGridStatus(if (items.isEmpty()) t(R.string.no_results, q) else "")
        }
    }

    private fun menu() {
        val labels = arrayOf(
            t(R.string.switch_profile),
            t(R.string.subtitle_size),
            t(R.string.clear_covers),
            t(R.string.logout),
            t(R.string.about),
        )
        AlertDialog.Builder(this).setItems(labels) { _, which ->
            when (which) {
                0 -> task({ Api.profiles() }) { p, err ->
                    if (p != null) pickProfile(p, auto = false) else notice(errText(err), Col.RED)
                }
                1 -> {
                    val sizes = arrayOf(t(R.string.size_small), t(R.string.size_medium), t(R.string.size_large))
                    AlertDialog.Builder(this).setSingleChoiceItems(sizes, prefs.subSize) { d, w ->
                        prefs.subSize = w
                        d.dismiss()
                        notice(t(R.string.subtitle_size_saved) + sizes[w], Col.GREEN)
                    }.show()
                }
                2 -> {
                    Images.clear()
                    adapter.notifyDataSetChanged()
                    notice(t(R.string.covers_deleted), Col.GREEN)
                }
                3 -> {
                    Api.clearSession()
                    setupScreen(null)
                }
                4 -> aboutScreen()
            }
        }.show()
    }

    /** One poster card in the grid. */
    private class Card(val root: View, val img: ImageView, val title: TextView, val sub: TextView, val bar: ProgressBar)

    private inner class PosterAdapter : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(position: Int): Any = items[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val card = (convertView?.tag as? Card) ?: makeCard()
            val m = items[position]
            card.title.text = Api.title(m)
            val sub = Api.subtitleLine(m)
            card.sub.text = sub
            card.sub.visibility = if (sub.isEmpty()) View.GONE else View.VISIBLE
            val cur = m.optDouble("currentPlayTime", 0.0)
            val run = m.optDouble("runtime_s", 0.0)
            if (tab == "continue" && cur > 0 && run > 0) {
                card.bar.visibility = View.VISIBLE
                card.bar.progress = ((cur / run) * 100).toInt().coerceIn(1, 100)
            } else card.bar.visibility = View.GONE
            // Episodes in Continue Watching: show the show's poster.
            val art = if (Api.isEpisode(m)) (Api.showOf(m) ?: m) else m
            Images.load(card.img, Api.posterUrl(art) ?: Api.posterUrl(m), Api.cacheKey(art))
            return card.root
        }

        private fun makeCard(): Card {
            val box = ui.vbox()
            val img = AspectImageView(this@MainActivity, 1.5f).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = ui.round(Col.CARD, 10)
                clipToOutline = true
            }
            box.addView(img, ui.lp(MATCH, WRAP))
            val bar = ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progressTintList = ColorStateList.valueOf(Col.ACCENT)
                progressBackgroundTintList = ColorStateList.valueOf(Col.LINE)
            }
            box.addView(bar, ui.lpm(MATCH, ui.dp(4), 2, 4, 2, 0))
            val title = ui.tv("", 13f, Col.TEXT, true).apply {
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            box.addView(title, ui.lpm(MATCH, WRAP, 2, 6, 2, 0))
            val sub = ui.tv("", 12f, Col.DIM).apply { maxLines = 1 }
            box.addView(sub, ui.lpm(MATCH, WRAP, 2, 1, 2, 0))
            val card = Card(box, img, title, sub, bar)
            box.tag = card
            return card
        }
    }

    // ------------------------------------------------------------ details
    /**
     * Shows: /tvShow/show.json + episodes. Movies/episodes/videos: /video/show.json.
     * The details reply has no resume position, so carry it over from the clicked item.
     */
    private fun openDetails(m: JSONObject, replace: Boolean = false) {
        val id = m.idStr() ?: return
        val resume = m.optDouble("currentPlayTime", 0.0).toLong()
        val isShow = m.str("mediaType") == "tvShow"
        if (!replace) notice(t(R.string.loading), Col.DIM)
        task({
            if (isShow) {
                Pair(Api.showDetails(id), Api.episodes(id))
            } else {
                val v = Api.videoDetails(id)
                var eps: List<JSONObject>? = null
                if (Api.isEpisode(v) || Api.isEpisode(m)) {
                    val showId = (Api.showOf(v) ?: Api.showOf(m))?.idStr()
                    if (showId != null) eps = try { Api.episodes(showId) } catch (e: Exception) { null }
                }
                Pair(v, eps)
            }
        }) { r, err ->
            noticeView.visibility = View.GONE
            if (err != null || r == null) {
                notice(t(R.string.details_failed) + errText(err), Col.RED)
                return@task
            }
            val media = r.first
            if (!isShow) {
                val saved = Session.lastProgress[id]
                media.put("currentPlayTime", saved ?: resume)
                if (Api.isEpisode(m)) media.put("is_episode", true)
            }
            detailsScreen(media, isShow, r.second)
        }
    }

    private fun detailsScreen(media: JSONObject, isShow: Boolean, episodes: List<JSONObject>?) {
        val id = media.idStr() ?: ""
        val box = ui.vbox()
        box.addView(topBar(Api.title(media), back = true), ui.lp(MATCH, WRAP))
        val scroll = ScrollView(this)
        val body = ui.vbox(16)
        scroll.addView(body)
        box.addView(scroll, ui.lp(MATCH, 0, 1f))

        val head = ui.hbox().apply { gravity = Gravity.TOP }
        val poster = AspectImageView(this, 1.5f).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = ui.round(Col.CARD, 10)
            clipToOutline = true
        }
        head.addView(poster, ui.lp(ui.dp(120), WRAP))
        val art = if (Api.isEpisode(media)) (Api.showOf(media) ?: media) else media
        Images.load(poster, Api.posterUrl(art) ?: Api.posterUrl(media), Api.cacheKey(art))

        val info = ui.vbox().apply { setPadding(ui.dp(14), 0, 0, 0) }
        info.addView(ui.tv(Api.title(media), 20f, Col.TEXT, true))
        if (Api.isEpisode(media)) {
            info.addView(ui.tv(Api.episodeCode(media) + (media.str("name")?.let { " · $it" } ?: ""), 15f, Col.BLUE),
                ui.lpm(WRAP, WRAP, 0, 4, 0, 0))
        }
        val meta = ArrayList<String>()
        (media.str("release_date") ?: media.str("first_air_date") ?: media.str("air_date"))?.let { meta.add(it.take(4)) }
        val runtimeMin = media.optInt("runtime", 0)
        if (runtimeMin in 1..600) meta.add("$runtimeMin min")
        media.optJSONArray("genre")?.toList()?.mapNotNull { it.str("name") }?.take(3)?.let { if (it.isNotEmpty()) meta.add(it.joinToString(", ")) }
        if (isShow && episodes != null) meta.add("${episodes.size} " + t(R.string.episodes))
        if (meta.isNotEmpty()) info.addView(ui.tv(meta.joinToString("  ·  "), 13f, Col.DIM), ui.lpm(WRAP, WRAP, 0, 6, 0, 0))
        val vote = media.optDouble("vote_average", 0.0)
        if (vote > 0) info.addView(ui.tv("★ " + String.format("%.1f", vote), 14f, Col.AMBER), ui.lpm(WRAP, WRAP, 0, 6, 0, 0))
        head.addView(info, ui.lp(0, WRAP, 1f))
        body.addView(head, ui.lp(MATCH, WRAP))

        if (!isShow) addPlayControls(body, media, episodes)

        media.str("overview")?.let {
            body.addView(ui.tv(it, 15f, Col.TEXT).apply { setLineSpacing(0f, 1.2f) }, ui.lpm(MATCH, WRAP, 0, 18, 0, 0))
        }

        if (isShow && episodes != null) addEpisodes(body, episodes)

        show(box, "details:${media.str("mediaType")}:$id") {
            // Back from the player: reload so the resume position is the server's.
            if (!isShow) openDetails(media, replace = true)
        }
    }

    private fun addPlayControls(body: LinearLayout, media: JSONObject, episodes: List<JSONObject>?) {
        val id = media.idStr() ?: ""
        val resume = media.optDouble("currentPlayTime", 0.0).toLong()
        val subs = Api.subtitles(media)
        var subPick: String? = null
        if (subs.size == 1) subPick = Api.subLabel(subs[0])
        if (subs.size > 1) {
            // Prefer the phone's language, else the first one.
            val lang = java.util.Locale.getDefault().language
            val match = subs.firstOrNull { (it.str("language") ?: "").lowercase().startsWith(lang) ||
                (lang == "pt" && (it.str("language") ?: Api.subLabel(it)).lowercase().contains("por")) }
            subPick = Api.subLabel(match ?: subs[0])
        }

        if (resume > 5) {
            body.addView(ui.tv(t(R.string.you_stopped_at) + fmtTime(resume), 14f, Col.GREEN),
                ui.lpm(WRAP, WRAP, 0, 16, 0, 0))
        }
        val row = ui.hbox()
        val play = ui.btn(if (resume > 5) t(R.string.btn_continue) else t(R.string.btn_play)) {
            startPlayer(media, if (resume > 5) resume else 0, subPick, episodes)
        }
        row.addView(play, ui.lp(0, WRAP, 1f))
        if (resume > 5) {
            row.addView(ui.btn(t(R.string.from_start), Col.CARD) { startPlayer(media, 0, subPick, episodes) },
                ui.lpm(0, WRAP, 10, 0, 0, 0).apply { weight = 1f })
        }
        body.addView(row, ui.lpm(MATCH, WRAP, 0, 12, 0, 0))

        if (Api.streamUrl(media) == null) {
            play.isEnabled = false
            play.alpha = 0.4f
            body.addView(ui.tv(t(R.string.no_video_file_server),
                14f, Col.RED), ui.lpm(WRAP, WRAP, 0, 8, 0, 0))
        }

        if (subs.isNotEmpty()) {
            val subLine = ui.tv("", 14f, Col.DIM).apply {
                setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10))
                background = ui.round(Col.CARD, 10)
            }
            fun refreshSub() {
                subLine.text = t(R.string.subtitles_label) + (subPick ?: t(R.string.off_lower)) + "   ▾"
            }
            refreshSub()
            subLine.setOnClickListener {
                val labels = ArrayList<String>()
                labels.add(t(R.string.off))
                subs.forEach { labels.add(Api.subLabel(it)) }
                AlertDialog.Builder(this).setItems(labels.toTypedArray()) { _, w ->
                    subPick = if (w == 0) null else labels[w]
                    refreshSub()
                }.show()
            }
            body.addView(subLine, ui.lpm(MATCH, WRAP, 0, 10, 0, 0))
        }
    }

    private fun addEpisodes(body: LinearLayout, episodes: List<JSONObject>) {
        val seasons = episodes.groupBy { it.optInt("season_number", 0) }.toSortedMap()
        if (seasons.isEmpty()) {
            body.addView(ui.tv(t(R.string.no_episodes), 14f, Col.DIM),
                ui.lpm(WRAP, WRAP, 0, 16, 0, 0))
            return
        }
        val chips = ui.hbox()
        val chipScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        chipScroll.addView(chips)
        body.addView(chipScroll, ui.lpm(MATCH, WRAP, 0, 20, 0, 8))
        val list = ui.vbox()
        body.addView(list, ui.lp(MATCH, WRAP))
        val chipViews = HashMap<Int, TextView>()

        fun showSeason(sn: Int) {
            for ((k, v) in chipViews) {
                v.setTextColor(if (k == sn) Col.ON_ACCENT else Col.DIM)
                v.background = ui.round(if (k == sn) Col.ACCENT else Col.CARD, 16)
            }
            list.removeAllViews()
            for (ep in seasons[sn] ?: emptyList()) {
                val row = ui.hbox().apply {
                    gravity = Gravity.TOP
                    setPadding(0, ui.dp(8), 0, ui.dp(8))
                    isClickable = true
                    setOnClickListener {
                        ep.put("is_episode", true)
                        Session.showEpisodes = episodes
                        openDetails(ep)
                    }
                }
                val still = AspectImageView(this, 0.5625f).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = ui.round(Col.CARD, 8)
                    clipToOutline = true
                }
                row.addView(still, ui.lp(ui.dp(132), WRAP))
                Images.load(still, Api.posterUrl(ep), Api.cacheKey(ep, "s"))
                val txt = ui.vbox().apply { setPadding(ui.dp(12), 0, 0, 0) }
                txt.addView(ui.tv(String.format("E%02d  ", ep.optInt("episode_number", 0)) + (ep.str("name") ?: ""), 15f, Col.TEXT, true))
                ep.str("overview")?.let {
                    txt.addView(ui.tv(it, 13f, Col.DIM).apply {
                        maxLines = 3
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    }, ui.lpm(MATCH, WRAP, 0, 4, 0, 0))
                }
                row.addView(txt, ui.lp(0, WRAP, 1f))
                list.addView(row, ui.lp(MATCH, WRAP))
            }
        }

        for (sn in seasons.keys) {
            val c = ui.tv(if (sn == 0) t(R.string.extras) else "${t(R.string.season)} $sn", 14f, Col.DIM, true).apply {
                setPadding(ui.dp(14), ui.dp(8), ui.dp(14), ui.dp(8))
                isClickable = true
                setOnClickListener { showSeason(sn) }
            }
            chipViews[sn] = c
            chips.addView(c, ui.lpm(WRAP, WRAP, 0, 0, 8, 0))
        }
        showSeason(seasons.keys.first { it > 0 || seasons.size == 1 })
    }

    private fun startPlayer(media: JSONObject, resumeSec: Long, subLabel: String?, episodes: List<JSONObject>?) {
        Session.current = media
        Session.resumeSec = resumeSec
        Session.subLabel = subLabel
        Session.showEpisodes = episodes ?: (if (Api.isEpisode(media)) Session.showEpisodes else emptyList())
        startActivity(Intent(this, PlayerActivity::class.java))
    }
}
