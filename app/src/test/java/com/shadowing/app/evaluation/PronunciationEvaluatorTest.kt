package com.shadowing.app.evaluation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class PronunciationEvaluatorTest {

    @Test
    fun test_buildHeaderBase64_encodesReferenceTextAndPhonemeGranularity() {
        val encoded = AzurePronunciationProtocol.buildHeaderBase64("The phenomenon was thoroughly studied.")
        val decoded = String(Base64.getDecoder().decode(encoded), Charsets.UTF_8)
        assertTrue(decoded.contains("\"ReferenceText\":\"The phenomenon was thoroughly studied.\""))
        assertTrue(decoded.contains("\"Granularity\":\"Phoneme\""))
        assertTrue(decoded.contains("\"GradingSystem\":\"HundredMark\""))
        assertTrue("Expected EnableMiscue string \"True\" for REST API, got: $decoded", decoded.contains("\"EnableMiscue\":\"True\""))
    }

    @Test
    fun test_parseResponseJson_parsesFlatRestApiFieldsFromMicrosoftLearnSpec() {
        val flatRestJson = """
            {
              "RecognitionStatus": "Success",
              "Offset": 700000,
              "Duration": 8400000,
              "DisplayText": "Good morning.",
              "SNR": 38.76819,
              "NBest": [
                {
                  "Confidence": 0.98503506,
                  "Lexical": "good morning",
                  "Display": "Good morning.",
                  "AccuracyScore": 96.0,
                  "FluencyScore": 98.0,
                  "CompletenessScore": 100.0,
                  "PronScore": 95.1,
                  "Words": [
                    {
                      "Word": "good",
                      "AccuracyScore": 94.0,
                      "ErrorType": "None"
                    },
                    {
                      "Word": "morning",
                      "AccuracyScore": 62.0,
                      "ErrorType": "Mispronunciation"
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val result = AzurePronunciationProtocol.parseResponseJson(flatRestJson)
        assertEquals(96, result.accuracyScore)
        assertEquals(98, result.fluencyScore)
        assertEquals(2, result.words.size)
        assertEquals("good", result.words[0].word)
        assertEquals(94, result.words[0].accuracyScore)
        assertEquals("morning", result.words[1].word)
        assertEquals(62, result.words[1].accuracyScore)
        assertEquals("Mispronunciation", result.words[1].errorType)
    }

    @Test
    fun test_parseResponseJson_extractsSentenceWordAndPhonemeScores() {
        val sampleJson = """
            {
              "RecognitionStatus": "Success",
              "DisplayText": "The phenomenon was thoroughly studied.",
              "NBest": [
                {
                  "PronunciationAssessment": {
                    "AccuracyScore": 74.0,
                    "FluencyScore": 82.0,
                    "CompletenessScore": 100.0,
                    "PronScore": 76.4
                  },
                  "Words": [
                    {
                      "Word": "the",
                      "PronunciationAssessment": { "AccuracyScore": 95.0, "ErrorType": "None" },
                      "Phonemes": [
                        { "Phoneme": "dh", "PronunciationAssessment": { "AccuracyScore": 94.0 } },
                        { "Phoneme": "ah", "PronunciationAssessment": { "AccuracyScore": 96.0 } }
                      ]
                    },
                    {
                      "Word": "thoroughly",
                      "PronunciationAssessment": { "AccuracyScore": 52.0, "ErrorType": "Mispronunciation" },
                      "Phonemes": [
                        { "Phoneme": "th", "PronunciationAssessment": { "AccuracyScore": 45.0 } }
                      ]
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val result = AzurePronunciationProtocol.parseResponseJson(sampleJson)
        assertEquals(74, result.accuracyScore)
        assertEquals(2, result.words.size)
        assertEquals("thoroughly", result.words[1].word)
        assertEquals(52, result.words[1].accuracyScore)
        assertEquals("Mispronunciation", result.words[1].errorType)
        assertEquals("th", result.words[1].phonemes.first().phoneme)
    }

    @Test
    fun test_azureEvaluatorWithMockDisabledAndBlankKey_returnsFailure() = kotlinx.coroutines.test.runTest {
        val evaluator = AzurePronunciationEvaluator(
            httpClient = okhttp3.OkHttpClient(),
            settingsProvider = {
                com.shadowing.app.domain.model.ShadowingSettings(
                    useMockEvaluator = false,
                    azureApiKey = "   "
                )
            }
        )
        val res = evaluator.evaluate(ByteArray(44), "Hello world.")
        assertTrue("Expected failure when Demo mode is off and Azure key is blank", res.isFailure)
    }

    @Test
    fun test_normalizeAzureRegion_stripsSpacesAndLowercasesDisplayNames() {
        assertEquals("westeurope", AzurePronunciationProtocol.normalizeRegion("West Europe"))
        assertEquals("eastus2", AzurePronunciationProtocol.normalizeRegion(" East US 2 "))
        assertEquals("eastus", AzurePronunciationProtocol.normalizeRegion("   "))
    }

    @Test
    fun test_buildWavRequestBody_createsValidOkHttpMediaTypeWithoutSlashException() {
        val body = AzurePronunciationProtocol.buildWavRequestBody(ByteArray(44))
        val mediaType = body.contentType().toString()
        assertTrue("Expected audio/wav media type, got: $mediaType", mediaType.startsWith("audio/wav"))
    }
}
