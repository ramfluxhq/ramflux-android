// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.data

import org.ramflux.sdk.VoiceTranscriptMetadata
import org.ramflux.sdk.VoiceTranscriptUpdated

/** Canonical status of an on-device `TinyASR` voice-note transcription record or stream update. */
enum class VoiceTranscriptStatus {
    FETCHING_AUDIO,
    DOWNLOADING_MODEL,
    TRANSCRIBING,
    READY,
    NO_SPEECH,
    FAILED,
    ;

    companion object {
        fun of(wire: String): VoiceTranscriptStatus = when (wire.trim().lowercase(java.util.Locale.ROOT)) {
            VoiceTranscriptRecord.PHASE_FETCHING_AUDIO -> FETCHING_AUDIO
            VoiceTranscriptRecord.PHASE_DOWNLOADING_MODEL -> DOWNLOADING_MODEL
            VoiceTranscriptRecord.PHASE_TRANSCRIBING -> TRANSCRIBING
            "ready" -> READY
            "no_speech" -> NO_SPEECH
            else -> FAILED
        }
    }
}

/** Hydrated or completed voice-note transcription record from Core (`voice_transcript` / `conversation.transcribe_voice`). */
data class VoiceTranscriptRecord(
    val status: VoiceTranscriptStatus,
    val text: String = "",
    val language: String? = null,
    val modelPack: String? = null,
    val durationMs: Long? = null,
    val transcribedAtMs: Long? = null,
    val cached: Boolean = false,
    val errorCode: String? = null,
) {
    fun toUiState(): VoiceTranscriptUiState = when (status) {
        VoiceTranscriptStatus.READY -> if (text.isNotBlank()) {
            VoiceTranscriptUiState.Ready(
                text = text,
                language = language,
                modelPack = modelPack,
                transcribedAtMs = transcribedAtMs,
            )
        } else {
            VoiceTranscriptUiState.NoSpeech
        }
        VoiceTranscriptStatus.NO_SPEECH -> VoiceTranscriptUiState.NoSpeech
        VoiceTranscriptStatus.FAILED -> VoiceTranscriptUiState.Failed(errorCode)
        VoiceTranscriptStatus.DOWNLOADING_MODEL -> VoiceTranscriptUiState.Loading(PHASE_DOWNLOADING_MODEL)
        VoiceTranscriptStatus.FETCHING_AUDIO -> VoiceTranscriptUiState.Loading(PHASE_FETCHING_AUDIO)
        VoiceTranscriptStatus.TRANSCRIBING -> VoiceTranscriptUiState.Loading(PHASE_TRANSCRIBING)
    }

    override fun toString() = "VoiceTranscriptRecord(<redacted>)"

    companion object {
        const val PHASE_DOWNLOADING_MODEL = "downloading_model"
        const val PHASE_FETCHING_AUDIO = "fetching_audio"
        const val PHASE_TRANSCRIBING = "transcribing"
    }
}

/** Live stream update from `voice.transcript.updated` for in-flight phase transitions and settlement. */
data class VoiceTranscriptSignal(
    val conversationId: String?,
    val groupId: String?,
    val messageId: String,
    val status: VoiceTranscriptStatus,
    val phase: String? = null,
    val progressPct: Int? = null,
    val text: String? = null,
    val language: String? = null,
    val modelPack: String? = null,
    val durationMs: Long? = null,
    val transcribedAtMs: Long? = null,
    val errorCode: String? = null,
) {
    fun toUiState(): VoiceTranscriptUiState = when (status) {
        VoiceTranscriptStatus.FETCHING_AUDIO ->
            VoiceTranscriptUiState.Loading(phase ?: VoiceTranscriptRecord.PHASE_FETCHING_AUDIO)
        VoiceTranscriptStatus.DOWNLOADING_MODEL ->
            VoiceTranscriptUiState.Loading(phase ?: VoiceTranscriptRecord.PHASE_DOWNLOADING_MODEL)
        VoiceTranscriptStatus.TRANSCRIBING ->
            VoiceTranscriptUiState.Loading(phase ?: VoiceTranscriptRecord.PHASE_TRANSCRIBING)
        VoiceTranscriptStatus.READY -> if (!text.isNullOrBlank()) {
            VoiceTranscriptUiState.Ready(
                text = text.trim(),
                language = language,
                modelPack = modelPack,
                transcribedAtMs = transcribedAtMs,
            )
        } else {
            VoiceTranscriptUiState.Loading(phase ?: VoiceTranscriptRecord.PHASE_TRANSCRIBING)
        }
        VoiceTranscriptStatus.NO_SPEECH -> VoiceTranscriptUiState.NoSpeech
        VoiceTranscriptStatus.FAILED -> VoiceTranscriptUiState.Failed(errorCode)
    }

    fun toRecordOrNull(): VoiceTranscriptRecord? = when (status) {
        VoiceTranscriptStatus.READY -> text?.trim()?.takeIf { it.isNotEmpty() }?.let { clean ->
            VoiceTranscriptRecord(
                status = VoiceTranscriptStatus.READY,
                text = clean,
                language = language,
                modelPack = modelPack,
                durationMs = durationMs,
                transcribedAtMs = transcribedAtMs,
            )
        }
        VoiceTranscriptStatus.NO_SPEECH -> VoiceTranscriptRecord(
            status = VoiceTranscriptStatus.NO_SPEECH,
            text = "",
            durationMs = durationMs,
            transcribedAtMs = transcribedAtMs,
        )
        else -> null
    }

    override fun toString() = "VoiceTranscriptSignal(<redacted>)"
}

/** Deterministic 5-state UI model for voice-note speech-to-text across 1:1 DM, Agent DM, Notepad, and MLS Group. */
sealed interface VoiceTranscriptUiState {
    data object Idle : VoiceTranscriptUiState
    data class Loading(val phase: String? = null) : VoiceTranscriptUiState
    data class Ready(
        val text: String,
        val language: String? = null,
        val modelPack: String? = null,
        val transcribedAtMs: Long? = null,
    ) : VoiceTranscriptUiState {
        override fun toString() = "VoiceTranscriptUiState.Ready(<redacted>)"
    }
    data object NoSpeech : VoiceTranscriptUiState
    data class Failed(val errorCode: String? = null) : VoiceTranscriptUiState
}

internal fun VoiceTranscriptMetadata.toRecord(): VoiceTranscriptRecord = VoiceTranscriptRecord(
    status = VoiceTranscriptStatus.of(status),
    text = text,
    language = language,
    modelPack = modelPack,
    durationMs = durationMs,
    transcribedAtMs = transcribedAtMs,
    cached = cached,
    errorCode = errorCode,
)

internal fun VoiceTranscriptUpdated.toSignal(): VoiceTranscriptSignal = VoiceTranscriptSignal(
    conversationId = conversationId,
    groupId = groupId,
    messageId = messageId,
    status = VoiceTranscriptStatus.of(status),
    phase = phase,
    progressPct = progressPct,
    text = text,
    language = language,
    modelPack = modelPack,
    durationMs = durationMs,
    transcribedAtMs = transcribedAtMs,
    errorCode = errorCode,
)
