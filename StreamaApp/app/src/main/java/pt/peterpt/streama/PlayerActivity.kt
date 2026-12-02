package pt.peterpt.streama

import android.app.Activity
import android.app.AlertDialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Our own player screen on top of Media3/ExoPlayer: own controls, switchable
 * subtitle and audio tracks, resume, progress saves confirmed by the server,
 * mark-as-watched confirmed by re-reading Continue Watching, next episode.
 */
@OptIn(UnstableApi::class)
class PlayerActivity : Activity() {
    private val ui by lazy { Ui(this) }
    private val prefs by lazy { Prefs(this) }
    private val main = Handler(Looper.getMainLooper())
    private val bg = Executors.newSingleThreadExecutor()

    private var player: ExoPlayer? = null
    private lateinit var pv: PlayerView
    private lateinit var controls: FrameLayout
    private lateinit var titleView: TextView
    private lateinit var statusView: TextView
    private lateinit var playBtn: ImageView
    private lateinit var seek: SeekBar
    private lateinit var curView: TextView
    private lateinit var durView: TextView
    private lateinit var spinner: ProgressBar
    private lateinit var nextBtn: TextView
    private lateinit var subBtn: ImageView
    private lateinit var endCard: LinearLayout
    private lateinit var endText: TextView

    private var video: JSONObject? = null
    private var videoId: String? = null
    private var subLabel: String? = null
    private var pendingSubLabel: String? = null
    private var lastSave = 0L
    private var saving = false
    private var finalSent = false
    private var dragging = false
    private var errorShown = false
    private var knockRetried = false

    // ------------------------------------------------------------ lifecycle
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        L.res = resources
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_FULLSCREEN)
        val v = Session.current
        if (v == null) {
            finish()
            return
        }
        buildUi()
        hideSystemUi()
        loadVideo(v, Session.resumeSec, Session.subLabel)
        main.post(ticker)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemUi()
    }

    override fun onStart() {
        super.onStart()
        if (player != null) finalSent = false
    }

    override fun onStop() {
        super.onStop()
        player?.pause()
        finalReport(null)
    }

    override fun onDestroy() {
        super.onDestroy()
        main.removeCallbacksAndMessages(null)
        player?.release()
        player = null
        bg.shutdown()   // lets the last progress save finish
    }

    @Suppress("DEPRECATION")
    private fun hideSystemUi() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
    }

    // ------------------------------------------------------------ UI
    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        pv = PlayerView(this).apply {
            useController = false
            setKeepContentOnPlayerReset(true)
        }
        root.addView(pv, FrameLayout.LayoutParams(MATCH, MATCH))
        val sizes = floatArrayOf(16f, 21f, 27f)
        pv.subtitleView?.apply {
            setStyle(CaptionStyleCompat(Color.WHITE, Color.TRANSPARENT, Color.TRANSPARENT,
                CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, null))
            setFixedTextSize(TypedValue.COMPLEX_UNIT_SP, sizes[prefs.subSize.coerceIn(0, 2)])
        }

        // Touch layer: tap = show/hide controls, double tap left/right = -10s / +10s.
        val touch = View(this)
        val gd = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (controls.visibility == View.VISIBLE) hideControls() else showControls()
                return true
            }
            override fun onDoubleTap(e: MotionEvent): Boolean {
                seekBy(if (e.x < touch.width / 2f) -10_000L else 10_000L)
                return true
            }
        })
        touch.setOnTouchListener { _, ev -> gd.onTouchEvent(ev) }
        root.addView(touch, FrameLayout.LayoutParams(MATCH, MATCH))

        spinner = ProgressBar(this).apply {
            indeterminateTintList = ColorStateList.valueOf(Col.ACCENT)
            visibility = View.GONE
        }
        root.addView(spinner, FrameLayout.LayoutParams(ui.dp(56), ui.dp(56), Gravity.CENTER))

        controls = FrameLayout(this)
        root.addView(controls, FrameLayout.LayoutParams(MATCH, MATCH))

        // Top bar
        val top = ui.hbox().apply {
            setPadding(ui.dp(8), ui.dp(8), ui.dp(16), ui.dp(20))
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xCC000000.toInt(), 0x00000000))
        }
        top.addView(ui.icon(R.drawable.ic_back, 48, Color.WHITE) { finish() })
        titleView = ui.tv("", 17f, Color.WHITE, true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        top.addView(titleView, ui.lp(0, WRAP, 1f))
        statusView = ui.tv("", 12f, Col.DIM).apply {
            setPadding(ui.dp(10), ui.dp(5), ui.dp(10), ui.dp(5))
            background = ui.round(0x99000000.toInt(), 12)
            visibility = View.GONE
        }
        top.addView(statusView)
        controls.addView(top, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP))

        // Centre: -10s, play/pause, +10s
        val centre = ui.hbox().apply { gravity = Gravity.CENTER }
        centre.addView(ui.icon(R.drawable.ic_rew, 60, Color.WHITE) { seekBy(-10_000L) })
        playBtn = ui.icon(R.drawable.ic_pause, 84, Color.WHITE) { togglePlay() }.apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x88000000.toInt())
            }
        }
        centre.addView(playBtn, ui.lpm(ui.dp(84), ui.dp(84), 28, 0, 28, 0))
        centre.addView(ui.icon(R.drawable.ic_fwd, 60, Color.WHITE) { seekBy(10_000L) })
        controls.addView(centre, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER))

        // Bottom: time + seek bar, then subtitle/audio/next buttons
        val bottom = ui.vbox().apply {
            setPadding(ui.dp(16), ui.dp(24), ui.dp(16), ui.dp(8))
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(0xCC000000.toInt(), 0x00000000))
        }
        val seekRow = ui.hbox()
        curView = ui.tv("0:00", 13f, Color.WHITE)
        durView = ui.tv("0:00", 13f, Color.WHITE)
        seek = SeekBar(this).apply {
            max = 1000
            progressTintList = ColorStateList.valueOf(Col.ACCENT)
            thumbTintList = ColorStateList.valueOf(Col.ACCENT)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    val p = player ?: return
                    if (fromUser && p.duration > 0) curView.text = fmtTime(p.duration * progress / 1000 / 1000)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {
                    dragging = true
                    main.removeCallbacks(autoHide)
                }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    dragging = false
                    val p = player ?: return
                    if (p.duration > 0) p.seekTo(p.duration * (sb?.progress ?: 0) / 1000)
                    scheduleHide()
                }
            })
        }
        seekRow.addView(curView)
        seekRow.addView(seek, ui.lp(0, WRAP, 1f))
        seekRow.addView(durView)
        bottom.addView(seekRow, ui.lp(MATCH, WRAP))

        val btnRow = ui.hbox()
        subBtn = ui.icon(R.drawable.ic_subs, 48, Color.WHITE) { trackMenu(C.TRACK_TYPE_TEXT) }
        btnRow.addView(subBtn)
        btnRow.addView(ui.icon(R.drawable.ic_audio, 48, Color.WHITE) { trackMenu(C.TRACK_TYPE_AUDIO) })
        btnRow.addView(View(this), ui.lp(0, 1, 1f))
        nextBtn = ui.btn(t(R.string.next_episode_btn), 0xAA000000.toInt()) { playNext() }.apply {
            textSize = 14f
            setPadding(ui.dp(14), ui.dp(8), ui.dp(14), ui.dp(8))
            visibility = View.GONE
        }
        btnRow.addView(nextBtn)
        bottom.addView(btnRow, ui.lp(MATCH, WRAP))
        controls.addView(bottom, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))

        // End card (shown when an episode finishes and there is a next one)
        endCard = ui.vbox(20).apply {
            background = ui.round(0xEE161920.toInt(), 16, Col.LINE)
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
        }
        endText = ui.tv("", 16f, Color.WHITE, true).apply { gravity = Gravity.CENTER }
        endCard.addView(endText, ui.lp(MATCH, WRAP))
        val endRow = ui.hbox().apply { gravity = Gravity.CENTER }
        endRow.addView(ui.btn(t(R.string.watch)) { playNext() })
        endRow.addView(ui.btn(t(R.string.back), Col.CARD) { finish() }, ui.lpm(WRAP, WRAP, 12, 0, 0, 0))
        endCard.addView(endRow, ui.lpm(MATCH, WRAP, 0, 16, 0, 0))
        root.addView(endCard, FrameLayout.LayoutParams(ui.dp(360), WRAP, Gravity.CENTER))

        setContentView(root)
    }

    private val autoHide = Runnable { hideControls() }

    private fun scheduleHide() {
        main.removeCallbacks(autoHide)
        if (player?.isPlaying == true) main.postDelayed(autoHide, 3500)
    }

    private fun showControls() {
        controls.visibility = View.VISIBLE
        scheduleHide()
    }

    private fun hideControls() {
        if (dragging) return
        controls.visibility = View.GONE
    }

    private fun setStatus(text: String, color: Int, sticky: Boolean = false) {
        statusView.text = text
        statusView.setTextColor(color)
        statusView.visibility = View.VISIBLE
        if (sticky) showControls()
    }

    private fun togglePlay() {
        val p = player ?: return
        if (p.playbackState == Player.STATE_ENDED) p.seekTo(0)
        p.playWhenReady = !p.playWhenReady
        showControls()
    }

    private fun seekBy(ms: Long) {
        val p = player ?: return
        var t = p.currentPosition + ms
        if (t < 0) t = 0
        if (p.duration > 0 && t > p.duration) t = p.duration - 1000
        p.seekTo(t)
        showControls()
    }

    // ------------------------------------------------------------ loading
    /** Downloads every subtitle (like the Linux app) and starts playback. */
    private fun loadVideo(v: JSONObject, resumeSec: Long, wantedSub: String?) {
        video = v
        videoId = v.idStr()
        finalSent = false
        errorShown = false
        lastSave = 0L
        endCard.visibility = View.GONE
        titleView.text = Api.title(v) + if (Api.isEpisode(v)) "  ·  " + Api.episodeCode(v) else ""
        nextBtn.visibility = if (nextEpisode() != null) View.VISIBLE else View.GONE
        val url = Api.streamUrl(v)
        if (url == null) {
            setStatus("✗ " + t(R.string.no_video_file), Col.RED, true)
            return
        }
        val subs = Api.subtitles(v)
        spinner.visibility = View.VISIBLE
        if (subs.isNotEmpty()) setStatus(t(R.string.downloading_subs), Col.AMBER, true)
        val vid = videoId
        bg.execute {
            val files = ArrayList<Api.SubFile>()
            var failed = 0
            var why = ""
            for (s in subs) {
                try {
                    files.add(Api.downloadSubtitle(s, cacheDir))
                } catch (e: Exception) {
                    failed++
                    why = e.message ?: e.javaClass.simpleName
                }
            }
            main.post {
                if (isFinishing || vid != videoId) return@post
                if (failed > 0) setStatus("✗ $failed " + t(R.string.subs_failed) + why, Col.RED, true)
                else if (subs.isNotEmpty()) setStatus("✓ ${files.size} " + t(R.string.subs_ready) +
                    " (" + files.joinToString(", ") { if (it.vtt) "VTT" else "SRT" } + ")", Col.GREEN)
                startPlayback(url, files, resumeSec, wantedSub)
            }
        }
    }

    private fun startPlayback(url: String, subs: List<Api.SubFile>, resumeSec: Long, wantedSub: String?) {
        val p = player ?: ExoPlayer.Builder(this).build().also {
            player = it
            pv.player = it
            it.addListener(listener)
        }
        // Pick the subtitle: the one asked for, else the only one (auto-enable like the Linux app).
        var pick = subs.indexOfFirst { it.label == wantedSub }
        if (pick < 0 && wantedSub != null && subs.size == 1) pick = 0
        subLabel = if (pick >= 0) subs[pick].label else null
        pendingSubLabel = subLabel
        subBtn.alpha = if (subs.isEmpty()) 0.4f else 1f

        val configs = subs.mapIndexed { i, sf ->
            MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(sf.file))
                .setMimeType(if (sf.vtt) MimeTypes.TEXT_VTT else MimeTypes.APPLICATION_SUBRIP)
                .setLabel(sf.label)
                .setId("sub$i")
                .setSelectionFlags(if (i == pick) C.SELECTION_FLAG_DEFAULT else 0)
                .build()
        }
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, pick < 0)
            .build()
        val item = MediaItem.Builder().setUri(url).setSubtitleConfigurations(configs).build()
        p.setMediaItem(item, if (resumeSec > 0) resumeSec * 1000 else 0L)
        p.prepare()
        p.playWhenReady = true
        showControls()
    }

    private val listener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_READY) knockRetried = false
            spinner.visibility = if (state == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
            if (state == Player.STATE_READY) spinner.visibility = View.GONE
            if (state == Player.STATE_ENDED) onEnded()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            playBtn.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
            if (isPlaying) scheduleHide() else {
                main.removeCallbacks(autoHide)
                controls.visibility = View.VISIBLE
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            // Make sure the chosen subtitle is really the one on screen.
            val want = pendingSubLabel ?: return
            val p = player ?: return
            for (g in tracks.groups) {
                if (g.type != C.TRACK_TYPE_TEXT) continue
                for (i in 0 until g.length) {
                    if (g.getTrackFormat(i).label == want) {
                        pendingSubLabel = null
                        if (!g.isTrackSelected(i)) {
                            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i))
                                .build()
                        }
                        return
                    }
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val net = error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
            if (net && Api.knockPorts.isNotEmpty() && !knockRetried) {
                // The Streama port closed again (knock window over): knock and retry once.
                knockRetried = true
                setStatus(t(R.string.knocking), Col.AMBER, true)
                bg.execute {
                    try { Api.knock(force = false) } catch (e: Exception) {}
                    main.post { if (!isFinishing) player?.prepare() }
                }
                return
            }
            spinner.visibility = View.GONE
            errorShown = true
            val why = when (error.errorCode) {
                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ->
                    t(R.string.perr_http)
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
                    t(R.string.perr_network)
                PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ->
                    t(R.string.perr_decoder)
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ->
                    t(R.string.perr_container)
                else -> error.errorCodeName
            }
            setStatus("✗ " + t(R.string.cant_play) + why, Col.RED, true)
        }
    }

    // ------------------------------------------------------------ progress
    private val ticker = object : Runnable {
        override fun run() {
            val p = player
            if (p != null) {
                val dur = p.duration
                val pos = p.currentPosition
                if (dur > 0) {
                    if (!dragging) {
                        seek.progress = (pos * 1000 / dur).toInt()
                        curView.text = fmtTime(pos / 1000)
                    }
                    durView.text = fmtTime(dur / 1000)
                    seek.secondaryProgress = (p.bufferedPosition * 1000 / dur).toInt()
                }
                // Every 5 s while playing, like the web client and the Linux app.
                val now = System.currentTimeMillis()
                if (p.isPlaying && dur > 0 && now - lastSave >= 5000) {
                    lastSave = now
                    saveProgress(pos, dur)
                }
            }
            main.postDelayed(this, 500)
        }
    }

    /** Sends the position; shows pending, then confirmed or failed (server's own reply). */
    private fun saveProgress(posMs: Long, durMs: Long) {
        val id = videoId ?: return
        if (saving) return
        saving = true
        if (statusView.currentTextColor != Col.RED) setStatus(t(R.string.saving_position), Col.AMBER)
        bg.execute {
            var err: Exception? = null
            try {
                Api.saveStatus(id, posMs / 1000, durMs / 1000)
            } catch (e: Exception) {
                err = e
            }
            val e2 = err
            main.post {
                saving = false
                if (e2 == null) {
                    Session.lastProgress[id] = posMs / 1000
                    setStatus("✓ " + t(R.string.position_saved) + fmtTime(posMs / 1000), Col.GREEN)
                } else {
                    setStatus("✗ " + t(R.string.position_not_saved) + (e2.message ?: ""), Col.RED, true)
                }
            }
        }
    }

    /**
     * When leaving (or before the next episode): past 95% -> mark as watched and
     * confirm by re-reading Continue Watching; else one last position save.
     * The result is shown on the browser screen.
     */
    private fun finalReport(then: (() -> Unit)?) {
        val p = player
        val id = videoId
        if (p == null || id == null || finalSent) {
            then?.invoke()
            return
        }
        val pos = p.currentPosition
        val dur = p.duration
        if (dur <= 0 || errorShown) {
            then?.invoke()
            return
        }
        finalSent = true
        val name = titleView.text.toString()
        val nearEnd = p.playbackState == Player.STATE_ENDED || pos >= dur * 95 / 100
        bg.execute {
            var msg = ""
            var col = Col.RED
            try {
                if (nearEnd) {
                    Api.markCompleted(id)
                    val still = Api.continueWatching().any { it.idStr() == id }
                    if (still) {
                        msg = "⚠ $name: " + t(R.string.watched_not_confirmed)
                        col = Col.AMBER
                    } else {
                        Session.lastProgress[id] = 0L
                        msg = "✓ $name: " + t(R.string.watched_confirmed)
                        col = Col.GREEN
                    }
                } else {
                    Api.saveStatus(id, pos / 1000, dur / 1000)
                    Session.lastProgress[id] = pos / 1000
                    msg = "✓ $name: " + t(R.string.stopped_at) + fmtTime(pos / 1000) + t(R.string.saved_suffix)
                    col = Col.GREEN
                }
            } catch (e: Exception) {
                msg = "✗ $name: " + t(R.string.save_failed) + (e.message ?: "")
                col = Col.RED
            }
            Session.notice(msg, col)
            if (then != null) main.post(then)
        }
    }

    // ------------------------------------------------------------ episodes
    private fun nextEpisode(): JSONObject? {
        val list = Session.showEpisodes
        val id = videoId ?: return null
        val i = list.indexOfFirst { it.idStr() == id }
        return if (i >= 0 && i + 1 < list.size) list[i + 1] else null
    }

    private fun onEnded() {
        val n = nextEpisode()
        if (n != null) {
            endText.text = t(R.string.next_label) + Api.episodeCode(n) + (n.str("name")?.let { " · $it" } ?: "")
            endCard.visibility = View.VISIBLE
        } else {
            showControls()
        }
    }

    private fun playNext() {
        val n = nextEpisode() ?: return
        val nid = n.idStr() ?: return
        endCard.visibility = View.GONE
        player?.pause()
        spinner.visibility = View.VISIBLE
        setStatus(t(R.string.loading_next), Col.AMBER, true)
        val keepSub = subLabel
        finalReport {
            bg.execute {
                var v: JSONObject? = null
                var err: Exception? = null
                try {
                    v = Api.videoDetails(nid)
                } catch (e: Exception) {
                    err = e
                }
                val vv = v
                val ee = err
                main.post {
                    if (isFinishing) return@post
                    if (vv == null) {
                        spinner.visibility = View.GONE
                        setStatus("✗ " + t(R.string.next_failed) + (ee?.message ?: ""), Col.RED, true)
                        return@post
                    }
                    vv.put("is_episode", true)
                    Session.current = vv
                    // Same subtitle language as before when there is one with the same label.
                    val labels = Api.subtitles(vv).map { Api.subLabel(it) }
                    val wanted = when {
                        keepSub == null -> null
                        labels.contains(keepSub) -> keepSub
                        labels.size == 1 -> labels[0]
                        else -> labels.firstOrNull()
                    }
                    loadVideo(vv, Session.lastProgress[nid] ?: 0L, wanted)
                }
            }
        }
    }

    // ------------------------------------------------------------ tracks
    private fun trackMenu(type: Int) {
        val p = player ?: return
        val labels = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()
        if (type == C.TRACK_TYPE_TEXT) {
            val off = subLabel == null
            labels.add(t(R.string.off) + if (off) "  ✓" else "")
            actions.add {
                subLabel = null
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
            }
        }
        var n = 0
        for (g in p.currentTracks.groups) {
            if (g.type != type) continue
            for (i in 0 until g.length) {
                n++
                val f = g.getTrackFormat(i)
                val name = f.label ?: f.language ?: (t(R.string.track) + n)
                val extra = if (type == C.TRACK_TYPE_AUDIO && f.channelCount > 0) "  (${f.channelCount}ch)" else ""
                labels.add(name + extra + if (g.isTrackSelected(i)) "  ✓" else "")
                val group = g.mediaTrackGroup
                actions.add {
                    if (type == C.TRACK_TYPE_TEXT) subLabel = f.label
                    p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(type, false)
                        .setOverrideForType(TrackSelectionOverride(group, i))
                        .build()
                }
            }
        }
        if (n == 0) {
            setStatus(if (type == C.TRACK_TYPE_TEXT) t(R.string.no_subtitles)
                else t(R.string.one_audio_track), Col.DIM, true)
            return
        }
        AlertDialog.Builder(this)
            .setTitle(if (type == C.TRACK_TYPE_TEXT) t(R.string.subtitles) else t(R.string.audio))
            .setItems(labels.toTypedArray()) { _, w -> actions[w](); showControls() }
            .show()
    }
}
