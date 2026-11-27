package com.example.lightplayer

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.ContentUris
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.SeekBar
import android.widget.Toast
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture

private val BG = Color.parseColor("#121214")
private val CARD = Color.parseColor("#1E1E22")
private val FG = Color.parseColor("#EDEDEF")
private val MUTED = Color.parseColor("#9A9AA3")
private val ACC = Color.parseColor("#7C9CFF")

class MainActivity : Activity() {
    private class Row(val title: String, val sub: String)

    private var future: ListenableFuture<MediaController>? = null
    private var c: MediaController? = null
    private val h = Handler(Looper.getMainLooper())
    private var dragging = false
    private var asked = false
    private val rows = mutableListOf<Row>()
    private var playing = -1

    private lateinit var count: TextView
    private lateinit var empty: TextView
    private lateinit var title: TextView
    private lateinit var artist: TextView
    private lateinit var cur: TextView
    private lateinit var dur: TextView
    private lateinit var seek: SeekBar
    private lateinit var play: Button
    private lateinit var shuffle: Button
    private lateinit var repeat: Button

    private val tick = object : Runnable {
        override fun run() { progress(); h.postDelayed(this, 500) }
    }
    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) { refresh() }
        override fun onTimelineChanged(t: Timeline, reason: Int) { rebuildList() }
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            h.removeCallbacks(tick)
            if (isPlaying) h.post(tick) else progress()
        }
    }

    private val adapter = object : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(i: Int) = rows[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun getView(i: Int, v: View?, parent: ViewGroup?): View {
            val row = (v as? LinearLayout) ?: LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(8), dp(10), dp(8), dp(10))
                addView(TextView(context).apply { textSize = 16f; maxLines = 1; ellipsize = TextUtils.TruncateAt.END; typeface = face("sans-serif-medium", 500) })
                addView(TextView(context).apply { textSize = 13f; maxLines = 1; setTextColor(MUTED); typeface = face("sans-serif-light", 300) })
            }
            val r = rows[i]
            (row.getChildAt(0) as TextView).apply { text = r.title; setTextColor(if (i == playing) ACC else FG) }
            (row.getChildAt(1) as TextView).text = r.sub
            return row
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun fmt(ms: Long): String { val s = (ms / 1000).coerceAtLeast(0); return "%d:%02d".format(s / 60, s % 60) }
    // Optional custom font: drop a .ttf at app/src/main/assets/fonts/click.ttf and it is used everywhere.
    // Without it, the app falls back to Android's built-in Roboto styles (no extra size).
    private val custom: Typeface? by lazy {
        try { Typeface.createFromAsset(assets, "fonts/click.ttf") } catch (_: Exception) { null }
    }
    private fun face(system: String, weight: Int = 400): Typeface =
        custom?.let { Typeface.create(it, weight, false) } ?: Typeface.create(system, Typeface.NORMAL)

    private fun txt(size: Float, color: Int, system: String = "sans-serif", weight: Int = 400) = TextView(this).apply {
        textSize = size; setTextColor(color); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        typeface = face(system, weight)
    }
    private fun btn(t: String, onClick: () -> Unit) = Button(this).apply {
        text = t; textSize = 22f; setTextColor(FG); background = null
        minWidth = 0; minimumWidth = 0; setPadding(dp(14), dp(8), dp(14), dp(8))
        setOnClickListener { onClick() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
            setPadding(dp(16), dp(8), dp(16), dp(12))
            fitsSystemWindows = true
        }
        root.addView(txt(32f, FG, "sans-serif-light", 300).apply { text = "Songs"; letterSpacing = 0.03f })
        count = txt(13f, MUTED, "sans-serif-condensed").apply { letterSpacing = 0.06f }; root.addView(count)

        // song list (fills the screen)
        empty = txt(15f, MUTED, "sans-serif-light", 300).apply { text = "No songs found"; gravity = Gravity.CENTER }
        val list = ListView(this).apply {
            adapter = this@MainActivity.adapter
            divider = null
            isFastScrollEnabled = true
            setOnItemClickListener { _, _, pos, _ -> c?.run { seekTo(pos, 0); play() } }
            setOnItemLongClickListener { _, _, pos, _ -> playNext(pos); true }
        }
        val frame = FrameLayout(this)
        frame.addView(list); frame.addView(empty, FrameLayout.LayoutParams(-1, -1))
        list.emptyView = empty
        root.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8) })

        // player card (bottom)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(8))
            background = GradientDrawable().apply { setColor(CARD); cornerRadius = dp(20).toFloat() }
        }
        title = txt(18f, FG, "sans-serif-medium", 500).apply { text = "Nothing playing" }
        artist = txt(13f, MUTED, "sans-serif-light", 300)
        card.addView(title); card.addView(artist)

        val timeRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        cur = txt(12f, MUTED, "sans-serif-condensed").apply { text = "0:00" }
        dur = txt(12f, MUTED, "sans-serif-condensed").apply { text = "0:00" }
        seek = SeekBar(this).apply {
            progressTintList = ColorStateList.valueOf(ACC)
            thumbTintList = ColorStateList.valueOf(ACC)
        }
        timeRow.addView(cur); timeRow.addView(seek, LinearLayout.LayoutParams(0, -2, 1f)); timeRow.addView(dur)
        card.addView(timeRow)

        val ctl = LinearLayout(this).apply { gravity = Gravity.CENTER }
        shuffle = btn("⇄") { c?.let { it.shuffleModeEnabled = !it.shuffleModeEnabled } }
        play = btn("▶") { c?.let { if (it.isPlaying) it.pause() else it.play() } }.apply {
            setTextColor(BG)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(ACC) }
        }
        repeat = btn("↻") {
            c?.let { it.repeatMode = if (it.repeatMode == Player.REPEAT_MODE_OFF) Player.REPEAT_MODE_ALL else Player.REPEAT_MODE_OFF }
        }
        ctl.addView(shuffle)
        ctl.addView(btn("⏮") { c?.seekToPrevious() })
        ctl.addView(play, LinearLayout.LayoutParams(dp(56), dp(56)).apply { setMargins(dp(8), 0, dp(8), 0) })
        ctl.addView(btn("⏭") { c?.seekToNext() })
        ctl.addView(repeat)
        card.addView(ctl)
        root.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        setContentView(root)

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) { if (fromUser) cur.text = fmt(p * 1000L) }
            override fun onStartTrackingTouch(s: SeekBar) { dragging = true }
            override fun onStopTrackingTouch(s: SeekBar) { c?.seekTo(s.progress * 1000L); dragging = false }
        })
    }

    override fun onStart() {
        super.onStart()
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val f = MediaController.Builder(this, token).buildAsync()
        future = f
        f.addListener({
            c = f.get().also { it.addListener(listener) }
            rebuildList(); refresh(); ensureLibrary()
            progress()
            if (c?.isPlaying == true) h.post(tick)
        }, mainExecutor)
    }

    override fun onStop() {
        h.removeCallbacks(tick)
        c?.removeListener(listener)
        future?.let { MediaController.releaseFuture(it) }
        c = null; future = null
        super.onStop()
    }

    // Long-press a song to make it play right after the current one.
    private fun playNext(pos: Int) {
        val p = c ?: return
        val cur = p.currentMediaItemIndex
        if (pos !in rows.indices || pos == cur) return
        val name = rows[pos].title
        if (p.shuffleModeEnabled) p.shuffleModeEnabled = false   // "next" only makes sense in list order
        p.moveMediaItem(pos, if (pos > cur) cur + 1 else cur)
        Toast.makeText(this, "Up next: $name", Toast.LENGTH_SHORT).show()
    }

    // ---- library -------------------------------------------------------------------------
    private val audioPerm get() =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE

    private fun ensureLibrary() {
        if (checkSelfPermission(audioPerm) == PackageManager.PERMISSION_GRANTED) loadLibrary()
        else if (!asked) {
            asked = true
            val perms = buildList { add(audioPerm); if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS) }
            requestPermissions(perms.toTypedArray(), 2)
        } else empty.text = "Allow music access to see your songs"
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        ensureLibrary()
    }

    private fun loadLibrary() {
        if ((c?.mediaItemCount ?: 1) > 0) return   // already loaded (service kept its playlist)
        Thread {
            val base = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            val items = mutableListOf<MediaItem>()
            val cols = arrayOf(
                MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE,
                MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.DURATION
            )
            contentResolver.query(
                base, cols, "${MediaStore.Audio.Media.IS_MUSIC} != 0", null,
                "${MediaStore.Audio.Media.TITLE} COLLATE NOCASE ASC"
            )?.use { q ->
                while (q.moveToNext()) {
                    val id = q.getLong(0)
                    val artistName = q.getString(2)?.takeIf { it != "<unknown>" } ?: "Unknown artist"
                    items += MediaItem.Builder()
                        .setMediaId(id.toString())
                        .setUri(ContentUris.withAppendedId(base, id))
                        .setMediaMetadata(
                            MediaMetadata.Builder()
                                .setTitle(q.getString(1) ?: "Unknown")
                                .setArtist(artistName)
                                .setDurationMs(q.getLong(3))
                                .build()
                        ).build()
                }
            }
            h.post {
                c?.let { if (it.mediaItemCount == 0) { it.setMediaItems(items); it.prepare() } }
            }
        }.start()
    }

    // ---- UI sync -------------------------------------------------------------------------
    private fun rebuildList() {
        val p = c ?: return
        rows.clear()
        for (i in 0 until p.mediaItemCount) {
            val m = p.getMediaItemAt(i).mediaMetadata
            rows += Row(m.title?.toString() ?: "Track ${i + 1}", "${m.artist ?: ""} · ${fmt(m.durationMs ?: 0L)}")
        }
        count.text = "${rows.size} songs"
        adapter.notifyDataSetChanged()
    }

    private fun refresh() {
        val p = c ?: return
        val m = p.currentMediaItem?.mediaMetadata
        title.text = m?.title ?: "Nothing playing"
        artist.text = m?.artist ?: ""
        play.text = if (p.isPlaying) "⏸" else "▶"
        shuffle.alpha = if (p.shuffleModeEnabled) 1f else 0.4f
        repeat.alpha = if (p.repeatMode != Player.REPEAT_MODE_OFF) 1f else 0.4f
        val idx = if (p.mediaItemCount > 0) p.currentMediaItemIndex else -1
        if (idx != playing) { playing = idx; adapter.notifyDataSetChanged() }
    }

    private fun progress() {
        val p = c ?: return
        val d = p.duration
        if (d > 0 && !dragging) {
            val max = (d / 1000).toInt()
            if (seek.max != max) seek.max = max
            seek.progress = (p.currentPosition / 1000).toInt()
            cur.text = fmt(p.currentPosition)
        }
        dur.text = if (d > 0) fmt(d) else "0:00"
    }
}
