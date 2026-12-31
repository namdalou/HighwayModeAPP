package com.example.highwaymode.nav

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.os.SystemClock
import com.example.highwaymode.alerts.AlertManager

/**
 * ナビのアプリの音声案内が流れたことを知る（v2.29）。
 *
 * 音声の案内が流れたら、ナビの案内は進んでいる。その直後に通知を読みに行き、それでも新しい案内の通知が無ければ
 * 「道なり」とは言わないようにする（[com.example.highwaymode.core.route.NavSession]）。
 * 音声の中身は聞かない（録音しない）。端末で鳴っている音の種類（「ナビの案内」）が変わった知らせを受けるだけなので、
 * 権限は要らず、待っている間は何も動かない。
 */
class PromptWatch(private val onPrompt: () -> Unit) {

    private var am: AudioManager? = null
    private var speaking = false
    private var lastMs = 0L

    private val callback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) = update(configs)
    }

    private fun update(configs: List<AudioPlaybackConfiguration>?) {
        val now = configs?.any { it.audioAttributes.usage == AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE } == true
        val started = now && !speaking
        speaking = now
        if (!started) return
        val t = SystemClock.elapsedRealtime()
        // このアプリ自身の音声案内（オービスなど）は数えない
        if (AlertManager.spokeWithin(OWN_VOICE_MS) || t - lastMs < MIN_GAP_MS) return
        lastMs = t
        onPrompt()
    }

    fun start(ctx: Context, handler: Handler) {
        if (am != null) return
        val m = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        try {
            speaking = false
            m.registerAudioPlaybackCallback(callback, handler)
            am = m
        } catch (e: RuntimeException) {
            // 使えない端末では、音声をきっかけにしない
        }
    }

    fun stop() {
        val m = am ?: return
        am = null
        try {
            m.unregisterAudioPlaybackCallback(callback)
        } catch (e: RuntimeException) {
            // 登録されていない
        }
    }

    private companion object {
        /** このアプリの音声案内を始めてから、これだけの間に鳴った案内は自分のものとみなす */
        const val OWN_VOICE_MS = 15_000L
        /** 続けて鳴った案内（区切りのある文）は 1 回と数える */
        const val MIN_GAP_MS = 4000L
    }
}
