package com.shadowing.app.evaluation

import com.shadowing.app.audio.WavEncoder
import com.shadowing.app.domain.model.PhonemeAssessment
import com.shadowing.app.domain.model.PronunciationResult
import com.shadowing.app.domain.model.ScoringProvider
import com.shadowing.app.domain.model.ShadowingSettings
import com.shadowing.app.domain.model.WordAssessment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.Base64
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt

class AzureApiException(
    val statusCode: Int,
    override val message: String
) : Exception(message)

interface PronunciationEvaluator {
    suspend fun evaluate(wavBytes: ByteArray, referenceText: String): Result<PronunciationResult>
}

object AzurePronunciationProtocol {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = true
    }

    @Serializable
    private data class AssessmentConfigHeader(
        @SerialName("ReferenceText") val referenceText: String,
        @SerialName("GradingSystem") val gradingSystem: String = "HundredMark",
        @SerialName("Granularity") val granularity: String = "Phoneme",
        @SerialName("Dimension") val dimension: String = "Comprehensive",
        @SerialName("EnableMiscue") val enableMiscue: String = "True"
    )

    @Serializable
    private data class AzureSpeechResponse(
        @SerialName("RecognitionStatus") val recognitionStatus: String = "",
        @SerialName("DisplayText") val displayText: String = "",
        @SerialName("NBest") val nBest: List<AzureNBestEntry> = emptyList()
    )

    @Serializable
    private data class AzureNBestEntry(
        @SerialName("Display") val display: String = "",
        @SerialName("AccuracyScore") val accuracyScore: Double? = null,
        @SerialName("FluencyScore") val fluencyScore: Double? = null,
        @SerialName("CompletenessScore") val completenessScore: Double? = null,
        @SerialName("PronScore") val pronScore: Double? = null,
        @SerialName("PronunciationAssessment") val pronunciationAssessment: AzureScoreSummary? = null,
        @SerialName("Words") val words: List<AzureWordEntry> = emptyList()
    )

    @Serializable
    private data class AzureScoreSummary(
        @SerialName("AccuracyScore") val accuracyScore: Double = 0.0,
        @SerialName("FluencyScore") val fluencyScore: Double = 0.0,
        @SerialName("CompletenessScore") val completenessScore: Double = 0.0,
        @SerialName("PronScore") val pronScore: Double = 0.0
    )

    @Serializable
    private data class AzureWordEntry(
        @SerialName("Word") val word: String = "",
        @SerialName("AccuracyScore") val accuracyScore: Double? = null,
        @SerialName("ErrorType") val errorType: String? = null,
        @SerialName("PronunciationAssessment") val pronunciationAssessment: AzureWordScore? = null,
        @SerialName("Phonemes") val phonemes: List<AzurePhonemeEntry> = emptyList()
    )

    @Serializable
    private data class AzureWordScore(
        @SerialName("AccuracyScore") val accuracyScore: Double = 0.0,
        @SerialName("ErrorType") val errorType: String = "None"
    )

    @Serializable
    private data class AzurePhonemeEntry(
        @SerialName("Phoneme") val phoneme: String = "",
        @SerialName("AccuracyScore") val accuracyScore: Double? = null,
        @SerialName("PronunciationAssessment") val pronunciationAssessment: AzurePhonemeScore? = null
    )

    @Serializable
    private data class AzurePhonemeScore(
        @SerialName("AccuracyScore") val accuracyScore: Double = 0.0
    )

    fun buildHeaderBase64(referenceText: String): String {
        val payload = json.encodeToString(AssessmentConfigHeader(referenceText = referenceText))
        return Base64.getEncoder().encodeToString(payload.toByteArray(Charsets.UTF_8))
    }

    fun normalizeRegion(rawRegion: String): String =
        rawRegion.trim().lowercase().replace(Regex("[^a-z0-9]"), "").ifEmpty { "eastus" }

    fun buildWavRequestBody(wavBytes: ByteArray): RequestBody =
        wavBytes.toRequestBody("audio/wav; codecs=\"audio/pcm\"; samplerate=16000".toMediaType())

    fun parseResponseJson(jsonString: String): PronunciationResult {
        val parsed = json.decodeFromString<AzureSpeechResponse>(jsonString)
        val best = parsed.nBest.firstOrNull()
        val summary = best?.pronunciationAssessment

        val sentenceAccuracy = best?.accuracyScore ?: summary?.accuracyScore ?: 0.0
        val sentenceFluency = best?.fluencyScore ?: summary?.fluencyScore ?: 0.0
        val sentenceCompleteness = best?.completenessScore ?: summary?.completenessScore ?: 0.0

        val words = best?.words?.map { wordEntry ->
            val wordAcc = wordEntry.accuracyScore ?: wordEntry.pronunciationAssessment?.accuracyScore ?: 0.0
            val wordErr = wordEntry.errorType ?: wordEntry.pronunciationAssessment?.errorType ?: "None"
            WordAssessment(
                word = wordEntry.word,
                accuracyScore = wordAcc.roundToInt(),
                errorType = wordErr,
                phonemes = wordEntry.phonemes.map { p ->
                    val pAcc = p.accuracyScore ?: p.pronunciationAssessment?.accuracyScore ?: 0.0
                    PhonemeAssessment(
                        phoneme = p.phoneme,
                        accuracyScore = pAcc.roundToInt()
                    )
                }
            )
        } ?: emptyList()

        return PronunciationResult(
            recognizedText = parsed.displayText.ifBlank { best?.display.orEmpty() },
            accuracyScore = sentenceAccuracy.roundToInt(),
            fluencyScore = sentenceFluency.roundToInt(),
            completenessScore = sentenceCompleteness.roundToInt(),
            words = words
        )
    }
}

object GeminiPronunciationProtocol {
    const val DEFAULT_MODEL = "gemini-4-hydrogen"
    const val INTERACTIONS_URL = "https://generativelanguage.googleapis.com/v1beta/interactions"
    const val API_REVISION = "2026-05-20"

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = true
    }

    @Serializable
    private data class InteractionResponseEnvelope(
        val id: String = "",
        val status: String = "",
        val steps: List<InteractionStep> = emptyList()
    )

    @Serializable
    private data class InteractionStep(
        val type: String = "",
        val content: List<InteractionContentPart> = emptyList()
    )

    @Serializable
    private data class InteractionContentPart(
        val type: String = "",
        val text: String = ""
    )

    @Serializable
    private data class GeminiAssessmentJson(
        val recognizedText: String = "",
        val accuracyScore: Int = 0,
        val fluencyScore: Int = 0,
        val completenessScore: Int = 0,
        val coachingTip: String = "",
        val words: List<GeminiWordJson> = emptyList()
    )

    @Serializable
    private data class GeminiWordJson(
        val word: String = "",
        val accuracyScore: Int = 0,
        val errorType: String = "None"
    )

    fun buildInteractionRequestJson(
        wavBytes: ByteArray,
        referenceText: String,
        model: String = DEFAULT_MODEL
    ): String {
        val base64Wav = Base64.getEncoder().encodeToString(wavBytes)
        val prompt = """
            You are an expert English pronunciation coach evaluating a learner repeating the target English text: "$referenceText".
            Listen carefully to the actual spoken audio (vowels, consonants, word stress, and omitted or extra words — do NOT auto-correct mispronunciations from context).
            1. Score overall accuracyScore (0-100), fluencyScore (0-100), and completenessScore (0-100).
            2. Return an entry in "words" for EVERY word in the target text in order, with its accuracyScore (0-100) and errorType ("None", "Mispronunciation", "Omission", or "Insertion").
            3. If any word is mispronounced or omitted (accuracyScore < 85 or errorType != "None"), provide ONE short, clear, simple English coachingTip (maximum 18 words) explaining physically how to pronounce the main mispronounced word correctly (tongue, lips, vowel sound, or stress). If all words are pronounced clearly, return "" for coachingTip.
        """.trimIndent()

        val root: JsonObject = buildJsonObject {
            put("model", model)
            put("store", false)
            putJsonArray("input") {
                add(
                    buildJsonObject {
                        put("type", "audio")
                        put("mime_type", "audio/wav")
                        put("data", base64Wav)
                    }
                )
                add(
                    buildJsonObject {
                        put("type", "text")
                        put("text", prompt)
                    }
                )
            }
            putJsonObject("response_format") {
                put("type", "text")
                put("mime_type", "application/json")
                putJsonObject("schema") {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("recognizedText") { put("type", "string") }
                        putJsonObject("accuracyScore") { put("type", "integer") }
                        putJsonObject("fluencyScore") { put("type", "integer") }
                        putJsonObject("completenessScore") { put("type", "integer") }
                        putJsonObject("coachingTip") { put("type", "string") }
                        putJsonObject("words") {
                            put("type", "array")
                            putJsonObject("items") {
                                put("type", "object")
                                putJsonObject("properties") {
                                    putJsonObject("word") { put("type", "string") }
                                    putJsonObject("accuracyScore") { put("type", "integer") }
                                    putJsonObject("errorType") { put("type", "string") }
                                }
                                putJsonArray("required") {
                                    add(kotlinx.serialization.json.JsonPrimitive("word"))
                                    add(kotlinx.serialization.json.JsonPrimitive("accuracyScore"))
                                    add(kotlinx.serialization.json.JsonPrimitive("errorType"))
                                }
                            }
                        }
                    }
                    putJsonArray("required") {
                        add(kotlinx.serialization.json.JsonPrimitive("recognizedText"))
                        add(kotlinx.serialization.json.JsonPrimitive("accuracyScore"))
                        add(kotlinx.serialization.json.JsonPrimitive("fluencyScore"))
                        add(kotlinx.serialization.json.JsonPrimitive("completenessScore"))
                        add(kotlinx.serialization.json.JsonPrimitive("coachingTip"))
                        add(kotlinx.serialization.json.JsonPrimitive("words"))
                    }
                }
            }
        }
        return json.encodeToString(JsonObject.serializer(), root)
    }

    fun parseInteractionResponseJson(rawResponseJson: String): PronunciationResult {
        val envelope = json.decodeFromString<InteractionResponseEnvelope>(rawResponseJson)
        val outputText = envelope.steps
            .filter { it.type == "model_output" }
            .flatMap { it.content }
            .filter { it.type == "text" && it.text.isNotBlank() }
            .joinToString("\n") { it.text.trim() }
            .trim()

        if (outputText.isEmpty()) {
            throw IOException("Gemini returned empty model_output")
        }

        val cleanJson = outputText
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()

        val parsed = json.decodeFromString<GeminiAssessmentJson>(cleanJson)
        return PronunciationResult(
            recognizedText = parsed.recognizedText,
            accuracyScore = parsed.accuracyScore.coerceIn(0, 100),
            fluencyScore = parsed.fluencyScore.coerceIn(0, 100),
            completenessScore = parsed.completenessScore.coerceIn(0, 100),
            coachingTip = parsed.coachingTip.trim(),
            words = parsed.words.map { w ->
                WordAssessment(
                    word = w.word,
                    accuracyScore = w.accuracyScore.coerceIn(0, 100),
                    errorType = w.errorType.ifBlank { if (w.accuracyScore >= 80) "None" else "Mispronunciation" }
                )
            }
        )
    }
}

class GeminiPronunciationEvaluator(
    private val httpClient: OkHttpClient,
    private val settingsProvider: suspend () -> ShadowingSettings
) : PronunciationEvaluator {

    override suspend fun evaluate(
        wavBytes: ByteArray,
        referenceText: String
    ): Result<PronunciationResult> = withContext(Dispatchers.IO) {
        runCatching {
            val settings = settingsProvider()
            val cleanKey = settings.geminiApiKey.trim()
            if (cleanKey.isEmpty()) {
                throw AzureApiException(
                    statusCode = 401,
                    message = "Gemini API Key is empty (Paste your Google AI Studio key in Settings)"
                )
            }

            val payloadJson = GeminiPronunciationProtocol.buildInteractionRequestJson(
                wavBytes = wavBytes,
                referenceText = referenceText
            )
            val request = Request.Builder()
                .url(GeminiPronunciationProtocol.INTERACTIONS_URL)
                .addHeader("x-goog-api-key", cleanKey)
                .addHeader("Api-Revision", GeminiPronunciationProtocol.API_REVISION)
                .addHeader("Accept", "application/json")
                .post(payloadJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            val responseBody = executeHttpCancellable(httpClient.newCall(request), "Gemini 4")
            GeminiPronunciationProtocol.parseInteractionResponseJson(responseBody)
        }
    }

    suspend fun verifyCredentials(apiKey: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanKey = apiKey.trim()
            if (cleanKey.isEmpty()) {
                throw IllegalArgumentException("Gemini API Key is empty. Paste your key from Google AI Studio.")
            }
            val pingJson = """{"model":"${GeminiPronunciationProtocol.DEFAULT_MODEL}","store":false,"input":"Reply with OK"}"""
            val request = Request.Builder()
                .url(GeminiPronunciationProtocol.INTERACTIONS_URL)
                .addHeader("x-goog-api-key", cleanKey)
                .addHeader("Api-Revision", GeminiPronunciationProtocol.API_REVISION)
                .addHeader("Accept", "application/json")
                .post(pingJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            executeHttpCancellable(httpClient.newCall(request), "Gemini 4")
            "Gemini 4 Verified (${GeminiPronunciationProtocol.DEFAULT_MODEL})!"
        }
    }
}

class AzurePronunciationEvaluator(
    private val httpClient: OkHttpClient,
    private val settingsProvider: suspend () -> ShadowingSettings
) : PronunciationEvaluator {

    private val geminiDelegate by lazy {
        GeminiPronunciationEvaluator(httpClient, settingsProvider)
    }

    override suspend fun evaluate(
        wavBytes: ByteArray,
        referenceText: String
    ): Result<PronunciationResult> = withContext(Dispatchers.IO) {
        runCatching {
            val settings = settingsProvider()
            val effectiveProvider = resolveEffectiveProvider(settings)

            when (effectiveProvider) {
                ScoringProvider.MOCK -> {
                    val passScore = maxOf(92, settings.accuracyThreshold + 5).coerceAtMost(100)
                    return@runCatching MockPronunciationEvaluator(
                        defaultScore = passScore,
                        threshold = settings.accuracyThreshold
                    ).evaluate(wavBytes, referenceText).getOrThrow()
                }
                ScoringProvider.GEMINI -> {
                    return@runCatching geminiDelegate.evaluate(wavBytes, referenceText).getOrThrow()
                }
                ScoringProvider.AZURE -> {
                    val cleanKey = settings.azureApiKey.trim()
                    if (cleanKey.isEmpty()) {
                        throw AzureApiException(
                            statusCode = 401,
                            message = "Azure API Key is empty (Select Demo/Gemini or paste Azure Key in Settings)"
                        )
                    }

                    val region = AzurePronunciationProtocol.normalizeRegion(settings.azureRegion)
                    val url = "https://$region.stt.speech.microsoft.com/speech/recognition/conversation/cognitiveservices/v1?language=en-US&format=detailed"
                    val assessmentHeader = AzurePronunciationProtocol.buildHeaderBase64(referenceText)
                    val requestBody = AzurePronunciationProtocol.buildWavRequestBody(wavBytes)

                    val request = Request.Builder()
                        .url(url)
                        .addHeader("Ocp-Apim-Subscription-Key", cleanKey)
                        .addHeader("Pronunciation-Assessment", assessmentHeader)
                        .addHeader("Accept", "application/json")
                        .post(requestBody)
                        .build()

                    val bodyString = executeHttpCancellable(httpClient.newCall(request), "Azure ($region)")
                    AzurePronunciationProtocol.parseResponseJson(bodyString)
                }
            }
        }
    }

    suspend fun verifyCredentials(apiKey: String, rawRegion: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanKey = apiKey.trim()
            if (cleanKey.isEmpty()) {
                throw IllegalArgumentException("API Key is empty. Paste KEY 1 from Azure Portal.")
            }
            val region = AzurePronunciationProtocol.normalizeRegion(rawRegion)

            val silentWav = WavEncoder.encodePcm16MonoToWav(ShortArray(3200), sampleRate = 16000)
            val url = "https://$region.stt.speech.microsoft.com/speech/recognition/conversation/cognitiveservices/v1?language=en-US&format=detailed"
            val assessmentHeader = AzurePronunciationProtocol.buildHeaderBase64("test")
            val request = Request.Builder()
                .url(url)
                .addHeader("Ocp-Apim-Subscription-Key", cleanKey)
                .addHeader("Pronunciation-Assessment", assessmentHeader)
                .addHeader("Accept", "application/json")
                .post(AzurePronunciationProtocol.buildWavRequestBody(silentWav))
                .build()

            val body = executeHttpCancellable(httpClient.newCall(request), "Azure ($region)")
            AzurePronunciationProtocol.parseResponseJson(body)
            "Azure Pronunciation Endpoint Verified ($region)!"
        }
    }

    suspend fun verifyGeminiCredentials(apiKey: String): Result<String> =
        geminiDelegate.verifyCredentials(apiKey)

    companion object {
        fun resolveEffectiveProvider(settings: ShadowingSettings): ScoringProvider {
            if (settings.scoringProvider == ScoringProvider.GEMINI) return ScoringProvider.GEMINI
            if (settings.scoringProvider == ScoringProvider.AZURE) return ScoringProvider.AZURE
            if (!settings.useMockEvaluator) return ScoringProvider.AZURE
            return ScoringProvider.MOCK
        }
    }
}

internal suspend fun executeHttpCancellable(call: Call, providerLabel: String): String =
    suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation {
            runCatching { call.cancel() }
        }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        if (cont.isActive) {
                            val hint = when (resp.code) {
                                401, 403 -> "$providerLabel HTTP ${resp.code}: Invalid API Key or Region in Settings"
                                else -> "$providerLabel HTTP ${resp.code}: ${body.take(140)}"
                            }
                            cont.resumeWithException(AzureApiException(resp.code, hint))
                        }
                    } else if (cont.isActive) {
                        cont.resume(body)
                    }
                }
            }
        })
    }

class MockPronunciationEvaluator(
    var nextScoresByWord: Map<String, Int> = emptyMap(),
    var defaultScore: Int = 92,
    var threshold: Int = 80
) : PronunciationEvaluator {

    override suspend fun evaluate(
        wavBytes: ByteArray,
        referenceText: String
    ): Result<PronunciationResult> {
        val rawTokens = referenceText
            .split(Regex("\\s+"))
            .map { it.trim { ch -> !ch.isLetterOrDigit() } }
            .filter { it.isNotEmpty() }

        val wordAssessments = rawTokens.map { token ->
            val lookupScore = nextScoresByWord[token.lowercase()] ?: defaultScore
            val errorType = if (lookupScore >= threshold) "None" else "Mispronunciation"
            WordAssessment(
                word = token,
                accuracyScore = lookupScore,
                errorType = errorType,
                phonemes = emptyList()
            )
        }

        val overall = if (wordAssessments.isNotEmpty()) {
            wordAssessments.sumOf { it.accuracyScore } / wordAssessments.size
        } else {
            defaultScore
        }

        return Result.success(
            PronunciationResult(
                recognizedText = referenceText,
                accuracyScore = overall,
                fluencyScore = overall,
                completenessScore = 100,
                words = wordAssessments
            )
        )
    }
}
