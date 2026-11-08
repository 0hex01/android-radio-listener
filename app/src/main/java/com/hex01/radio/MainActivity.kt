package com.hex01.radio

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

@UnstableApi
class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observation: Job? = null
    private var radio: RadioService? = null
    private var bound = false
    private var shownArtwork: Bitmap? = null

    private lateinit var play: Button
    private lateinit var mute: Button
    private lateinit var volume: SeekBar
    private lateinit var volumeLabel: TextView
    private lateinit var station: TextView
    private lateinit var playback: TextView
    private lateinit var nowPlaying: TextView
    private lateinit var artwork: ImageView

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            radio = (binder as RadioService.LocalBinder).service
            observation = scope.launch {
                radio?.state?.collect { render(it) }
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            observation?.cancel()
            radio = null
            play.isEnabled = false
            playback.setText(R.string.player_disconnected)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        volumeControlStream = AudioManager.STREAM_MUSIC
        setContentView(R.layout.activity_main)
        play = findViewById(R.id.play)
        mute = findViewById(R.id.mute)
        volume = findViewById(R.id.volume)
        volumeLabel = findViewById(R.id.volume_label)
        station = findViewById(R.id.live_status)
        playback = findViewById(R.id.playback_status)
        nowPlaying = findViewById(R.id.now_playing)
        artwork = findViewById(R.id.artwork)
        play.setOnClickListener {
            val current = radio?.state?.value ?: return@setOnClickListener
            if (current.active) radio?.stopPlayback()
            else if (current.station == StationStatus.OFFLINE) toast(R.string.offline_hint)
            else startForegroundService(Intent(this, RadioService::class.java).setAction(RadioService.PLAY))
        }
        mute.setOnClickListener { radio?.toggleMute() }
        volume.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) radio?.setVolume(progress)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar) {}
            override fun onStopTrackingTouch(seekBar: SeekBar) {}
        })
        findViewById<Button>(R.id.copy_url).setOnClickListener {
            getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("0hex01 radio stream", StationProtocol.STREAM))
            toast(R.string.copied)
        }
        findViewById<Button>(R.id.open_player).setOnClickListener {
            open(
                Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(StationProtocol.STREAM), "audio/mpeg"),
                R.string.no_player
            ) { radio?.stopPlayback() }
        }
        findViewById<Button>(R.id.share).setOnClickListener {
            open(
                Intent.createChooser(
                    Intent(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, "0hex01 RADIO\n${StationProtocol.STREAM}")
                        .putExtra(Intent.EXTRA_SUBJECT, getString(R.string.app_name)),
                    getString(R.string.share)
                ), R.string.no_share
            )
        }
        findViewById<Button>(R.id.website).setOnClickListener {
            open(Intent(Intent.ACTION_VIEW, Uri.parse(StationProtocol.WEBSITE)), R.string.no_browser)
        }
        findViewById<Button>(R.id.refresh).setOnClickListener {
            radio?.refresh()
            toastText("Refreshing station information")
        }
    }

    override fun onStart() {
        super.onStart()
        bound = bindService(Intent(this, RadioService::class.java), connection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        observation?.cancel()
        radio = null
        if (bound) {
            unbindService(connection)
            bound = false
        }
        super.onStop()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun render(state: RadioState) {
        play.isEnabled = true
        play.setText(if (state.active) R.string.stop else R.string.play)
        playback.text = state.message
        station.text = when (state.station) {
            StationStatus.LIVE -> "●  LIVE"
            StationStatus.OFFLINE -> "●  OFFLINE"
            StationStatus.CHECKING -> "●  CHECKING"
            StationStatus.UNKNOWN -> "●  STATUS UNAVAILABLE"
        }
        station.setTextColor(getColor(if (state.station == StationStatus.LIVE) R.color.live else R.color.muted))
        mute.setText(if (state.muted) R.string.unmute else R.string.mute)
        mute.contentDescription = getString(if (state.muted) R.string.unmute else R.string.mute)
        volume.progress = state.volume
        volumeLabel.text = getString(R.string.volume_percent, if (state.muted) 0 else state.volume)
        nowPlaying.text = state.track.display
        nowPlaying.visibility = if (state.track.display.isEmpty()) View.GONE else View.VISIBLE
        if (shownArtwork !== state.track.artwork) {
            shownArtwork = state.track.artwork
            artwork.setImageBitmap(shownArtwork)
        }
        artwork.visibility = if (shownArtwork == null) View.GONE else View.VISIBLE
    }

    private fun open(intent: Intent, failureMessage: Int, onOpened: () -> Unit = {}) {
        try {
            startActivity(intent)
            onOpened()
        } catch (_: ActivityNotFoundException) {
            toast(failureMessage)
        }
    }

    private fun toast(message: Int) = toastText(getString(message))
    private fun toastText(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
}
