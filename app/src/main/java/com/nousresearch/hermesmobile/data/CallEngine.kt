package com.nousresearch.hermesmobile.data

/**
 * What the ViewModel drives on a call, whichever engine runs it: the chained loop ([VoiceCallLoop], STT → turn →
 * TTS) or GPT-Live ([VoiceLiveLoop], full duplex). The VM feeds the bound chat's turn events in and gets the screen
 * state and the end back through the engine's host.
 */
interface CallTurns {
    /** The bot's turn started in the call's chat. */
    fun onTurnStarted()
    fun onTurnDelta(text: String)
    /** The turn finished (or was stopped). */
    fun onTurnEnded()
    /** An approval waits in this chat: the voice points at the card (never approvable by voice). */
    fun onApprovalWaiting(botName: String)
    /** The spoken turn the call sent did not go out (refused, failed, or held behind another message). */
    fun onVoiceSubmitFailed()
}

interface CallEngine {
    val turns: CallTurns
    fun hangUp()
    fun chatClosed()
    fun setMuted(muted: Boolean)
    fun selectRoute(kind: CallRouteKind)
}
