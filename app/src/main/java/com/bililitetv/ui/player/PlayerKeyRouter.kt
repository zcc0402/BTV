package com.bililitetv.ui.player

import android.view.KeyEvent

enum class AudioOnlyKeyAction {
    PASSTHROUGH_SYSTEM,
    TOGGLE_PLAY_PAUSE,
    SEEK_BACK,
    SEEK_FORWARD,
    EXIT_AUDIO_ONLY
}

/**
 * Pure, unit-testable D-pad key routing rules for PlayerActivity.
 * Ensures audio-only mode preserves playback controls without swallowing hardware keys,
 * and STATE_ENDED always rewinds to 0 before resuming playback.
 */
object PlayerKeyRouter {

    fun routeAudioOnlyKey(keyCode: Int): AudioOnlyKeyAction = when (keyCode) {
        KeyEvent.KEYCODE_VOLUME_UP,
        KeyEvent.KEYCODE_VOLUME_DOWN,
        KeyEvent.KEYCODE_VOLUME_MUTE -> AudioOnlyKeyAction.PASSTHROUGH_SYSTEM

        KeyEvent.KEYCODE_DPAD_CENTER,
        KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> AudioOnlyKeyAction.TOGGLE_PLAY_PAUSE

        KeyEvent.KEYCODE_DPAD_LEFT -> AudioOnlyKeyAction.SEEK_BACK
        KeyEvent.KEYCODE_DPAD_RIGHT -> AudioOnlyKeyAction.SEEK_FORWARD

        KeyEvent.KEYCODE_BACK,
        KeyEvent.KEYCODE_MENU,
        KeyEvent.KEYCODE_DPAD_UP,
        KeyEvent.KEYCODE_DPAD_DOWN -> AudioOnlyKeyAction.EXIT_AUDIO_ONLY

        else -> AudioOnlyKeyAction.PASSTHROUGH_SYSTEM
    }

    const val TAP_SCRUB_COMMIT_DELAY_MS = 260L
    const val HELD_SCRUB_FALLBACK_DELAY_MS = 380L

    fun shouldSeekToStartOnPlay(isPlaying: Boolean, isEnded: Boolean): Boolean =
        !isPlaying && isEnded

    fun isScrubKey(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
            keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ||
            keyCode == KeyEvent.KEYCODE_MEDIA_REWIND ||
            keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD

    fun scrubCommitDelayMs(wasHeldRepeat: Boolean): Long =
        if (wasHeldRepeat) HELD_SCRUB_FALLBACK_DELAY_MS else TAP_SCRUB_COMMIT_DELAY_MS

    fun shouldCommitScrubOnKeyUp(keyCode: Int, isScrubbing: Boolean, wasHeldRepeat: Boolean): Boolean =
        isScrubbing && wasHeldRepeat && isScrubKey(keyCode)
}
