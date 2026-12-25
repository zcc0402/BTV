package com.bililitetv.ui.player

enum class PlayerEndAction {
    SLEEP_EXIT,
    DISMISSED_STAY,
    PAUSE_AT_END,
    NEXT_PART,
    ZAP_CHANNEL,
    AUTO_RELATED,
    NONE
}

/**
 * Pure, unit-testable end-of-playback decision state machine.
 * Enforces strict priority: Sleep timer > user dismiss > playEndMode=pause > next part > TV zap > auto related.
 */
object PlayerEndPolicy {

    fun resolve(
        sleepMode: Int,
        upNextDismissed: Boolean,
        isTvChannelMode: Boolean,
        playEndMode: Int,
        hasNextPart: Boolean
    ): PlayerEndAction = when {
        sleepMode == -1 -> PlayerEndAction.SLEEP_EXIT
        upNextDismissed -> PlayerEndAction.DISMISSED_STAY
        !isTvChannelMode && playEndMode == 2 -> PlayerEndAction.PAUSE_AT_END
        hasNextPart -> PlayerEndAction.NEXT_PART
        isTvChannelMode -> PlayerEndAction.ZAP_CHANNEL
        playEndMode == 0 -> PlayerEndAction.AUTO_RELATED
        else -> PlayerEndAction.NONE
    }
}
