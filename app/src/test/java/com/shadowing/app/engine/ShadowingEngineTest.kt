package com.shadowing.app.engine

import com.shadowing.app.domain.model.EnginePhase
import com.shadowing.app.domain.model.MicRecorder
import com.shadowing.app.domain.model.PronunciationResult
import com.shadowing.app.domain.model.RecordingOutcome
import com.shadowing.app.domain.model.ShadowingAction
import com.shadowing.app.domain.model.ShadowingSettings
import com.shadowing.app.domain.model.WordAssessment
import com.shadowing.app.evaluation.PronunciationEvaluator
import com.shadowing.app.tts.EarconType
import com.shadowing.app.tts.HighlightRange
import com.shadowing.app.tts.SpeechSynthesizer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ShadowingEngineTest {

    private class FakeTts : SpeechSynthesizer {
        override val activeWordRange = MutableStateFlow<HighlightRange?>(null)
        val spokenLog = mutableListOf<Pair<String, Float>>()
        val earcons = mutableListOf<EarconType>()
        var pauseGate: CompletableDeferred<Unit>? = null

        override suspend fun speak(text: String, rate: Float) {
            spokenLog.add(text to rate)
            pauseGate?.await()
        }

        override suspend fun playEarcon(type: EarconType) {
            earcons.add(type)
        }

        override fun stop() {
            activeWordRange.value = null
        }
    }

    private class FakeRecorder : MicRecorder {
        val queuedOutcomes = ArrayDeque<RecordingOutcome>()
        var blockGate: CompletableDeferred<RecordingOutcome>? = null
        var recordCallCount = 0

        override suspend fun recordUtterance(
            trailingSilenceMs: Long,
            maxDurationMs: Long
        ): RecordingOutcome {
            recordCallCount++
            blockGate?.let { return it.await() }
            return if (queuedOutcomes.isNotEmpty()) {
                queuedOutcomes.removeFirst()
            } else {
                RecordingOutcome.Captured(ByteArray(32), 1000L)
            }
        }
    }

    private class FakeEvaluator : PronunciationEvaluator {
        val queuedResults = ArrayDeque<Result<PronunciationResult>>()
        val evaluatedReferences = mutableListOf<String>()

        override suspend fun evaluate(
            wavBytes: ByteArray,
            referenceText: String
        ): Result<PronunciationResult> {
            evaluatedReferences.add(referenceText)
            return if (queuedResults.isNotEmpty()) {
                queuedResults.removeFirst()
            } else {
                Result.success(
                    PronunciationResult(
                        recognizedText = referenceText,
                        accuracyScore = 90,
                        fluencyScore = 90,
                        completenessScore = 100,
                        words = emptyList()
                    )
                )
            }
        }
    }

    @Test
    fun test_belowThresholdScore_announcesFeedbackAndDoesNotAdvanceSentence() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val tts = FakeTts()
        val recorder = FakeRecorder()
        val evaluator = FakeEvaluator()
        val settings = MutableStateFlow(ShadowingSettings(accuracyThreshold = 80))

        // First attempt fails (70%), second attempt blocks in recorder so we can inspect state
        evaluator.queuedResults.add(
            Result.success(
                PronunciationResult(
                    recognizedText = "Hello world.",
                    accuracyScore = 70,
                    fluencyScore = 75,
                    completenessScore = 100,
                    words = listOf(
                        WordAssessment("Hello", 90, "None"),
                        WordAssessment("world", 50, "Mispronunciation")
                    )
                )
            )
        )
        val secondAttemptGate = CompletableDeferred<RecordingOutcome>()
        recorder.queuedOutcomes.add(RecordingOutcome.Captured(ByteArray(16), 800L))

        var callIdx = 0
        val gatedRecorder = object : MicRecorder {
            override suspend fun recordUtterance(trailingSilenceMs: Long, maxDurationMs: Long): RecordingOutcome {
                callIdx++
                return if (callIdx == 1) RecordingOutcome.Captured(ByteArray(16), 800L)
                else secondAttemptGate.await()
            }
        }

        val engine = ShadowingEngine(scope, tts, gatedRecorder, evaluator, settings)
        engine.loadSession(1L, "Test Doc", listOf("Hello world.", "Second sentence."))
        engine.dispatch(ShadowingAction.StartOrResume)
        advanceUntilIdle()

        assertEquals(0, engine.uiState.value.currentSentenceIndex)
        assertEquals(70, engine.uiState.value.lastScore)
        assertTrue(engine.uiState.value.failedWords.contains("world"))
        assertTrue(tts.spokenLog.any { it.first.contains("70") && it.first.contains("world") })
        engine.dispatch(ShadowingAction.Pause)
    }

    @Test
    fun test_aboveThresholdScore_advancesToNextSentence() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val tts = FakeTts()
        val evaluator = FakeEvaluator()
        val settings = MutableStateFlow(ShadowingSettings(accuracyThreshold = 80))

        evaluator.queuedResults.add(
            Result.success(
                PronunciationResult(
                    recognizedText = "First sentence.",
                    accuracyScore = 85,
                    fluencyScore = 88,
                    completenessScore = 100,
                    words = listOf(
                        WordAssessment("First", 85, "None"),
                        WordAssessment("sentence", 85, "None")
                    )
                )
            )
        )

        val secondSentenceGate = CompletableDeferred<RecordingOutcome>()
        var callIdx = 0
        val recorder = object : MicRecorder {
            override suspend fun recordUtterance(trailingSilenceMs: Long, maxDurationMs: Long): RecordingOutcome {
                callIdx++
                return if (callIdx == 1) RecordingOutcome.Captured(ByteArray(16), 800L)
                else secondSentenceGate.await()
            }
        }

        val engine = ShadowingEngine(scope, tts, recorder, evaluator, settings)
        engine.loadSession(1L, "Test Doc", listOf("First sentence.", "Second sentence."))
        engine.dispatch(ShadowingAction.StartOrResume)
        advanceUntilIdle()

        assertEquals(1, engine.uiState.value.currentSentenceIndex)
        assertEquals("Second sentence.", engine.uiState.value.currentSentence)
        engine.dispatch(ShadowingAction.Pause)
    }

    @Test
    fun test_punctuationAttachedWord_matchesAzureWordAndTriggersDrillAfterTwoFails() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val tts = FakeTts()
        val evaluator = FakeEvaluator()
        val settings = MutableStateFlow(
            ShadowingSettings(
                accuracyThreshold = 80,
                drillFailThreshold = 2,
                drillSpeechRate = 0.65f
            )
        )

        val failResult = Result.success(
            PronunciationResult(
                recognizedText = "He studied thoroughly.",
                accuracyScore = 65,
                fluencyScore = 70,
                completenessScore = 100,
                words = listOf(
                    WordAssessment("He", 95, "None"),
                    WordAssessment("studied", 90, "None"),
                    // Note Azure returns normalized "thoroughly" without trailing period
                    WordAssessment("thoroughly", 45, "Mispronunciation")
                )
            )
        )
        val drillPassResult = Result.success(
            PronunciationResult(
                recognizedText = "thoroughly",
                accuracyScore = 88,
                fluencyScore = 90,
                completenessScore = 100,
                words = listOf(WordAssessment("thoroughly", 88, "None"))
            )
        )
        evaluator.queuedResults.add(failResult) // Attempt 1 fails on thoroughly
        evaluator.queuedResults.add(failResult) // Attempt 2 fails on thoroughly -> triggers Word Drill!
        evaluator.queuedResults.add(drillPassResult) // Word Drill passes!

        val fourthAttemptGate = CompletableDeferred<RecordingOutcome>()
        var callIdx = 0
        val recorder = object : MicRecorder {
            override suspend fun recordUtterance(trailingSilenceMs: Long, maxDurationMs: Long): RecordingOutcome {
                callIdx++
                return if (callIdx <= 3) RecordingOutcome.Captured(ByteArray(16), 800L)
                else fourthAttemptGate.await()
            }
        }

        val engine = ShadowingEngine(scope, tts, recorder, evaluator, settings)
        engine.loadSession(1L, "Test Doc", listOf("He studied thoroughly.", "Next sentence."))
        engine.dispatch(ShadowingAction.StartOrResume)
        advanceUntilIdle()

        // Verify the micro-drill spoke "thoroughly" at 0.65f rate and evaluated single word "thoroughly"
        assertTrue(tts.spokenLog.any { it.first == "thoroughly" && it.second == 0.65f })
        assertTrue(evaluator.evaluatedReferences.contains("thoroughly"))
        // And after passing the drill, it returned to the full sentence at index 0
        assertEquals(0, engine.uiState.value.currentSentenceIndex)
        engine.dispatch(ShadowingAction.Pause)
    }

    @Test
    fun test_steeringWheelSkipNext_unconditionallyAdvancesEvenDuringWordDrill() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val tts = FakeTts()
        val evaluator = FakeEvaluator()
        val settings = MutableStateFlow(ShadowingSettings(accuracyThreshold = 80, drillFailThreshold = 2))

        val failResult = Result.success(
            PronunciationResult(
                recognizedText = "Hard word.",
                accuracyScore = 50,
                fluencyScore = 60,
                completenessScore = 100,
                words = listOf(WordAssessment("Hard", 40, "Mispronunciation"))
            )
        )
        evaluator.queuedResults.add(failResult)
        evaluator.queuedResults.add(failResult)

        val drillGate = CompletableDeferred<RecordingOutcome>()
        val secondSentenceGate = CompletableDeferred<RecordingOutcome>()
        var callIdx = 0
        val recorder = object : MicRecorder {
            override suspend fun recordUtterance(trailingSilenceMs: Long, maxDurationMs: Long): RecordingOutcome {
                callIdx++
                return when (callIdx) {
                    1, 2 -> RecordingOutcome.Captured(ByteArray(16), 500L)
                    3 -> drillGate.await() // Pause inside Word Drill listening
                    else -> secondSentenceGate.await()
                }
            }
        }

        val engine = ShadowingEngine(scope, tts, recorder, evaluator, settings)
        engine.loadSession(1L, "Test Doc", listOf("Hard word.", "Easy second sentence."))
        engine.dispatch(ShadowingAction.StartOrResume)
        advanceUntilIdle()

        assertEquals(EnginePhase.WORD_DRILL, engine.uiState.value.phase)

        // Driver presses Steering-Wheel NEXT (>>|)
        engine.dispatch(ShadowingAction.SkipNext)
        advanceUntilIdle()

        assertEquals(1, engine.uiState.value.currentSentenceIndex)
        assertEquals("Easy second sentence.", engine.uiState.value.currentSentence)
        engine.dispatch(ShadowingAction.Pause)
    }

    @Test
    fun test_gpsAudioFocusLossDuringListening_abortsRecordingAndReplaysOnFocusGain() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val tts = FakeTts()
        val evaluator = FakeEvaluator()
        val settings = MutableStateFlow(ShadowingSettings(accuracyThreshold = 80))

        val micGate = CompletableDeferred<RecordingOutcome>()
        val recorder = FakeRecorder().apply { blockGate = micGate }

        val engine = ShadowingEngine(scope, tts, recorder, evaluator, settings)
        engine.loadSession(1L, "Test Doc", listOf("Navigate safely today."))
        engine.dispatch(ShadowingAction.StartOrResume)
        advanceUntilIdle()

        assertEquals(EnginePhase.LISTENING, engine.uiState.value.phase)
        assertEquals(1, tts.spokenLog.count { it.first == "Navigate safely today." })

        // Google Maps speaks a turn prompt -> AUDIOFOCUS_LOSS_TRANSIENT
        engine.dispatch(ShadowingAction.GpsAudioFocusLost)
        advanceUntilIdle()

        assertEquals(EnginePhase.PAUSED, engine.uiState.value.phase)
        assertEquals(0, evaluator.evaluatedReferences.size) // Never sent GPS audio to Azure!

        // Google Maps finishes -> AUDIOFOCUS_GAIN
        engine.dispatch(ShadowingAction.GpsAudioFocusRegained)
        advanceUntilIdle()

        assertEquals(EnginePhase.LISTENING, engine.uiState.value.phase)
        assertEquals(2, tts.spokenLog.count { it.first == "Navigate safely today." })
        engine.dispatch(ShadowingAction.Pause)
    }

    @Test
    fun test_sentenceContainingSameWordTwice_doesNotTriggerDrillOnSingleFailedAttempt() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val tts = FakeTts()
        val evaluator = FakeEvaluator()
        val settings = MutableStateFlow(ShadowingSettings(accuracyThreshold = 80, drillFailThreshold = 2))

        // Single attempt where "practice" appears twice in the same sentence and both occurrences fail
        evaluator.queuedResults.add(
            Result.success(
                PronunciationResult(
                    recognizedText = "Practice makes practice better.",
                    accuracyScore = 58,
                    fluencyScore = 65,
                    completenessScore = 100,
                    words = listOf(
                        WordAssessment("Practice", 45, "Mispronunciation"),
                        WordAssessment("makes", 92, "None"),
                        WordAssessment("practice", 50, "Mispronunciation"),
                        WordAssessment("better", 90, "None")
                    )
                )
            )
        )

        val secondAttemptGate = CompletableDeferred<RecordingOutcome>()
        var callIdx = 0
        val recorder = object : MicRecorder {
            override suspend fun recordUtterance(trailingSilenceMs: Long, maxDurationMs: Long): RecordingOutcome {
                callIdx++
                return if (callIdx == 1) RecordingOutcome.Captured(ByteArray(16), 800L)
                else secondAttemptGate.await()
            }
        }

        val engine = ShadowingEngine(scope, tts, recorder, evaluator, settings)
        engine.loadSession(1L, "Test Doc", listOf("Practice makes practice better."))
        engine.dispatch(ShadowingAction.StartOrResume)
        advanceUntilIdle()

        // Must NOT be in WORD_DRILL after only 1 sentence attempt!
        assertEquals(EnginePhase.LISTENING, engine.uiState.value.phase)
        assertEquals(null, engine.uiState.value.activeDrillWord)
        engine.dispatch(ShadowingAction.Pause)
    }

    @Test
    fun test_fallbackWordRangeTracking_emitsSequentialWordRangesWhenTtsEngineOmitsOnRangeStart() = runTest {
        val sentence = "Shadowing builds fluency."
        val ranges = com.shadowing.app.tts.WordRangeTracker.extractWordRanges(sentence)
        val delayPerWordMs = com.shadowing.app.tts.WordRangeTracker.estimateWordDurationMs(
            wordCount = ranges.size,
            speechRate = 1.0f
        )
        assertEquals(3, ranges.size)
        assertTrue(delayPerWordMs in 150L..600L)
    }

    @Test
    fun test_azureResultWithEmptyWordsOrOmittedSentenceWords_doesNotCrashOrLeaveStaleCounters() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val tts = FakeTts()
        val evaluator = FakeEvaluator()
        val settings = MutableStateFlow(ShadowingSettings(accuracyThreshold = 80, drillFailThreshold = 2))

        // Attempt 1: "world" fails once (consecutiveWordFails["world"] = 1)
        evaluator.queuedResults.add(
            Result.success(
                PronunciationResult(
                    recognizedText = "Hello world today.",
                    accuracyScore = 60,
                    fluencyScore = 70,
                    completenessScore = 100,
                    words = listOf(
                        WordAssessment("Hello", 90, "None"),
                        WordAssessment("world", 40, "Mispronunciation"),
                        WordAssessment("today", 90, "None")
                    )
                )
            )
        )
        // Attempt 2: Azure returns empty Words list (e.g. unintelligible audio) -> must not crash or leave corrupt state
        evaluator.queuedResults.add(
            Result.success(
                PronunciationResult(
                    recognizedText = "",
                    accuracyScore = 20,
                    fluencyScore = 20,
                    completenessScore = 0,
                    words = emptyList()
                )
            )
        )

        val thirdAttemptGate = CompletableDeferred<RecordingOutcome>()
        var callIdx = 0
        val recorder = object : MicRecorder {
            override suspend fun recordUtterance(trailingSilenceMs: Long, maxDurationMs: Long): RecordingOutcome {
                callIdx++
                return if (callIdx <= 2) RecordingOutcome.Captured(ByteArray(16), 800L)
                else thirdAttemptGate.await()
            }
        }

        val engine = ShadowingEngine(scope, tts, recorder, evaluator, settings)
        engine.loadSession(1L, "Test Doc", listOf("Hello world today."))
        engine.dispatch(ShadowingAction.StartOrResume)
        advanceUntilIdle()

        assertEquals(20, engine.uiState.value.lastScore)
        assertEquals(EnginePhase.LISTENING, engine.uiState.value.phase)
        engine.dispatch(ShadowingAction.Pause)
    }

    @Test
    fun test_wordRangeDuringFeedbackRetry_doesNotHighlightDisplayedSentence() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val tts = FakeTts()
        val evaluator = FakeEvaluator()
        val settings = MutableStateFlow(ShadowingSettings(accuracyThreshold = 80))

        // First attempt fails -> enters FEEDBACK_RETRY and speaks feedback
        evaluator.queuedResults.add(
            Result.success(
                PronunciationResult(
                    recognizedText = "Short text.",
                    accuracyScore = 60,
                    fluencyScore = 60,
                    completenessScore = 100,
                    words = listOf(WordAssessment("Short", 50, "Mispronunciation"))
                )
            )
        )

        val feedbackPauseGate = CompletableDeferred<Unit>()
        var speakCallCount = 0
        val rangeEmittingTts = object : SpeechSynthesizer {
            override val activeWordRange = MutableStateFlow<HighlightRange?>(null)
            override suspend fun speak(text: String, rate: Float) {
                speakCallCount++
                activeWordRange.value = HighlightRange(0, 5)
                if (speakCallCount == 2) {
                    // Pause while speaking feedback ("60 percent. Watch: short.")
                    feedbackPauseGate.await()
                }
            }
            override suspend fun playEarcon(type: EarconType) = Unit
            override fun stop() { activeWordRange.value = null }
        }

        val recorder = FakeRecorder()
        val engine = ShadowingEngine(scope, rangeEmittingTts, recorder, evaluator, settings)
        engine.loadSession(1L, "Test Doc", listOf("Short text."))
        engine.dispatch(ShadowingAction.StartOrResume)
        advanceUntilIdle()

        assertEquals(EnginePhase.FEEDBACK_RETRY, engine.uiState.value.phase)
        // Must be null during FEEDBACK_RETRY so feedback words don't bold the displayed sentence!
        assertEquals(null, engine.uiState.value.activeWordStart)
        assertEquals(null, engine.uiState.value.activeWordEnd)
        engine.dispatch(ShadowingAction.Pause)
    }

    @Test
    fun test_networkFailure_retriesCapturedWavOnceThenPausesWithOfflineMessage() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val tts = FakeTts()
        val recorder = FakeRecorder()
        val evaluator = FakeEvaluator()
        val settings = MutableStateFlow(ShadowingSettings(accuracyThreshold = 80))

        // Both initial evaluation and the 1 automatic retry fail with network error
        evaluator.queuedResults.add(Result.failure(java.io.IOException("Tunnel offline 1")))
        evaluator.queuedResults.add(Result.failure(java.io.IOException("Tunnel offline 2")))

        val engine = ShadowingEngine(scope, tts, recorder, evaluator, settings)
        engine.loadSession(1L, "Test Doc", listOf("Test offline retry."))
        engine.dispatch(ShadowingAction.StartOrResume)
        advanceUntilIdle()

        // Must have recorded only ONCE, evaluated TWICE (initial + 1 retry), spoken offline message, and entered PAUSED
        assertEquals(1, recorder.recordCallCount)
        assertEquals(2, evaluator.evaluatedReferences.size)
        assertTrue(tts.spokenLog.any { it.first.contains("Connection lost, retrying", ignoreCase = true) })
        assertTrue(tts.spokenLog.any { it.first.contains("Offline, press Next to skip or Pause", ignoreCase = true) })
        assertEquals(EnginePhase.PAUSED, engine.uiState.value.phase)
    }

    @Test
    fun test_oneWordPerTimeSetting_usesSingleWordTrailingSilenceAndAdvancesWordByWord() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val tts = FakeTts()
        val evaluator = FakeEvaluator()
        val settings = MutableStateFlow(
            ShadowingSettings(
                accuracyThreshold = 80,
                useDefaultSentenceLength = false,
                maxWordsPerSentence = 1
            )
        )

        val observedTrailingSilences = mutableListOf<Long>()
        val secondWordGate = CompletableDeferred<RecordingOutcome>()
        var callIdx = 0
        val recorder = object : MicRecorder {
            override suspend fun recordUtterance(trailingSilenceMs: Long, maxDurationMs: Long): RecordingOutcome {
                callIdx++
                observedTrailingSilences.add(trailingSilenceMs)
                return if (callIdx == 1) RecordingOutcome.Captured(ByteArray(16), 300L)
                else secondWordGate.await()
            }
        }

        val engine = ShadowingEngine(scope, tts, recorder, evaluator, settings)
        engine.loadSession(1L, "Test Doc", listOf("Practice clear speech."))

        assertEquals(3, engine.uiState.value.totalSentences)
        assertEquals("Practice", engine.uiState.value.currentSentence)

        engine.dispatch(ShadowingAction.StartOrResume)
        advanceUntilIdle()

        // First word passed -> advanced to second word "clear", and used <= 950ms trailing silence for single-word capture
        assertEquals(1, engine.uiState.value.currentSentenceIndex)
        assertEquals("clear", engine.uiState.value.currentSentence)
        assertTrue("Expected short single-word trailing silence <= 950ms, got $observedTrailingSilences", observedTrailingSilences.first() <= 950L)
        engine.dispatch(ShadowingAction.Pause)
    }

    @Test
    fun test_httpAuthOrBadRequestError_surfacesExactAzureErrorWithoutMisleadingOfflineMessage() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val tts = FakeTts()
        val recorder = FakeRecorder()
        val evaluator = FakeEvaluator()
        val settings = MutableStateFlow(ShadowingSettings(accuracyThreshold = 80, useMockEvaluator = false))

        evaluator.queuedResults.add(
            Result.failure(
                com.shadowing.app.evaluation.AzureApiException(
                    statusCode = 401,
                    message = "Azure HTTP 401 (eastus): Check API Key and Region in Settings"
                )
            )
        )

        val engine = ShadowingEngine(scope, tts, recorder, evaluator, settings)
        engine.loadSession(1L, "Test Doc", listOf("Hello world."))
        engine.dispatch(ShadowingAction.StartOrResume)
        advanceUntilIdle()

        // Should NOT retry a 401 auth/region error or claim the phone is "Offline"
        assertEquals(1, evaluator.evaluatedReferences.size)
        assertEquals(EnginePhase.PAUSED, engine.uiState.value.phase)
        assertTrue(engine.uiState.value.statusMessage.contains("401"))
    }

    @Test
    fun test_tenConsecutivePasses_increasesWordsPerTurnByOneAndPreservesWordPosition() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val tts = FakeTts()
        val evaluator = FakeEvaluator()
        val settings = MutableStateFlow(
            ShadowingSettings(
                accuracyThreshold = 80,
                useDefaultSentenceLength = false,
                maxWordsPerSentence = 1
            )
        )

        var leveledUpTo: Int? = null
        val pauseAfter10Gate = CompletableDeferred<RecordingOutcome>()
        var callCount = 0
        val recorder = object : MicRecorder {
            override suspend fun recordUtterance(trailingSilenceMs: Long, maxDurationMs: Long): RecordingOutcome {
                callCount++
                return if (callCount <= 10) {
                    RecordingOutcome.Captured(ByteArray(16), 300L)
                } else {
                    pauseAfter10Gate.await()
                }
            }
        }

        val engine = ShadowingEngine(
            scope = scope,
            tts = tts,
            recorder = recorder,
            evaluator = evaluator,
            settingsFlow = settings,
            onLevelUpMaxWords = { newMax ->
                leveledUpTo = newMax
                settings.value = settings.value.copy(maxWordsPerSentence = newMax)
            }
        )

        val rawDoc = listOf("w1 w2 w3 w4 w5 w6 w7 w8 w9 w10 w11 w12 w13 w14.")
        engine.loadSession(1L, "Progression Doc", rawDoc)

        assertEquals(1, engine.uiState.value.currentWordsPerTurn)
        assertEquals(0, engine.uiState.value.consecutivePasses)
        assertEquals(10, engine.uiState.value.triesLeftToNextLevel)

        engine.dispatch(ShadowingAction.StartOrResume)
        advanceUntilIdle()

        // After 10 consecutive passes: leveled up from 1 word -> 2 words, counter reset to 10 tries left,
        // and current prompt starts seamlessly at "w11 w12"!
        assertEquals(2, leveledUpTo)
        assertEquals(2, engine.uiState.value.currentWordsPerTurn)
        assertEquals(0, engine.uiState.value.consecutivePasses)
        assertEquals(10, engine.uiState.value.triesLeftToNextLevel)
        assertEquals("w11 w12", engine.uiState.value.currentSentence)
        engine.dispatch(ShadowingAction.Pause)
    }

    @Test
    fun test_failedAttempt_restartsConsecutiveStreakBackToTenTriesLeft() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val tts = FakeTts()
        val evaluator = FakeEvaluator()
        val settings = MutableStateFlow(
            ShadowingSettings(
                accuracyThreshold = 80,
                useDefaultSentenceLength = false,
                maxWordsPerSentence = 1
            )
        )

        // 3 passes (88%), then 1 fail (50%)
        repeat(3) {
            evaluator.queuedResults.add(
                Result.success(
                    PronunciationResult("ok", 88, 90, 100, listOf(WordAssessment("ok", 88, "None")))
                )
            )
        }
        evaluator.queuedResults.add(
            Result.success(
                PronunciationResult("bad", 50, 60, 100, listOf(WordAssessment("w4", 50, "Mispronunciation")))
            )
        )

        val fifthAttemptGate = CompletableDeferred<RecordingOutcome>()
        var callCount = 0
        val recorder = object : MicRecorder {
            override suspend fun recordUtterance(trailingSilenceMs: Long, maxDurationMs: Long): RecordingOutcome {
                callCount++
                return if (callCount <= 4) {
                    RecordingOutcome.Captured(ByteArray(16), 300L)
                } else {
                    fifthAttemptGate.await()
                }
            }
        }

        val engine = ShadowingEngine(scope, tts, recorder, evaluator, settings)
        engine.loadSession(1L, "Streak Reset Doc", listOf("w1 w2 w3 w4 w5."))
        engine.dispatch(ShadowingAction.StartOrResume)
        advanceUntilIdle()

        // Streak must have restarted to 0 passes / 10 tries left after the failed 4th attempt
        assertEquals(0, engine.uiState.value.consecutivePasses)
        assertEquals(10, engine.uiState.value.triesLeftToNextLevel)
        assertEquals(1, engine.uiState.value.currentWordsPerTurn)
        engine.dispatch(ShadowingAction.Pause)
    }

    @Test
    fun test_threeRepeatedErrors_speaksCoachingTipDrillsAllErrorWordsOnlyThenReturnsToOriginalSentence() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val tts = FakeTts()
        val evaluator = FakeEvaluator()
        // Default settings: drillFailThreshold = 3
        val settings = MutableStateFlow(ShadowingSettings(accuracyThreshold = 80))

        val sentenceText = "The phenomenon was thoroughly studied."
        val failWithTwoErrorsAndTip = Result.success(
            PronunciationResult(
                recognizedText = "The fenomena was doroly studied.",
                accuracyScore = 62,
                fluencyScore = 72,
                completenessScore = 100,
                coachingTip = "Put your tongue gently between your teeth for thoroughly.",
                words = listOf(
                    WordAssessment("The", 95, "None"),
                    WordAssessment("phenomenon", 50, "Mispronunciation"),
                    WordAssessment("was", 95, "None"),
                    WordAssessment("thoroughly", 45, "Mispronunciation"),
                    WordAssessment("studied", 92, "None")
                )
            )
        )

        // 3 consecutive failures on the sentence -> triggers breakdown of BOTH error words ("phenomenon" and "thoroughly")
        evaluator.queuedResults.add(failWithTwoErrorsAndTip)
        evaluator.queuedResults.add(failWithTwoErrorsAndTip)
        evaluator.queuedResults.add(failWithTwoErrorsAndTip)

        // Next 2 evaluations are inside the error-breakdown drill: first "phenomenon" passes, then "thoroughly" passes
        evaluator.queuedResults.add(
            Result.success(
                PronunciationResult("phenomenon", 88, 90, 100, listOf(WordAssessment("phenomenon", 88, "None")))
            )
        )
        evaluator.queuedResults.add(
            Result.success(
                PronunciationResult("thoroughly", 91, 90, 100, listOf(WordAssessment("thoroughly", 91, "None")))
            )
        )

        val returnToOriginalGate = CompletableDeferred<RecordingOutcome>()
        var callCount = 0
        val recorder = object : MicRecorder {
            override suspend fun recordUtterance(trailingSilenceMs: Long, maxDurationMs: Long): RecordingOutcome {
                callCount++
                // 3 sentence tries + 2 error-word drill tries = 5 captures, then block when back on original sentence
                return if (callCount <= 5) {
                    RecordingOutcome.Captured(ByteArray(16), 500L)
                } else {
                    returnToOriginalGate.await()
                }
            }
        }

        val engine = ShadowingEngine(scope, tts, recorder, evaluator, settings)
        engine.loadSession(1L, "Breakdown Doc", listOf(sentenceText, "Second sentence."))
        engine.dispatch(ShadowingAction.StartOrResume)
        advanceUntilIdle()

        // 1. Spoke the simple English coaching tip during retries
        assertTrue(
            "Expected TTS to speak coachingTip",
            tts.spokenLog.any { it.first.contains("Put your tongue gently between your teeth", ignoreCase = true) }
        )
        // 2. Broke down the sentence after 3 failures and drilled BOTH error words ("phenomenon" AND "thoroughly") only
        assertEquals(
            listOf(
                sentenceText,
                sentenceText,
                sentenceText,
                "phenomenon",
                "thoroughly"
            ),
            evaluator.evaluatedReferences
        )
        // 3. Once both error words were corrected, returned to the original sentence at index 0!
        assertEquals(0, engine.uiState.value.currentSentenceIndex)
        assertEquals(sentenceText, engine.uiState.value.currentSentence)
        assertEquals(null, engine.uiState.value.activeDrillWord)
        assertEquals(EnginePhase.LISTENING, engine.uiState.value.phase)
        engine.dispatch(ShadowingAction.Pause)
    }
}
