package com.shadowing.app.domain.model

const val LEVEL_UP_STREAK_TARGET = 10

enum class ScoringProvider {
    MOCK,
    AZURE,
    GEMINI
}

data class ShadowingSettings(
    val accuracyThreshold: Int = 80,
    val speechRate: Float = 1.0f,
    val useDefaultSentenceLength: Boolean = true,
    val maxWordsPerSentence: Int = 28,
    val drillFailThreshold: Int = 3,
    val maxDrillAttempts: Int = 5,
    val drillSpeechRate: Float = 0.65f,
    val scoringProvider: ScoringProvider = ScoringProvider.MOCK,
    val azureApiKey: String = "",
    val azureRegion: String = "eastus",
    val geminiApiKey: String = "",
    val useMockEvaluator: Boolean = true
)

data class PhonemeAssessment(
    val phoneme: String,
    val accuracyScore: Int
)

data class WordAssessment(
    val word: String,
    val accuracyScore: Int,
    val errorType: String,
    val phonemes: List<PhonemeAssessment> = emptyList()
)

data class PronunciationResult(
    val recognizedText: String,
    val accuracyScore: Int,
    val fluencyScore: Int,
    val completenessScore: Int,
    val words: List<WordAssessment>,
    val coachingTip: String = ""
)

sealed interface RecordingOutcome {
    data class Captured(val wavBytes: ByteArray, val durationMs: Long) : RecordingOutcome
    data object NoSpeechDetected : RecordingOutcome
}

interface MicRecorder {
    suspend fun recordUtterance(trailingSilenceMs: Long, maxDurationMs: Long): RecordingOutcome
}

enum class EnginePhase {
    IDLE,
    SENTENCE_PLAYBACK,
    LISTENING,
    EVALUATING,
    FEEDBACK_RETRY,
    WORD_DRILL,
    ADVANCING,
    PAUSED
}

data class ShadowingUiState(
    val documentId: Long = 0L,
    val documentTitle: String = "",
    val currentSentenceIndex: Int = 0,
    val totalSentences: Int = 0,
    val currentSentence: String = "",
    val phase: EnginePhase = EnginePhase.IDLE,
    val activeDrillWord: String? = null,
    val drillWordsQueue: List<String> = emptyList(),
    val currentDrillWordIndex: Int = 0,
    val totalDrillWords: Int = 0,
    val drillAttempt: Int = 0,
    val lastScore: Int? = null,
    val accuracyThreshold: Int = 80,
    val failedWords: Set<String> = emptySet(),
    val passedWords: Set<String> = emptySet(),
    val lastCoachingTip: String = "",
    val statusMessage: String = "Ready to start",
    val activeWordStart: Int? = null,
    val activeWordEnd: Int? = null,
    val consecutivePasses: Int = 0,
    val triesLeftToNextLevel: Int = LEVEL_UP_STREAK_TARGET,
    val currentWordsPerTurn: Int = 28,
    val isLevelProgressionActive: Boolean = false
)

sealed interface ShadowingAction {
    data object StartOrResume : ShadowingAction
    data object Pause : ShadowingAction
    data object TogglePause : ShadowingAction
    data object SkipNext : ShadowingAction
    data object RepeatOrPrevious : ShadowingAction
    data object GpsAudioFocusLost : ShadowingAction
    data object GpsAudioFocusRegained : ShadowingAction
}
