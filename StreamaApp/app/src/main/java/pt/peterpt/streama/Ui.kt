package pt.peterpt.streama

import android.content.Context
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject

const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

/** Colours taken from the app icon: charcoal #2A2A2A and light blue #AFDDEE. */
object Col {
    const val BG = 0xFF1E1E1E.toInt()
    const val PANEL = 0xFF2A2A2A.toInt()
    const val CARD = 0xFF333333.toInt()
    const val LINE = 0xFF404040.toInt()
    const val TEXT = 0xFFF2F2F2.toInt()
    const val DIM = 0xFF9E9E9E.toInt()
    const val ACCENT = 0xFFAFDDEE.toInt()
    const val ON_ACCENT = 0xFF1E1E1E.toInt()   // text on light-blue buttons
    const val GREEN = 0xFF6EE7B7.toInt()
    const val AMBER = 0xFFFBBF24.toInt()
    const val RED = 0xFFFB7185.toInt()
    const val BLUE = 0xFF7DD3FC.toInt()
}

/** True for light backgrounds, which need dark text. */
fun isLight(color: Int): Boolean {
    val r = (color shr 16) and 0xFF
    val g = (color shr 8) and 0xFF
    val b = color and 0xFF
    return (r * 299 + g * 587 + b * 114) / 1000 > 150
}

/** Texts come from res/values-XX/strings.xml, so Android picks the phone's language. */
object L {
    var res: android.content.res.Resources? = null
}

fun t(id: Int): String = L.res?.getString(id) ?: ""
fun t(id: Int, vararg args: Any): String = L.res?.getString(id, *args) ?: ""

fun fmtTime(sec: Long): String {
    val s = if (sec < 0) 0 else sec
    val h = s / 3600
    val m = (s % 3600) / 60
    val ss = s % 60
    return if (h > 0) String.format("%d:%02d:%02d", h, m, ss) else String.format("%d:%02d", m, ss)
}

/** Small view factory, same style as the other apps: views built in code. */
class Ui(val a: Context) {
    fun dp(v: Int): Int = (v * a.resources.displayMetrics.density + 0.5f).toInt()

    fun tv(text: String, size: Float = 15f, color: Int = Col.TEXT, bold: Boolean = false): TextView =
        TextView(a).apply {
            this.text = text
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    fun round(color: Int, radius: Int = 12, stroke: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
            if (stroke != 0) setStroke(dp(1), stroke)
        }

    fun btn(text: String, color: Int = Col.ACCENT, onClick: () -> Unit): TextView =
        TextView(a).apply {
            this.text = text
            textSize = 15f
            setTextColor(if (isLight(color)) Col.ON_ACCENT else Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(12), dp(18), dp(12))
            background = round(color, 10)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

    fun edit(hint: String, value: String = "", password: Boolean = false): EditText =
        EditText(a).apply {
            // setSingleLine BEFORE the password inputType, or the password shows in clear.
            setSingleLine(true)
            inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            this.hint = hint
            setText(value)
            setTextColor(Col.TEXT)
            setHintTextColor(Col.DIM)
            background = round(Col.CARD, 10, Col.LINE)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }

    fun icon(res: Int, sizeDp: Int = 44, tint: Int = Col.TEXT, onClick: () -> Unit): ImageView =
        ImageView(a).apply {
            setImageResource(res)
            imageTintList = ColorStateList.valueOf(tint)
            val p = dp(10)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

    fun vbox(pad: Int = 0): LinearLayout = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(pad), dp(pad), dp(pad), dp(pad))
    }

    fun hbox(): LinearLayout = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    fun lp(w: Int, h: Int, weight: Float = 0f): LinearLayout.LayoutParams = LinearLayout.LayoutParams(w, h, weight)

    fun lpm(w: Int, h: Int, l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(w, h).apply { setMargins(dp(l), dp(t), dp(r), dp(b)) }
}

/** "7000, 8000 9000" -> [7000, 8000, 9000]; null if any entry is not a valid port. */
fun parsePorts(text: String): List<Int>? {
    val parts = text.split(',', ' ', ';', '\n', '\t').map { it.trim() }.filter { it.isNotEmpty() }
    if (parts.isEmpty()) return null
    val out = ArrayList<Int>()
    for (x in parts) {
        val n = x.toIntOrNull() ?: return null
        if (n !in 1..65535) return null
        out.add(n)
    }
    return out
}

/** ImageView whose height follows its width (posters 2:3, stills 16:9). */
class AspectImageView(ctx: Context, private val ratio: Float) : ImageView(ctx) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = (w * ratio).toInt()
        setMeasuredDimension(w, h)
    }
}

class Prefs(ctx: Context) {
    private val p: SharedPreferences = ctx.getSharedPreferences("streama", Context.MODE_PRIVATE)
    var server: String
        get() = p.getString("server", "") ?: ""
        set(v) { p.edit().putString("server", v).apply() }
    var user: String
        get() = p.getString("user", "") ?: ""
        set(v) { p.edit().putString("user", v).apply() }
    var pass: String
        get() = p.getString("pass", "") ?: ""
        set(v) { p.edit().putString("pass", v).apply() }
    var insecure: Boolean
        get() = p.getBoolean("insecure", false)
        set(v) { p.edit().putBoolean("insecure", v).apply() }
    var knock: Boolean
        get() = p.getBoolean("knock", false)
        set(v) { p.edit().putBoolean("knock", v).apply() }
    var knockPorts: String
        get() = p.getString("knockPorts", "") ?: ""
        set(v) { p.edit().putString("knockPorts", v).apply() }
    var profile: String
        get() = p.getString("profile", "") ?: ""
        set(v) { p.edit().putString("profile", v).apply() }
    /** 0 small, 1 medium, 2 large */
    var subSize: Int
        get() = p.getInt("subSize", 1)
        set(v) { p.edit().putInt("subSize", v).apply() }
    val configured: Boolean get() = server.isNotBlank() && user.isNotBlank()
}

/** Shared state between the browser and the player. */
object Session {
    var current: JSONObject? = null
    var resumeSec: Long = 0
    var subLabel: String? = null          // subtitle to show; null = off
    var showEpisodes: List<JSONObject> = emptyList()
    val lastProgress = HashMap<String, Long>()   // video id -> seconds (confirmed saves)
    private var noticeListener: ((String, Int) -> Unit)? = null
    private var pending: Pair<String, Int>? = null
    private val main = Handler(Looper.getMainLooper())

    /** Delivered to the browser screen; kept until it is listening. */
    fun notice(text: String, color: Int) {
        main.post {
            val l = noticeListener
            if (l != null) l(text, color) else pending = Pair(text, color)
        }
    }

    fun listen(l: ((String, Int) -> Unit)?) {
        noticeListener = l
        val p = pending
        if (l != null && p != null) {
            pending = null
            l(p.first, p.second)
        }
    }
}
