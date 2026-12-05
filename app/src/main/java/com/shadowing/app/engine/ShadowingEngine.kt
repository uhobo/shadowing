package com.shadowing.app.engine

import com.shadowing.app.domain.model.EnginePhase
import com.shadowing.app.domain.model.LEVEL_UP_STREAK_TARGET
import com.shadowing.app.domain.model.MicRecorder
import com.shadowing.app.domain.model.PronunciationResult
import com.shadowing.app.domain.model.RecordingOutcome
import com.shadowing.app.domain.model.ShadowingAction
import com.shadowing.app.domain.model.ShadowingSettings
import com.shadowing.app.domain.model.ShadowingUiState
import com.shadowing.app.evaluation.PronunciationEvaluator
import com.shadowing.app.tts.EarconType
import com.shadowing.app.tts.SpeechSynthesizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class ShadowingEngine(
    private val scope: CoroutineScope,
    private val tts: SpeechSynthesizer,
    private val recorder: MicRecorder,
    private val evaluator: PronunciationEvaluator,
    private val settingsFlow: StateFlow<ShadowingSettings>,
    private val onProgressSaved: suspend (documentId: Long, sentenceIndex: Int) -> Unit = { _, _ -> },
    private val onLevelUpMaxWords: suspend (newMaxWords: Int) -> Unit = {}
) {
    private val _uiState = MutableStateFlow(ShadowingUiState())
    val uiState: StateFlow<ShadowingUiState> = _uiState.asStateFlow()

    private var rawSentences: List<String> = emptyList()
    private var sentences: List<String> = emptyList()
    private var appliedMaxWords: Int = settingsFlow.value.maxWordsPerSentence
    private var appliedUseDefaultLength: Boolean = settingsFlow.value.useDefaultSentenceLength
    private var loopJob: Job? = null
    private val consecutiveWordFails = mutableMapOf<String, Int>()
    private var consecutiveSentenceFails: Int = 0
    private var pendingDrillWords: List<String> = emptyList()
    var isPausedByAudioFocus: Boolean = false
        private set
    private var sentenceStartedAtEpochMs = 0L

    init {
        scope.launch {
            tts.activeWordRange.collect { range ->
                _uiState.update { state ->
                    if (state.phase == EnginePhase.SENTENCE_PLAYBACK) {
                        state.copy(
                            activeWordStart = range?.start,
                            activeWordEnd = range?.end
                        )
                    } else {
                        state.copy(
                            activeWordStart = null,
                            activeWordEnd = null
                        )
                    }
                }
            }
        }
        scope.launch {
            settingsFlow.collect { settings ->
                val newMaxWords = settings.maxWordsPerSentence
                val newUseDefault = settings.useDefaultSentenceLength
                if ((newMaxWords != appliedMaxWords || newUseDefault != appliedUseDefaultLength) && rawSentences.isNotEmpty()) {
                    appliedMaxWords = newMaxWords
                    appliedUseDefaultLength = newUseDefault
                    val effectiveWords = if (newUseDefault) 28 else newMaxWords
                    val progressionActive = !newUseDefault && newMaxWords < 30
                    val isIdleOrPaused = _uiState.value.phase == EnginePhase.IDLE || _uiState.value.phase == EnginePhase.PAUSED
                    if (isIdleOrPaused) {
                        sentences = com.shadowing.app.content.SentenceSegmenter.enforceMaxWords(
                            sentences = rawSentences,
                            maxWords = newMaxWords,
                            useDefaultFullSentences = newUseDefault
                        )
                        val safeIdx = if (sentences.isEmpty()) 0 else _uiState.value.currentSentenceIndex.coerceIn(0, sentences.lastIndex)
                        _uiState.update {
                            it.copy(
                                accuracyThreshold = settings.accuracyThreshold,
                                currentSentenceIndex = safeIdx,
                                totalSentences = sentences.size,
                                currentSentence = sentences.getOrElse(safeIdx) { "" },
                                consecutivePasses = 0,
                                triesLeftToNextLevel = LEVEL_UP_STREAK_TARGET,
                                currentWordsPerTurn = effectiveWords,
                                isLevelProgressionActive = progressionActive
                            )
                        }
                        return@collect
                    }
                }
                val effectiveWords = if (newUseDefault) 28 else appliedMaxWords
                val progressionActive = !newUseDefault && appliedMaxWords < 30
                _uiState.update {
                    it.copy(
                        accuracyThreshold = settings.accuracyThreshold,
                        currentWordsPerTurn = effectiveWords,
                        isLevelProgressionActive = progressionActive
                    )
                }
            }
        }
    }

    fun loadSession(
        documentId: Long,
        title: String,
        sentences: List<String>,
        startIndex: Int = 0
    ) {
        stopCurrentJob()
        this.rawSentences = sentences
        this.appliedMaxWords = settingsFlow.value.maxWordsPerSentence
        this.appliedUseDefaultLength = settingsFlow.value.useDefaultSentenceLength
        this.sentences = com.shadowing.app.content.SentenceSegmenter.enforceMaxWords(
            sentences = sentences,
            maxWords = appliedMaxWords,
            useDefaultFullSentences = appliedUseDefaultLength
        )
        consecutiveWordFails.clear()
        consecutiveSentenceFails = 0
        pendingDrillWords = emptyList()
        isPausedByAudioFocus = false
        val safeIndex = if (this.sentences.isEmpty()) 0 else startIndex.coerceIn(0, this.sentences.lastIndex)
        val effectiveWords = if (appliedUseDefaultLength) 28 else appliedMaxWords
        _uiState.value = ShadowingUiState(
            documentId = documentId,
            documentTitle = title,
            currentSentenceIndex = safeIndex,
            totalSentences = this.sentences.size,
            currentSentence = this.sentences.getOrElse(safeIndex) { "" },
            phase = EnginePhase.IDLE,
            accuracyThreshold = settingsFlow.value.accuracyThreshold,
            statusMessage = if (this.sentences.isEmpty()) "No sentences loaded" else "Ready to practice",
            consecutivePasses = 0,
            triesLeftToNextLevel = LEVEL_UP_STREAK_TARGET,
            currentWordsPerTurn = effectiveWords,
            isLevelProgressionActive = !appliedUseDefaultLength && appliedMaxWords < 30
        )
    }

    fun setStatusMessage(message: String) {
        _uiState.update { it.copy(statusMessage = message) }
    }

    fun dispatch(action: ShadowingAction) {
        when (action) {
            ShadowingAction.StartOrResume -> {
                isPausedByAudioFocus = false
                if (sentences.isEmpty()) return
                if (loopJob?.isActive == true && _uiState.value.phase != EnginePhase.PAUSED) return
                startLoop()
            }
            ShadowingAction.Pause -> {
                isPausedByAudioFocus = false
                pauseLoop("Paused")
            }
            ShadowingAction.TogglePause -> {
                if (_uiState.value.phase == EnginePhase.PAUSED || _uiState.value.phase == EnginePhase.IDLE) {
                    dispatch(ShadowingAction.StartOrResume)
                } else {
                    dispatch(ShadowingAction.Pause)
                }
            }
            ShadowingAction.SkipNext -> {
                if (sentences.isEmpty()) return
                stopCurrentJob()
                isPausedByAudioFocus = false
                consecutiveWordFails.clear()
                consecutiveSentenceFails = 0
                pendingDrillWords = emptyList()

                val currentIdx = _uiState.value.currentSentenceIndex
                if (currentIdx >= sentences.lastIndex) {
                    _uiState.update {
                        it.copy(
                            phase = EnginePhase.PAUSED,
                            activeDrillWord = null,
                            drillWordsQueue = emptyList(),
                            currentDrillWordIndex = 0,
                            totalDrillWords = 0,
                            drillAttempt = 0,
                            activeWordStart = null,
                            activeWordEnd = null,
                            statusMessage = "Reached end of document"
                        )
                    }
                    return
                }

                val nextIndex = currentIdx + 1
                _uiState.update {
                    it.copy(
                        currentSentenceIndex = nextIndex,
                        currentSentence = sentences[nextIndex],
                        activeDrillWord = null,
                        drillWordsQueue = emptyList(),
                        currentDrillWordIndex = 0,
                        totalDrillWords = 0,
                        drillAttempt = 0,
                        lastScore = null,
                        failedWords = emptySet(),
                        passedWords = emptySet(),
                        lastCoachingTip = "",
                        activeWordStart = null,
                        activeWordEnd = null,
                        statusMessage = "Skipped to sentence ${nextIndex + 1}"
                    )
                }
                scope.launch { onProgressSaved(_uiState.value.documentId, nextIndex) }
                startLoop()
            }
            ShadowingAction.RepeatOrPrevious -> {
                if (sentences.isEmpty()) return
                val elapsed = System.currentTimeMillis() - sentenceStartedAtEpochMs
                stopCurrentJob()
                isPausedByAudioFocus = false
                pendingDrillWords = emptyList()
                val targetIndex = if (elapsed in 1..3000 && _uiState.value.currentSentenceIndex > 0) {
                    consecutiveWordFails.clear()
                    consecutiveSentenceFails = 0
                    _uiState.value.currentSentenceIndex - 1
                } else {
                    _uiState.value.currentSentenceIndex
                }
                _uiState.update {
                    it.copy(
                        currentSentenceIndex = targetIndex,
                        currentSentence = sentences[targetIndex],
                        activeDrillWord = null,
                        drillWordsQueue = emptyList(),
                        currentDrillWordIndex = 0,
                        totalDrillWords = 0,
                        drillAttempt = 0,
                        lastScore = null,
                        failedWords = emptySet(),
                        passedWords = emptySet(),
                        lastCoachingTip = "",
                        activeWordStart = null,
                        activeWordEnd = null,
                        statusMessage = "Repeating sentence ${targetIndex + 1}"
                    )
                }
                startLoop()
            }
            ShadowingAction.GpsAudioFocusLost -> {
                if (_uiState.value.phase != EnginePhase.IDLE && _uiState.value.phase != EnginePhase.PAUSED) {
                    isPausedByAudioFocus = true
                    pauseLoop("Paused for navigation audio")
                }
            }
            ShadowingAction.GpsAudioFocusRegained -> {
                if (isPausedByAudioFocus) {
                    isPausedByAudioFocus = false
                    startLoop()
                }
            }
        }
    }

    private fun pauseLoop(reason: String) {
        stopCurrentJob()
        _uiState.update {
            it.copy(
                phase = EnginePhase.PAUSED,
                activeWordStart = null,
                activeWordEnd = null,
                statusMessage = reason
            )
        }
    }

    private fun stopCurrentJob() {
        tts.stop()
        loopJob?.cancel()
        loopJob = null
    }

    private fun startLoop() {
        stopCurrentJob()
        loopJob = scope.launch {
            try {
                runShadowingLoop()
            } catch (_: CancellationException) {
                // Clean cancellation on steering-wheel button or GPS focus loss
            }
        }
    }

    private suspend fun evaluateWithSingleRetry(
        wavBytes: ByteArray,
        referenceText: String,
        speechRate: Float
    ): PronunciationResult? {
        val firstOutcome = evaluator.evaluate(wavBytes, referenceText)
        firstOutcome.getOrNull()?.let { return it }

        val firstError = firstOutcome.exceptionOrNull()
        if (firstError is com.shadowing.app.evaluation.AzureApiException) {
            val msg = firstError.message
            _uiState.update {
                it.copy(
                    phase = EnginePhase.PAUSED,
                    activeWordStart = null,
                    activeWordEnd = null,
                    statusMessage = msg
                )
            }
            tts.speak("Configuration error. Please check your API key in Settings.", speechRate)
            return null
        }

        _uiState.update {
            it.copy(
                phase = EnginePhase.FEEDBACK_RETRY,
                activeWordStart = null,
                activeWordEnd = null,
                statusMessage = "Connection lost, retrying..."
            )
        }
        tts.speak("Connection lost, retrying.", speechRate)

        val secondOutcome = evaluator.evaluate(wavBytes, referenceText)
        secondOutcome.getOrNull()?.let { return it }

        val secondError = secondOutcome.exceptionOrNull()
        val detail = secondError?.message?.take(80) ?: "No internet"
        _uiState.update {
            it.copy(
                phase = EnginePhase.PAUSED,
                activeWordStart = null,
                activeWordEnd = null,
                statusMessage = "Offline ($detail) — press Next to skip or Pause"
            )
        }
        tts.speak("Offline, press Next to skip or Pause.", speechRate)
        return null
    }

    private suspend fun CoroutineScope.runShadowingLoop() {
        while (isActive && sentences.isNotEmpty()) {
            val settings = settingsFlow.value
            val currentIdx = _uiState.value.currentSentenceIndex
            val sentence = sentences[currentIdx]

            val drillBatch = pendingDrillWords
            if (drillBatch.isNotEmpty()) {
                val keepRunning = runErrorWordsBreakdownDrill(drillBatch, settings)
                pendingDrillWords = emptyList()
                if (!keepRunning) break
                continue
            }

            // 1. Sentence Playback
            sentenceStartedAtEpochMs = System.currentTimeMillis()
            _uiState.update {
                it.copy(
                    currentSentence = sentence,
                    phase = EnginePhase.SENTENCE_PLAYBACK,
                    activeDrillWord = null,
                    drillWordsQueue = emptyList(),
                    currentDrillWordIndex = 0,
                    totalDrillWords = 0,
                    drillAttempt = 0,
                    statusMessage = "Listening to sentence..."
                )
            }
            tts.speak(sentence, settings.speechRate)
            if (!isActive) break

            // 2. Listening for user repetition
            tts.playEarcon(EarconType.LISTEN_START)
            _uiState.update {
                it.copy(
                    phase = EnginePhase.LISTENING,
                    activeWordStart = null,
                    activeWordEnd = null,
                    statusMessage = "Speak now..."
                )
            }

            val wordCount = sentence.split(Regex("\\s+")).filter { it.isNotEmpty() }.size
            val safeRate = settings.speechRate.coerceIn(0.5f, 1.5f)
            val estimatedTtsMs = ((wordCount * 450L) / safeRate).toLong()
            val isShortWordTurn = wordCount <= 2
            val trailingSilenceMs = if (isShortWordTurn) 900L else 1600L
            val maxRecordMs = if (isShortWordTurn) 5000L else maxOf(8000L, estimatedTtsMs * 2L + 3000L)
            val recording = recorder.recordUtterance(
                trailingSilenceMs = trailingSilenceMs,
                maxDurationMs = maxRecordMs
            )
            if (!isActive) break

            when (recording) {
                RecordingOutcome.NoSpeechDetected -> {
                    _uiState.update {
                        it.copy(
                            phase = EnginePhase.FEEDBACK_RETRY,
                            activeWordStart = null,
                            activeWordEnd = null,
                            statusMessage = "Didn't catch that. Replaying..."
                        )
                    }
                    tts.speak("Didn't catch that. Let's try again.", settings.speechRate)
                    continue
                }
                is RecordingOutcome.Captured -> {
                    tts.playEarcon(EarconType.CAPTURED)
                    _uiState.update {
                        it.copy(
                            phase = EnginePhase.EVALUATING,
                            activeWordStart = null,
                            activeWordEnd = null,
                            statusMessage = "Scoring pronunciation..."
                        )
                    }

                    val assessment = evaluateWithSingleRetry(
                        wavBytes = recording.wavBytes,
                        referenceText = sentence,
                        speechRate = settings.speechRate
                    )
                    if (!isActive || assessment == null) break

                    val score = assessment.accuracyScore
                    if (score >= settings.accuracyThreshold) {
                        // Passed threshold!
                        tts.playEarcon(EarconType.PASS)
                        consecutiveWordFails.clear()
                        consecutiveSentenceFails = 0

                        val canLevelUp = !settings.useDefaultSentenceLength && appliedMaxWords < 30
                        val newStreak = _uiState.value.consecutivePasses + 1

                        if (canLevelUp && newStreak >= LEVEL_UP_STREAK_TARGET) {
                            val completedWords = countCompletedWordsThrough(sentences, currentIdx)
                            val totalWordsInDoc = countCompletedWordsThrough(sentences, sentences.lastIndex)
                            val newMaxWords = (appliedMaxWords + 1).coerceAtMost(30)
                            appliedMaxWords = newMaxWords
                            appliedUseDefaultLength = false
                            sentences = com.shadowing.app.content.SentenceSegmenter.enforceMaxWords(
                                sentences = rawSentences,
                                maxWords = newMaxWords,
                                useDefaultFullSentences = false
                            )
                            onLevelUpMaxWords(newMaxWords)

                            val reachedEnd = completedWords >= totalWordsInDoc
                            val mappedIdx = if (reachedEnd || sentences.isEmpty()) {
                                sentences.lastIndex.coerceAtLeast(0)
                            } else {
                                findChunkIndexForWordOffset(sentences, completedWords)
                            }

                            _uiState.update {
                                it.copy(
                                    phase = if (reachedEnd) EnginePhase.PAUSED else EnginePhase.ADVANCING,
                                    lastScore = score,
                                    failedWords = emptySet(),
                                    passedWords = emptySet(),
                                    lastCoachingTip = "",
                                    currentSentenceIndex = mappedIdx,
                                    totalSentences = sentences.size,
                                    currentSentence = sentences.getOrElse(mappedIdx) { "" },
                                    consecutivePasses = 0,
                                    triesLeftToNextLevel = LEVEL_UP_STREAK_TARGET,
                                    currentWordsPerTurn = newMaxWords,
                                    isLevelProgressionActive = newMaxWords < 30,
                                    statusMessage = if (reachedEnd) {
                                        "Completed & Leveled Up to $newMaxWords words ($score%)!"
                                    } else {
                                        "🎉 Level Up! Now $newMaxWords words per turn ($score%)!"
                                    }
                                )
                            }
                            onProgressSaved(_uiState.value.documentId, mappedIdx)
                            if (reachedEnd) break
                        } else {
                            val updatedStreak = if (canLevelUp) newStreak else (newStreak % LEVEL_UP_STREAK_TARGET)
                            val updatedTriesLeft = LEVEL_UP_STREAK_TARGET - updatedStreak
                            val nextIdx = if (currentIdx < sentences.lastIndex) currentIdx + 1 else currentIdx
                            _uiState.update {
                                it.copy(
                                    phase = EnginePhase.ADVANCING,
                                    lastScore = score,
                                    failedWords = emptySet(),
                                    passedWords = emptySet(),
                                    lastCoachingTip = "",
                                    currentSentenceIndex = nextIdx,
                                    currentSentence = sentences[nextIdx],
                                    consecutivePasses = updatedStreak,
                                    triesLeftToNextLevel = updatedTriesLeft,
                                    currentWordsPerTurn = if (settings.useDefaultSentenceLength) 28 else appliedMaxWords,
                                    isLevelProgressionActive = canLevelUp,
                                    statusMessage = "Passed ($score%)!"
                                )
                            }
                            onProgressSaved(_uiState.value.documentId, nextIdx)
                            if (currentIdx == sentences.lastIndex) {
                                _uiState.update {
                                    it.copy(
                                        phase = EnginePhase.PAUSED,
                                        statusMessage = "Completed document ($score%)!"
                                    )
                                }
                                break
                            }
                        }
                    } else {
                        // Failed threshold: restart streak, update visual failed/passed words, and check 3-error breakdown
                        consecutiveSentenceFails++
                        val weakWords = assessment.words.filter { w ->
                            w.accuracyScore < settings.accuracyThreshold || !w.errorType.equals("None", ignoreCase = true)
                        }
                        val weakOrdered = weakWords.map { normalizeWord(it.word) }.filter { it.isNotEmpty() }.distinct()
                        val weakNormalized = weakOrdered.toSet()
                        val allNormalizedInTurn = assessment.words.map { normalizeWord(it.word) }.filter { it.isNotEmpty() }.toSet()
                        val passedNormalized = allNormalizedInTurn - weakNormalized

                        for (norm in allNormalizedInTurn) {
                            if (norm in weakNormalized) {
                                consecutiveWordFails[norm] = (consecutiveWordFails[norm] ?: 0) + 1
                            } else {
                                consecutiveWordFails[norm] = 0
                            }
                        }

                        val tip = assessment.coachingTip.trim()
                        _uiState.update {
                            it.copy(
                                lastScore = score,
                                failedWords = weakNormalized,
                                passedWords = passedNormalized,
                                lastCoachingTip = tip,
                                consecutivePasses = 0,
                                triesLeftToNextLevel = LEVEL_UP_STREAK_TARGET
                            )
                        }

                        // Collect ALL error words that hit drillFailThreshold (default 3) in sentence order
                        val repeatedErrorWords = weakOrdered.filter { norm ->
                            (consecutiveWordFails[norm] ?: 0) >= settings.drillFailThreshold
                        }
                        val breakdownWords = when {
                            repeatedErrorWords.isNotEmpty() -> repeatedErrorWords
                            consecutiveSentenceFails >= settings.drillFailThreshold && weakOrdered.isNotEmpty() -> weakOrdered
                            else -> emptyList()
                        }

                        if (breakdownWords.isNotEmpty()) {
                            // Break down the sentence and work on the error words ONLY (if sentence has >1 word or single word needs slow drill)
                            pendingDrillWords = breakdownWords
                        } else {
                            _uiState.update {
                                it.copy(
                                    phase = EnginePhase.FEEDBACK_RETRY,
                                    activeWordStart = null,
                                    activeWordEnd = null,
                                    statusMessage = "Score: $score% (Goal ${settings.accuracyThreshold}%)"
                                )
                            }
                            val baseFeedback = if (weakOrdered.isNotEmpty()) {
                                "$score percent. Watch: ${weakOrdered.take(3).joinToString(", ")}."
                            } else {
                                "$score percent. Try again."
                            }
                            val fullFeedbackSpeech = if (tip.isNotEmpty()) {
                                "$baseFeedback Tip: $tip"
                            } else {
                                baseFeedback
                            }
                            tts.speak(fullFeedbackSpeech, settings.speechRate)
                        }
                    }
                }
            }
        }
    }

    private suspend fun CoroutineScope.runErrorWordsBreakdownDrill(
        errorWords: List<String>,
        settings: ShadowingSettings
    ): Boolean {
        val introText = if (errorWords.size == 1) {
            "Let's practice: ${errorWords.first()}"
        } else {
            "Let's break down the sentence and fix: ${errorWords.joinToString(", ")}."
        }

        _uiState.update {
            it.copy(
                phase = EnginePhase.WORD_DRILL,
                activeDrillWord = errorWords.first(),
                drillWordsQueue = errorWords,
                currentDrillWordIndex = 0,
                totalDrillWords = errorWords.size,
                drillAttempt = 1,
                activeWordStart = null,
                activeWordEnd = null,
                statusMessage = "Error Breakdown (1/${errorWords.size}): ${errorWords.first()}"
            )
        }
        tts.speak(introText, settings.speechRate)

        for ((wordIndex, targetWord) in errorWords.withIndex()) {
            var attempt = 1
            while (isActive && attempt <= settings.maxDrillAttempts) {
                _uiState.update {
                    it.copy(
                        phase = EnginePhase.WORD_DRILL,
                        activeDrillWord = targetWord,
                        drillWordsQueue = errorWords,
                        currentDrillWordIndex = wordIndex,
                        totalDrillWords = errorWords.size,
                        drillAttempt = attempt,
                        activeWordStart = null,
                        activeWordEnd = null,
                        statusMessage = "Error ${wordIndex + 1}/${errorWords.size} (Try $attempt): \"$targetWord\""
                    )
                }
                tts.speak(targetWord, settings.drillSpeechRate)
                if (!isActive) return false

                tts.playEarcon(EarconType.LISTEN_START)
                val rec = recorder.recordUtterance(
                    trailingSilenceMs = 900L,
                    maxDurationMs = 4500L
                )
                if (!isActive) return false

                if (rec is RecordingOutcome.Captured) {
                    tts.playEarcon(EarconType.CAPTURED)
                    val eval = evaluateWithSingleRetry(rec.wavBytes, targetWord, settings.speechRate)
                        ?: return false
                    val wordScore = eval.accuracyScore
                    val tip = eval.coachingTip.trim()

                    if (wordScore >= settings.accuracyThreshold) {
                        tts.playEarcon(EarconType.PASS)
                        consecutiveWordFails[normalizeWord(targetWord)] = 0
                        _uiState.update {
                            it.copy(
                                lastScore = wordScore,
                                lastCoachingTip = "",
                                statusMessage = "Fixed \"$targetWord\" ($wordScore%)!"
                            )
                        }
                        break
                    } else {
                        _uiState.update {
                            it.copy(
                                lastScore = wordScore,
                                lastCoachingTip = tip,
                                statusMessage = "\"$targetWord\": $wordScore% — try again slowly"
                            )
                        }
                        if (tip.isNotEmpty() && attempt < settings.maxDrillAttempts) {
                            tts.speak(tip, settings.speechRate)
                        }
                    }
                }
                attempt++
            }
            consecutiveWordFails[normalizeWord(targetWord)] = 0
        }

        consecutiveSentenceFails = 0
        _uiState.update {
            it.copy(
                activeDrillWord = null,
                drillWordsQueue = emptyList(),
                currentDrillWordIndex = 0,
                totalDrillWords = 0,
                drillAttempt = 0,
                lastCoachingTip = "",
                statusMessage = "Errors fixed! Returning to original sentence."
            )
        }
        tts.speak("Good, back to the full sentence.", settings.speechRate)
        return true
    }

    companion object {
        fun normalizeWord(raw: String): String =
            raw.trim { !it.isLetterOrDigit() }.lowercase()

        private fun wordCountOf(chunk: String): Int =
            chunk.trim().split(Regex("\\s+")).count { token -> token.any { it.isLetterOrDigit() } }

        private fun countCompletedWordsThrough(chunks: List<String>, inclusiveEndIndex: Int): Int {
            if (chunks.isEmpty() || inclusiveEndIndex < 0) return 0
            val bound = inclusiveEndIndex.coerceAtMost(chunks.lastIndex)
            var sum = 0
            for (i in 0..bound) {
                sum += wordCountOf(chunks[i])
            }
            return sum
        }

        private fun findChunkIndexForWordOffset(chunks: List<String>, targetWordOffset: Int): Int {
            if (chunks.isEmpty()) return 0
            var cumulative = 0
            for (i in chunks.indices) {
                val count = wordCountOf(chunks[i])
                if (cumulative + count > targetWordOffset) {
                    return i
                }
                cumulative += count
            }
            return chunks.lastIndex
        }
    }
}
