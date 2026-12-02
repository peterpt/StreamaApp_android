package pt.peterpt.streama

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.CookieHandler
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/** kind: "session" (login page / 401), "login" (bad credentials), "http", "format". */
class ApiException(val kind: String, msg: String, val code: Int = 0) : Exception(msg)

/** Null-safe JSON getters (optString returns "null" for JSON null). */
fun JSONObject.str(k: String): String? =
    if (isNull(k)) null else optString(k).takeIf { it.isNotBlank() && it != "null" }

fun JSONObject.idStr(): String? = str("id")

/**
 * Streama client. Uses the same endpoints as the Linux "Streama VLC Browser"
 * (api.py), which are the ones the Streama web page itself uses.
 *
 * The session cookie (JSESSIONID / remember-me) lives in the process-wide
 * java.net.CookieManager, so ExoPlayer's HTTP data source (which uses
 * HttpURLConnection too) sends it automatically when streaming.
 */
object Api {
    var base = ""                 // e.g. http://192.168.1.10:8080
    var profileId: String? = null
    var tmdbBase = "https://image.tmdb.org/t/p/"
    private var user = ""
    private var pass = ""

    /** Port-knock sequence; empty = no knocking. */
    @Volatile var knockPorts: List<Int> = emptyList()
    private var lastKnock = 0L
    private val knockLock = Object()
    private var cookiesReady = false
    private val defaultSsl: SSLSocketFactory? = HttpsURLConnection.getDefaultSSLSocketFactory()
    private val defaultHv: HostnameVerifier? = HttpsURLConnection.getDefaultHostnameVerifier()

    private fun initCookies() {
        if (!cookiesReady) {
            CookieHandler.setDefault(CookieManager(null, CookiePolicy.ACCEPT_ALL))
            cookiesReady = true
        }
    }

    fun configure(server: String, insecureSsl: Boolean) {
        initCookies()
        var b = server.trim().trimEnd('/')
        if (!b.startsWith("http://") && !b.startsWith("https://")) b = "http://$b"
        base = b
        if (insecureSsl) {
            val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
            })
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(null, trustAll, SecureRandom())
            HttpsURLConnection.setDefaultSSLSocketFactory(ctx.socketFactory)
            HttpsURLConnection.setDefaultHostnameVerifier { _, _ -> true }
        } else {
            defaultSsl?.let { HttpsURLConnection.setDefaultSSLSocketFactory(it) }
            defaultHv?.let { HttpsURLConnection.setDefaultHostnameVerifier(it) }
        }
    }

    /**
     * Knocks like the bash script: for each port one TCP connection attempt
     * (nmap -Pn --host-timeout 201 --max-retries 0), then 1 second; also 1
     * second after the last port, before anything else connects.
     * Only one knock runs at a time (parallel poster loads must not mix
     * their knocks into the sequence).
     */
    fun knock(force: Boolean = true) {
        if (knockPorts.isEmpty()) return
        synchronized(knockLock) {
            // Another thread just knocked while we waited: the door is open.
            if (!force && System.currentTimeMillis() - lastKnock < 4000) return
            val host = URL(base).host
            val addr = java.net.InetAddress.getByName(host)   // resolve first, so DNS doesn't eat the timing
            for (port in knockPorts) {
                try {
                    java.net.Socket().use { it.connect(java.net.InetSocketAddress(addr, port), 201) }
                } catch (e: Exception) {
                    // Expected: knock ports are closed; the attempt itself is the knock.
                }
                Thread.sleep(1000)
            }
            lastKnock = System.currentTimeMillis()
        }
    }

    private fun refused(e: Exception): Boolean =
        e is java.net.ConnectException || e is java.net.SocketTimeoutException || e is java.net.NoRouteToHostException

    /** Runs a request; if the server port is closed again, knocks once and retries. */
    private fun <T> withKnock(block: () -> T): T {
        try {
            return block()
        } catch (e: java.io.IOException) {
            if (knockPorts.isEmpty() || !refused(e)) throw e
            knock(force = false)
            return block()
        }
    }

    fun clearSession() {
        (CookieHandler.getDefault() as? CookieManager)?.cookieStore?.removeAll()
        profileId = null
        user = ""
        pass = ""
    }

    fun url(path: String): String =
        if (path.startsWith("http://") || path.startsWith("https://")) path
        else base + (if (path.startsWith("/")) path else "/$path")

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun open(path: String, method: String = "GET"): HttpURLConnection {
        val c = URL(url(path)).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 15000
        c.readTimeout = 25000
        c.setRequestProperty("Accept", "application/json, text/plain, */*")
        c.setRequestProperty("User-Agent", "StreamaAndroid/1.0")
        // Continue Watching is per profile: the web client sends this header on every call.
        profileId?.let { c.setRequestProperty("profileId", it) }
        return c
    }

    private fun readText(c: HttpURLConnection): Pair<Int, String> {
        val code = c.responseCode
        val stream = if (code in 200..299) c.inputStream else c.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        return Pair(code, text)
    }

    private fun parse(text: String): Any {
        val t = text.trim()
        // Expired session: Spring Security answers with the HTML login page.
        if (t.startsWith("<")) throw ApiException("session", "session expired")
        if (t.isEmpty()) throw ApiException("format", "empty reply")
        return if (t.startsWith("[")) JSONArray(t) else JSONObject(t)
    }

    private fun doGet(path: String): Any {
        val c = open(path)
        try {
            val (code, text) = readText(c)
            if (code == 401 || code == 403) throw ApiException("session", "HTTP $code", code)
            if (code !in 200..299) throw ApiException("http", "HTTP $code", code)
            return parse(text)
        } finally {
            c.disconnect()
        }
    }

    /** GET with one automatic re-login if the session expired. */
    fun get(path: String, params: Map<String, Any?> = emptyMap()): Any {
        val q = params.filterValues { it != null }.entries
            .joinToString("&") { "${enc(it.key)}=${enc(it.value.toString())}" }
        val p = if (q.isEmpty()) path else path + (if ('?' in path) "&" else "?") + q
        return try {
            withKnock { doGet(p) }
        } catch (e: ApiException) {
            if (e.kind != "session" || user.isEmpty()) throw e
            login(user, pass)
            withKnock { doGet(p) }
        }
    }

    fun obj(path: String, params: Map<String, Any?> = emptyMap()): JSONObject =
        get(path, params) as? JSONObject ?: throw ApiException("format", "unexpected reply")

    fun arr(path: String, params: Map<String, Any?> = emptyMap()): JSONArray {
        val r = get(path, params)
        if (r is JSONArray) return r
        if (r is JSONObject) {
            r.optJSONArray("list")?.let { return it }
            val keys = r.keys()
            while (keys.hasNext()) r.optJSONArray(keys.next())?.let { return it }
        }
        throw ApiException("format", "unexpected reply")
    }

    // ---------------------------------------------------------------- login
    /**
     * POST /login/authenticate (AJAX style). Spring Security answers with a 302
     * to /login/ajaxSuccess (or authfail); like Python requests in the Linux app,
     * follow it by hand keeping X-Requested-With. Confirmed only by success:true,
     * or, if the server ends on a non-JSON page, by a JSON call that needs the session.
     */
    fun login(username: String, password: String): JSONObject = withKnock { doLogin(username, password) }

    private fun doLogin(username: String, password: String): JSONObject {
        var c = open("/login/authenticate", "POST")
        c.doOutput = true
        c.instanceFollowRedirects = false
        c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        c.setRequestProperty("X-Requested-With", "XMLHttpRequest")
        val body = "username=${enc(username)}&password=${enc(password)}&remember_me=on"
        c.outputStream.use { it.write(body.toByteArray()) }
        var code = 0
        var text = ""
        var hops = 0
        while (true) {
            try {
                val r = readText(c)
                code = r.first
                text = r.second
                if (code !in 300..399 || hops >= 4) break
                val loc = c.getHeaderField("Location") ?: break
                if (loc.contains("authfail") || loc.contains("login_error") || loc.contains("error=")) {
                    throw ApiException("login", "wrong username or password", code)
                }
                val next = URL(c.url, loc).toString()
                c.disconnect()
                hops++
                c = open(next)
                c.instanceFollowRedirects = false
                c.setRequestProperty("X-Requested-With", "XMLHttpRequest")
            } catch (e: ApiException) {
                c.disconnect()
                throw e
            }
        }
        c.disconnect()

        val json = try { JSONObject(text.trim()) } catch (e: Exception) { null }
        if (json != null && json.optBoolean("success", false)) {
            user = username
            pass = password
            return json
        }
        val err = json?.str("error")
        if (code == 401 || code == 403 || err != null)
            throw ApiException("login", err ?: "wrong username or password", code)
        if (code in 200..299) {
            // Non-JSON landing page: check the session really works.
            try {
                doGet("/profile/getUserProfiles.json")
            } catch (e: ApiException) {
                throw ApiException("login", "the server did not confirm the login", code)
            }
            user = username
            pass = password
            return JSONObject().put("success", true).put("username", username)
        }
        throw ApiException("http", "login: HTTP $code", code)
    }

    /** /theMovieDb/hasKey.json gives the TMDB image base when the server has a key. */
    fun loadTmdbConfig() {
        try {
            val j = obj("/theMovieDb/hasKey.json")
            val b = j.optJSONObject("images")?.str("secure_base_url")
            if (j.opt("key") != null && b != null) tmdbBase = if (b.endsWith("/")) b else "$b/"
        } catch (e: Exception) {
            // Keep the default TMDB base, like the Linux app.
        }
    }

    fun profiles(): List<JSONObject> = arr("/profile/getUserProfiles.json").toList()

    // ---------------------------------------------------------------- lists
    /** kind: movies | shows | generic. Reply: {total, list}. */
    fun list(kind: String, offset: Int, max: Int = 50): Pair<Int, List<JSONObject>> {
        val path = when (kind) {
            "shows" -> "/dash/listShows.json"
            "generic" -> "/dash/listGenericVideos.json"
            else -> "/dash/listMovies.json"
        }
        val r = get(path, mapOf("max" to max, "offset" to offset))
        return when (r) {
            is JSONObject -> {
                val l = r.optJSONArray("list")?.toList() ?: emptyList()
                Pair(r.optInt("total", l.size), l)
            }
            is JSONArray -> Pair(r.length(), r.toList())
            else -> Pair(0, emptyList())
        }
    }

    fun search(query: String): List<JSONObject> {
        val r = obj("/dash/searchMedia.json", mapOf("query" to query))
        val out = ArrayList<JSONObject>()
        for (k in listOf("movies", "shows", "genericVideos"))
            r.optJSONArray(k)?.toList()?.let { out.addAll(it) }
        return out
    }

    /**
     * The server writes a new row for every 5-second save, so keep one entry
     * per video at its furthest position, newest first (same as the Linux app).
     */
    fun continueWatching(): List<JSONObject> {
        val entries = arr("/dash/listContinueWatching.json", mapOf("max" to 50)).toList()
        val best = LinkedHashMap<String, JSONObject>()
        val newest = HashMap<String, String>()
        val loose = ArrayList<JSONObject>()
        for (e in entries) {
            val video = e.optJSONObject("video") ?: e
            val cur = if (e.isNull("currentPlayTime")) -1.0 else e.optDouble("currentPlayTime", -1.0)
            val runtime = if (e.isNull("runtime")) -1.0 else e.optDouble("runtime", -1.0)
            val ts = e.str("lastUpdated") ?: e.str("dateCreated") ?: ""
            val m = JSONObject(video.toString())
            m.put("currentPlayTime", if (cur < 0) 0.0 else cur)
            if (runtime > 0) m.put("runtime_s", runtime)
            m.put("_ts", ts)
            val vid = video.idStr()
            if (vid == null) { loose.add(m); continue }
            if ((newest[vid] ?: "") < ts) newest[vid] = ts
            val old = best[vid]
            if (old == null || cur > old.optDouble("currentPlayTime", -1.0)) best[vid] = m
        }
        val out = ArrayList<JSONObject>()
        for ((vid, m) in best) { m.put("_ts", newest[vid] ?: ""); out.add(m) }
        out.addAll(loose)
        out.sortByDescending { it.optString("_ts") }
        return out
    }

    // ---------------------------------------------------------------- details
    fun videoDetails(id: String): JSONObject = obj("/video/show.json", mapOf("id" to id))
    fun showDetails(id: String): JSONObject = obj("/tvShow/show.json", mapOf("id" to id))

    /** Episodes sorted by season, then episode. */
    fun episodes(showId: String): List<JSONObject> =
        arr("/tvShow/episodesForTvShow.json", mapOf("id" to showId)).toList()
            .sortedWith(compareBy({ it.optInt("season_number", 0) }, { it.optInt("episode_number", 0) }))

    // ---------------------------------------------------------------- progress
    /** /viewingStatus/save.json, times in whole seconds. Returns the server's reply. */
    fun saveStatus(videoId: String, currentS: Long, runtimeS: Long): Any =
        get("/viewingStatus/save.json", mapOf("videoId" to videoId, "currentTime" to currentS, "runtime" to runtimeS))

    fun markCompleted(videoId: String): Any =
        get("/viewingStatus/markCompleted.json", mapOf("id" to videoId))

    // ---------------------------------------------------------------- files
    fun streamUrl(v: JSONObject): String? {
        var f = v.optJSONObject("defaultVideoFile")
        val files = v.optJSONArray("videoFiles") ?: v.optJSONArray("files")
        if (f == null && files != null && files.length() > 0) f = files.optJSONObject(0)
        if (f == null) return null
        f.str("externalLink")?.let { return it }
        val id = f.idStr()
        if (id != null) {
            // The Linux app always uses .mp4; use the real extension when the server gives it.
            val ext = f.str("extension")?.trimStart('.')?.takeIf { it.length in 2..5 } ?: "mp4"
            return url("/file/serve/$id.$ext")
        }
        return f.str("src")?.let { url(it) }
    }

    fun subtitles(v: JSONObject): List<JSONObject> = v.optJSONArray("subtitles")?.toList() ?: emptyList()

    fun subLabel(s: JSONObject): String =
        s.str("language") ?: s.str("label") ?: s.str("originalFilename") ?: "Subtitle ${s.idStr()}"

    fun bytes(u: String): ByteArray = withKnock { doBytes(u) }

    private fun doBytes(u: String): ByteArray {
        val c = open(u)
        try {
            val code = c.responseCode
            if (code !in 200..299) throw ApiException("http", "HTTP $code", code)
            return c.inputStream.use { it.readBytes() }
        } finally {
            c.disconnect()
        }
    }

    /** One downloaded subtitle: the file, its label and the real format. */
    class SubFile(val file: File, val label: String, val vtt: Boolean)

    /**
     * Downloads a subtitle with the session. Streama converts uploaded .srt to
     * WebVTT for the browser, so "/file/serve/<id>.srt" may really be VTT:
     * look at the content, not the name. Also rewrites it as UTF-8
     * (old Portuguese .srt files are often Windows-1252) and drops the BOM.
     */
    fun downloadSubtitle(sub: JSONObject, dir: File): SubFile {
        val subId = sub.idStr() ?: throw ApiException("format", "subtitle without id")
        val data = bytes("/file/serve/$subId.srt")
        var text = decodeText(data)
        if (text.startsWith("\uFEFF")) text = text.substring(1)
        val head = text.trimStart()
        if (head.startsWith("<")) throw ApiException("session", "subtitle: got a web page instead of a file")
        if (head.isEmpty()) throw ApiException("format", "subtitle file is empty")
        val vtt = head.startsWith("WEBVTT")
        val f = File(dir, "sub_$subId." + if (vtt) "vtt" else "srt")
        f.writeText(text.replace("\r\n", "\n"), Charsets.UTF_8)
        return SubFile(f, subLabel(sub), vtt)
    }

    private fun decodeText(b: ByteArray): String {
        val dec = Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        return try {
            dec.decode(java.nio.ByteBuffer.wrap(b)).toString()
        } catch (e: java.nio.charset.CharacterCodingException) {
            String(b, java.nio.charset.Charset.forName("windows-1252"))
        }
    }

    // ---------------------------------------------------------------- display helpers
    fun posterUrl(m: JSONObject): String? {
        m.str("poster_image_src")?.let { return url(it) }
        val p = m.str("poster_path") ?: m.str("still_path") ?: m.str("backdrop_path") ?: return null
        if (p.startsWith("http")) return p
        return tmdbBase + "w185" + (if (p.startsWith("/")) p else "/$p")
    }

    fun backdropUrl(m: JSONObject): String? {
        m.str("backdrop_image_src")?.let { return url(it) }
        val p = m.str("backdrop_path") ?: m.str("still_path") ?: return null
        if (p.startsWith("http")) return p
        return tmdbBase + "w780" + (if (p.startsWith("/")) p else "/$p")
    }

    /** Movies, shows and episodes are numbered separately: key by type AND id. */
    fun cacheKey(m: JSONObject, kind: String = "p"): String =
        "${kind}_${m.str("mediaType") ?: "item"}_${m.idStr()}"

    fun isEpisode(m: JSONObject): Boolean =
        m.str("mediaType") == "episode" || m.optBoolean("is_episode", false) || !m.isNull("episode_number")

    fun showOf(m: JSONObject): JSONObject? = m.optJSONObject("show") ?: m.optJSONObject("tvShow")

    fun title(m: JSONObject): String {
        if (isEpisode(m)) showOf(m)?.str("name")?.let { return it }
        return m.str("title") ?: m.str("name") ?: "?"
    }

    fun episodeCode(m: JSONObject): String =
        String.format("S%02dE%02d", m.optInt("season_number", 0), m.optInt("episode_number", 0))

    fun subtitleLine(m: JSONObject): String {
        if (isEpisode(m)) return episodeCode(m) + (m.str("name")?.let { " · $it" } ?: "")
        val d = m.str("release_date") ?: m.str("first_air_date") ?: return ""
        return d.take(4)
    }
}

fun JSONArray.toList(): List<JSONObject> {
    val out = ArrayList<JSONObject>(length())
    for (i in 0 until length()) optJSONObject(i)?.let { out.add(it) }
    return out
}
