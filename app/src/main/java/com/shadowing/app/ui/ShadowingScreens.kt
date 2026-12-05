package com.shadowing.app.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.shadowing.app.car.ShadowingAppContainer
import com.shadowing.app.data.DocumentSummary
import com.shadowing.app.domain.model.EnginePhase
import com.shadowing.app.domain.model.ScoringProvider
import com.shadowing.app.domain.model.ShadowingAction
import com.shadowing.app.domain.model.ShadowingSettings
import com.shadowing.app.domain.model.ShadowingUiState
import com.shadowing.app.evaluation.AzurePronunciationEvaluator
import com.shadowing.app.evaluation.AzurePronunciationProtocol
import com.shadowing.app.tts.HighlightRange
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@Composable
fun ShadowingApp(
    onExecuteAction: (ShadowingAction) -> Unit
) {
    var selectedTab by remember { mutableIntStateOf(0) }
    val uiState by ShadowingAppContainer.engine.uiState.collectAsState()
    val settings by ShadowingAppContainer.settingsRepository.settingsFlow.collectAsState()
    val documents by ShadowingAppContainer.database.documentsFlow.collectAsState()
    val scope = rememberCoroutineScope()
    var importFeedback by remember { mutableStateOf("") }

    Scaffold(
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(ShadowingIcons.Mic, contentDescription = "Practice", modifier = Modifier.size(22.dp)) },
                    label = { Text("Practice", maxLines = 1, softWrap = false) }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(ShadowingIcons.Book, contentDescription = "Library", modifier = Modifier.size(22.dp)) },
                    label = { Text("Library", maxLines = 1, softWrap = false) }
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Icon(ShadowingIcons.Tune, contentDescription = "Settings", modifier = Modifier.size(22.dp)) },
                    label = { Text("Settings", maxLines = 1, softWrap = false) }
                )
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when (selectedTab) {
                0 -> PracticeDrivingScreen(
                    uiState = uiState,
                    settings = settings,
                    onAction = onExecuteAction,
                    onSpeechRateChange = { newRate ->
                        scope.launch {
                            ShadowingAppContainer.settingsRepository.updateSettings {
                                it.copy(speechRate = newRate)
                            }
                        }
                    }
                )
                1 -> LibraryImportScreen(
                    documents = documents,
                    feedbackMessage = importFeedback,
                    onSelectDocument = { doc ->
                        scope.launch {
                            val sentences = ShadowingAppContainer.database.getSentencesForDocument(doc.id)
                            ShadowingAppContainer.engine.loadSession(
                                documentId = doc.id,
                                title = doc.title,
                                sentences = sentences,
                                startIndex = doc.currentSentenceIndex
                            )
                            selectedTab = 0
                        }
                    },
                    onImportPaste = { title, text ->
                        scope.launch {
                            val ingested = withContext(Dispatchers.Default) {
                                ShadowingAppContainer.ingestor.ingestRawText(title, text)
                            }
                            if (ingested.sentences.isEmpty()) {
                                importFeedback = "No speakable sentences found."
                            } else {
                                val id = ShadowingAppContainer.database.saveIngestedDocument(ingested)
                                ShadowingAppContainer.engine.loadSession(id, ingested.title, ingested.sentences, 0)
                                importFeedback = "Loaded ${ingested.sentences.size} sentences."
                                selectedTab = 0
                            }
                        }
                    },
                    onImportUrl = { url ->
                        scope.launch {
                            importFeedback = "Fetching article..."
                            runCatching {
                                ShadowingAppContainer.ingestor.ingestWebUrl(url)
                            }.onSuccess { ingested ->
                                if (ingested.sentences.isEmpty()) {
                                    importFeedback = "No speakable sentences extracted from URL."
                                } else {
                                    val id = ShadowingAppContainer.database.saveIngestedDocument(ingested)
                                    ShadowingAppContainer.engine.loadSession(id, ingested.title, ingested.sentences, 0)
                                    importFeedback = "Imported ${ingested.sentences.size} sentences."
                                    selectedTab = 0
                                }
                            }.onFailure { err ->
                                importFeedback = "URL error: ${err.message}"
                            }
                        }
                    },
                    onImportFileUri = { uri ->
                        scope.launch {
                            importFeedback = "Importing file..."
                            runCatching {
                                ShadowingAppContainer.ingestor.ingestUri(uri)
                            }.onSuccess { ingested ->
                                if (ingested.sentences.isEmpty()) {
                                    importFeedback = "No speakable sentences found in file."
                                } else {
                                    val id = ShadowingAppContainer.database.saveIngestedDocument(ingested)
                                    ShadowingAppContainer.engine.loadSession(id, ingested.title, ingested.sentences, 0)
                                    importFeedback = "Imported '${ingested.title}' (${ingested.sentences.size} sentences)."
                                    selectedTab = 0
                                }
                            }.onFailure { err ->
                                importFeedback = "File error: ${err.message}"
                            }
                        }
                    }
                )
                2 -> SettingsScreen(
                    settings = settings,
                    onUpdateSettings = { transform ->
                        scope.launch {
                            ShadowingAppContainer.settingsRepository.updateSettings(transform)
                        }
                    }
                )
            }
        }
    }
}

@Composable
fun PracticeDrivingScreen(
    uiState: ShadowingUiState,
    settings: ShadowingSettings,
    onAction: (ShadowingAction) -> Unit,
    onSpeechRateChange: (Float) -> Unit
) {
    val activeRange = if (uiState.activeWordStart != null && uiState.activeWordEnd != null) {
        HighlightRange(uiState.activeWordStart, uiState.activeWordEnd)
    } else {
        null
    }

    val annotatedSentence = remember(uiState.currentSentence, activeRange, uiState.failedWords, uiState.passedWords) {
        SentenceHighlightFormatter.buildAnnotatedSentence(
            sentence = uiState.currentSentence,
            activeRange = activeRange,
            failedWords = uiState.failedWords,
            passedWords = uiState.passedWords
        )
    }

    val sentenceFontSizeSp = SentenceHighlightFormatter.adaptiveSentenceFontSizeSp(uiState.currentSentence.length)
    val effectiveProvider = AzurePronunciationEvaluator.resolveEffectiveProvider(settings)
    val isGeminiLive = effectiveProvider == ScoringProvider.GEMINI && settings.geminiApiKey.isNotBlank()
    val isAzureLive = effectiveProvider == ScoringProvider.AZURE && settings.azureApiKey.isNotBlank()
    val providerChipLabel = when {
        isGeminiLive -> "Gemini 4"
        isAzureLive -> "Azure"
        else -> "Demo"
    }
    val isLiveProvider = isGeminiLive || isAzureLive
    val PassGreen = Color(0xFF4CAF50)
    val ErrorCoral = Color(0xFFFF5252)

    val phaseAccentColor = when (uiState.phase) {
        EnginePhase.LISTENING -> PassGreen
        EnginePhase.SENTENCE_PLAYBACK -> MaterialTheme.colorScheme.primary
        EnginePhase.EVALUATING -> MaterialTheme.colorScheme.tertiary
        EnginePhase.WORD_DRILL, EnginePhase.FEEDBACK_RETRY -> ErrorCoral
        else -> MaterialTheme.colorScheme.outlineVariant
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Compact 2-Row Top Header (Book Title + Engine Chip, Progress + Speed Stepper)
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = uiState.documentTitle.ifBlank { "Driving Shadowing Coach" },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Surface(
                    shape = RoundedCornerShape(50),
                    color = if (isLiveProvider) PassGreen.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surfaceVariant,
                    border = BorderStroke(
                        width = 1.dp,
                        color = if (isLiveProvider) PassGreen.copy(alpha = 0.55f) else MaterialTheme.colorScheme.outlineVariant
                    )
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = if (isLiveProvider) PassGreen else MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.size(7.dp)
                        ) {}
                        Text(
                            text = providerChipLabel,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val currentIdx = SentenceHighlightFormatter.formatCount(uiState.currentSentenceIndex + 1)
                val totalCnt = SentenceHighlightFormatter.formatCount(maxOf(1, uiState.totalSentences))
                Text(
                    text = "$currentIdx / $totalCnt",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false
                )

                // Compact 0.05x TTS Speed Stepper (replaces space-hungry full-width slider)
                Surface(
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = "−",
                            fontWeight = FontWeight.Bold,
                            fontSize = 16.sp,
                            modifier = Modifier
                                .clickable {
                                    onSpeechRateChange(SentenceHighlightFormatter.stepSpeechRate(settings.speechRate, -1))
                                }
                                .padding(horizontal = 10.dp, vertical = 2.dp)
                        )
                        Text(
                            text = "Speed ${SentenceHighlightFormatter.formatSpeechRate(settings.speechRate)}",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false
                        )
                        Text(
                            text = "+",
                            fontWeight = FontWeight.Bold,
                            fontSize = 16.sp,
                            modifier = Modifier
                                .clickable {
                                    onSpeechRateChange(SentenceHighlightFormatter.stepSpeechRate(settings.speechRate, 1))
                                }
                                .padding(horizontal = 10.dp, vertical = 2.dp)
                        )
                    }
                }
            }
        }

        // Compact Phase-Aware Status & Streak Card
        Card(
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.75f)
            ),
            border = BorderStroke(
                width = if (uiState.phase == EnginePhase.LISTENING || uiState.phase == EnginePhase.SENTENCE_PLAYBACK) 1.5.dp else 1.dp,
                color = phaseAccentColor
            ),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        val phaseIcon = when (uiState.phase) {
                            EnginePhase.LISTENING -> ShadowingIcons.Mic
                            EnginePhase.SENTENCE_PLAYBACK -> ShadowingIcons.VolumeUp
                            EnginePhase.PAUSED, EnginePhase.IDLE -> ShadowingIcons.Pause
                            else -> ShadowingIcons.Play
                        }
                        Icon(
                            imageVector = phaseIcon,
                            contentDescription = null,
                            tint = if (uiState.phase == EnginePhase.IDLE || uiState.phase == EnginePhase.PAUSED) {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            } else {
                                phaseAccentColor
                            },
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = uiState.statusMessage,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    uiState.lastScore?.let { score ->
                        Spacer(modifier = Modifier.width(8.dp))
                        val passed = score >= uiState.accuracyThreshold
                        val pillColor = if (passed) PassGreen else ErrorCoral
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = pillColor.copy(alpha = 0.18f),
                            border = BorderStroke(1.dp, pillColor.copy(alpha = 0.6f))
                        ) {
                            Text(
                                text = if (passed) "✓ $score%" else "✗ $score% / ${uiState.accuracyThreshold}%",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = pillColor,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
                            )
                        }
                    }
                }

                if (uiState.lastCoachingTip.isNotBlank()) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.65f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "💡 ${uiState.lastCoachingTip}",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                }

                // Single-line Level + Streak bar (eliminates duplicate streak lines)
                val streakTarget = com.shadowing.app.domain.model.LEVEL_UP_STREAK_TARGET
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val leftLabel = if (uiState.isLevelProgressionActive) {
                        val unit = if (uiState.currentWordsPerTurn == 1) "word" else "words"
                        "Level: ${uiState.currentWordsPerTurn} $unit"
                    } else {
                        "Full sentences"
                    }
                    val rightLabel = if (uiState.isLevelProgressionActive) {
                        "Streak ${uiState.consecutivePasses}/$streakTarget → ${uiState.currentWordsPerTurn + 1} words"
                    } else {
                        "Streak ${uiState.consecutivePasses}/$streakTarget"
                    }
                    Text(
                        text = leftLabel,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        softWrap = false
                    )
                    Text(
                        text = rightLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        maxLines = 1,
                        softWrap = false
                    )
                }
                LinearProgressIndicator(
                    progress = { (uiState.consecutivePasses.toFloat() / streakTarget.toFloat()).coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                )
            }
        }

        // Hero Sentence Card (or Isolated Error Breakdown View during WORD_DRILL)
        Card(
            shape = RoundedCornerShape(20.dp),
            border = if (uiState.phase == EnginePhase.LISTENING) {
                BorderStroke(1.5.dp, PassGreen.copy(alpha = 0.65f))
            } else {
                null
            },
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 18.dp),
                    contentAlignment = Alignment.Center
                ) {
                    if (uiState.phase == EnginePhase.WORD_DRILL && !uiState.activeDrillWord.isNullOrBlank()) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = "Fixing Error ${uiState.currentDrillWordIndex + 1} of ${maxOf(1, uiState.totalDrillWords)} • 0.65x slow",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                color = ErrorCoral,
                                textAlign = TextAlign.Center
                            )
                            Text(
                                text = uiState.activeDrillWord,
                                fontSize = 34.sp,
                                fontWeight = FontWeight.Bold,
                                color = ErrorCoral,
                                textAlign = TextAlign.Center
                            )
                            if (uiState.drillWordsQueue.size > 1) {
                                Text(
                                    text = "Queue: ${uiState.drillWordsQueue.joinToString(" • ")}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    textAlign = TextAlign.Center
                                )
                            }
                            Text(
                                text = "Original: \"${uiState.currentSentence}\"",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )
                        }
                    } else {
                        Text(
                            text = annotatedSentence,
                            fontSize = sentenceFontSizeSp.sp,
                            lineHeight = (sentenceFontSizeSp + 10).sp,
                            textAlign = TextAlign.Center
                        )
                    }
                }

                if (uiState.failedWords.isNotEmpty() || uiState.passedWords.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 8.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "● Correct",
                            style = MaterialTheme.typography.labelSmall,
                            color = PassGreen
                        )
                        Spacer(modifier = Modifier.width(14.dp))
                        Text(
                            text = "● Fix pronunciation",
                            style = MaterialTheme.typography.labelSmall,
                            color = ErrorCoral
                        )
                    }
                }
            }
        }

        // Non-Wrapping Driving Transport Controls (Mirrors Steering-Wheel Buttons)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FilledTonalButton(
                onClick = { onAction(ShadowingAction.RepeatOrPrevious) },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(62.dp)
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = ShadowingIcons.Replay,
                        contentDescription = "Repeat",
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = "Repeat",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }

            val isPlaying = uiState.phase != EnginePhase.IDLE && uiState.phase != EnginePhase.PAUSED
            Button(
                onClick = { onAction(ShadowingAction.TogglePause) },
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier
                    .weight(1.45f)
                    .height(62.dp)
            ) {
                Icon(
                    imageVector = if (isPlaying) ShadowingIcons.Pause else ShadowingIcons.Play,
                    contentDescription = if (isPlaying) "Pause" else "Start",
                    modifier = Modifier.size(22.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (isPlaying) "Pause" else "Start",
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false
                )
            }

            FilledTonalButton(
                onClick = { onAction(ShadowingAction.SkipNext) },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(62.dp)
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = ShadowingIcons.SkipNext,
                        contentDescription = "Skip",
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = "Skip",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }
    }
}

@Composable
fun LibraryImportScreen(
    documents: List<DocumentSummary>,
    feedbackMessage: String,
    onSelectDocument: (DocumentSummary) -> Unit,
    onImportPaste: (title: String, text: String) -> Unit,
    onImportUrl: (url: String) -> Unit,
    onImportFileUri: (Uri) -> Unit
) {
    var pasteTitle by remember { mutableStateOf("") }
    var pasteContent by remember { mutableStateOf("") }
    var webUrl by remember { mutableStateOf("") }

    val fileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) onImportFileUri(uri)
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text(
                text = "Import Practice Content (Phase 1)",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
            if (feedbackMessage.isNotBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = feedbackMessage,
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }

        item {
            Button(
                onClick = {
                    fileLauncher.launch(
                        arrayOf(
                            "text/plain",
                            "application/epub+zip",
                            "application/pdf",
                            "*/*"
                        )
                    )
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("📂 Open Local Book / File (EPUB, PDF, TXT)")
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text("Import Public Web Article URL", fontWeight = FontWeight.SemiBold)
                    OutlinedTextField(
                        value = webUrl,
                        onValueChange = { webUrl = it },
                        label = { Text("https://...") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = { if (webUrl.isNotBlank()) onImportUrl(webUrl.trim()) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Fetch & Segment URL")
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text("Paste Text", fontWeight = FontWeight.SemiBold)
                    OutlinedTextField(
                        value = pasteTitle,
                        onValueChange = { pasteTitle = it },
                        label = { Text("Title") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    OutlinedTextField(
                        value = pasteContent,
                        onValueChange = { pasteContent = it },
                        label = { Text("Paste English paragraph or article...") },
                        minLines = 3,
                        maxLines = 6,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = {
                            if (pasteContent.isNotBlank()) {
                                onImportPaste(pasteTitle, pasteContent)
                                pasteTitle = ""
                                pasteContent = ""
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Save & Start Pasted Text")
                    }
                }
            }
        }

        item {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Your Saved Documents",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
        }

        items(documents, key = { it.id }) { doc ->
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onSelectDocument(doc) }
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(doc.title, fontWeight = FontWeight.SemiBold)
                        Text(
                            text = "${doc.sourceType} • Sentence ${doc.currentSentenceIndex + 1} / ${doc.totalSentences}",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Text("Resume ▶", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
fun SettingsScreen(
    settings: ShadowingSettings,
    onUpdateSettings: ((ShadowingSettings) -> ShadowingSettings) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(
            text = "Shadowing & Pronunciation Settings",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold
        )

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text(
                    text = "Required Accuracy Threshold: ${settings.accuracyThreshold}%",
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "The app will not advance to the next sentence until your pronunciation score reaches this percentage.",
                    style = MaterialTheme.typography.bodySmall
                )
                Slider(
                    value = settings.accuracyThreshold.toFloat(),
                    onValueChange = { v ->
                        onUpdateSettings { it.copy(accuracyThreshold = v.roundToInt()) }
                    },
                    valueRange = 50f..95f
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Use Default Sentence Length (Full Sentences • 28 words)",
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Keeps complete natural sentences up to 28 words intact. Turn OFF to set a shorter custom word limit.",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Switch(
                        checked = settings.useDefaultSentenceLength,
                        onCheckedChange = { useDefault ->
                            onUpdateSettings {
                                it.copy(
                                    useDefaultSentenceLength = useDefault,
                                    maxWordsPerSentence = if (useDefault) 28 else if (it.maxWordsPerSentence == 28) 12 else it.maxWordsPerSentence
                                )
                            }
                        }
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val isOneWordMode = !settings.useDefaultSentenceLength && settings.maxWordsPerSentence == 1
                    OutlinedButton(
                        onClick = {
                            onUpdateSettings {
                                it.copy(
                                    useDefaultSentenceLength = false,
                                    maxWordsPerSentence = 1
                                )
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(if (isOneWordMode) "✅ 1 Word at a Time" else "🔤 1 Word at a Time")
                    }
                    OutlinedButton(
                        onClick = {
                            onUpdateSettings {
                                it.copy(
                                    useDefaultSentenceLength = true,
                                    maxWordsPerSentence = 28
                                )
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(if (settings.useDefaultSentenceLength) "✅ Default (28)" else "Full Sentences")
                    }
                }

                if (!settings.useDefaultSentenceLength) {
                    val wordsLabel = if (settings.maxWordsPerSentence == 1) {
                        "Word-by-Word Mode: 1 word at a time"
                    } else {
                        "Custom Max Words per Sentence: ${settings.maxWordsPerSentence} words"
                    }
                    Text(
                        text = wordsLabel,
                        fontWeight = FontWeight.SemiBold
                    )
                    Slider(
                        value = settings.maxWordsPerSentence.toFloat(),
                        onValueChange = { v ->
                            onUpdateSettings {
                                it.copy(
                                    useDefaultSentenceLength = false,
                                    maxWordsPerSentence = v.roundToInt()
                                )
                            }
                        },
                        valueRange = 1f..30f
                    )
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text(
                    text = "Normal TTS Playback Rate: ${SentenceHighlightFormatter.formatSpeechRate(settings.speechRate)}",
                    fontWeight = FontWeight.SemiBold
                )
                Slider(
                    value = settings.speechRate,
                    onValueChange = { v ->
                        val snapped = (v * 20f).roundToInt().coerceIn(10, 30) / 20f
                        onUpdateSettings { it.copy(speechRate = snapped) }
                    },
                    valueRange = 0.5f..1.5f,
                    steps = 19
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Repeated Errors Before Sentence Breakdown: ${settings.drillFailThreshold}",
                    fontWeight = FontWeight.SemiBold
                )
                Slider(
                    value = settings.drillFailThreshold.toFloat(),
                    onValueChange = { v -> onUpdateSettings { it.copy(drillFailThreshold = v.roundToInt()) } },
                    valueRange = 1f..5f,
                    steps = 3
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Word Micro-Drill Speed: ${((settings.drillSpeechRate * 100).roundToInt() / 100f)}x",
                    fontWeight = FontWeight.SemiBold
                )
                Slider(
                    value = settings.drillSpeechRate,
                    onValueChange = { v -> onUpdateSettings { it.copy(drillSpeechRate = v) } },
                    valueRange = 0.45f..0.9f
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            val verifyScope = rememberCoroutineScope()
            var verifyStatus by remember { mutableStateOf("") }
            var isVerifying by remember { mutableStateOf(false) }
            val activeProvider = AzurePronunciationEvaluator.resolveEffectiveProvider(settings)

            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Pronunciation Scoring Engine", fontWeight = FontWeight.SemiBold)
                Text(
                    text = "Choose Gemini 4 (with clear English coaching tips), Azure AI Speech, or Offline Demo.",
                    style = MaterialTheme.typography.bodySmall
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val selectProvider: (ScoringProvider) -> Unit = { chosen ->
                        verifyStatus = ""
                        onUpdateSettings {
                            it.copy(
                                scoringProvider = chosen,
                                useMockEvaluator = (chosen == ScoringProvider.MOCK)
                            )
                        }
                    }

                    if (activeProvider == ScoringProvider.GEMINI) {
                        Button(onClick = { selectProvider(ScoringProvider.GEMINI) }, modifier = Modifier.weight(1f)) {
                            Text("Gemini 4", fontSize = 13.sp)
                        }
                    } else {
                        OutlinedButton(onClick = { selectProvider(ScoringProvider.GEMINI) }, modifier = Modifier.weight(1f)) {
                            Text("Gemini 4", fontSize = 13.sp)
                        }
                    }

                    if (activeProvider == ScoringProvider.AZURE) {
                        Button(onClick = { selectProvider(ScoringProvider.AZURE) }, modifier = Modifier.weight(1f)) {
                            Text("Azure", fontSize = 13.sp)
                        }
                    } else {
                        OutlinedButton(onClick = { selectProvider(ScoringProvider.AZURE) }, modifier = Modifier.weight(1f)) {
                            Text("Azure", fontSize = 13.sp)
                        }
                    }

                    if (activeProvider == ScoringProvider.MOCK) {
                        Button(onClick = { selectProvider(ScoringProvider.MOCK) }, modifier = Modifier.weight(1f)) {
                            Text("Demo", fontSize = 13.sp)
                        }
                    } else {
                        OutlinedButton(onClick = { selectProvider(ScoringProvider.MOCK) }, modifier = Modifier.weight(1f)) {
                            Text("Demo", fontSize = 13.sp)
                        }
                    }
                }

                when (activeProvider) {
                    ScoringProvider.GEMINI -> {
                        OutlinedTextField(
                            value = settings.geminiApiKey,
                            onValueChange = { key ->
                                verifyStatus = ""
                                onUpdateSettings { it.copy(geminiApiKey = key) }
                            },
                            label = { Text("Gemini API Key (Google AI Studio)") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Button(
                            onClick = {
                                isVerifying = true
                                verifyStatus = "Testing connection to Gemini 4..."
                                verifyScope.launch {
                                    val result = ShadowingAppContainer.evaluator.verifyGeminiCredentials(
                                        apiKey = settings.geminiApiKey
                                    )
                                    isVerifying = false
                                    result.onSuccess { msg ->
                                        verifyStatus = "✅ $msg (Coaching Tips Active)"
                                        onUpdateSettings {
                                            it.copy(
                                                scoringProvider = ScoringProvider.GEMINI,
                                                useMockEvaluator = false
                                            )
                                        }
                                    }.onFailure { err ->
                                        verifyStatus = "❌ Connection failed: ${err.message}"
                                    }
                                }
                            },
                            enabled = !isVerifying,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(if (isVerifying) "Checking Gemini 4 Key..." else "🔌 Test Gemini 4 API Key & Activate")
                        }
                    }

                    ScoringProvider.AZURE -> {
                        OutlinedTextField(
                            value = settings.azureApiKey,
                            onValueChange = { key ->
                                verifyStatus = ""
                                onUpdateSettings { it.copy(azureApiKey = key) }
                            },
                            label = { Text("Azure Speech Subscription Key") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = settings.azureRegion,
                            onValueChange = { reg ->
                                verifyStatus = ""
                                onUpdateSettings { it.copy(azureRegion = reg) }
                            },
                            label = { Text("Azure Region (e.g., eastus, westeurope)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Button(
                            onClick = {
                                isVerifying = true
                                verifyStatus = "Testing connection to Azure..."
                                verifyScope.launch {
                                    val result = ShadowingAppContainer.evaluator.verifyCredentials(
                                        apiKey = settings.azureApiKey,
                                        rawRegion = settings.azureRegion
                                    )
                                    isVerifying = false
                                    result.onSuccess { msg ->
                                        verifyStatus = "✅ $msg (Azure Live Scoring Enabled)"
                                        onUpdateSettings {
                                            it.copy(
                                                scoringProvider = ScoringProvider.AZURE,
                                                useMockEvaluator = false,
                                                azureRegion = AzurePronunciationProtocol.normalizeRegion(settings.azureRegion)
                                            )
                                        }
                                    }.onFailure { err ->
                                        verifyStatus = "❌ Connection failed: ${err.message}"
                                    }
                                }
                            },
                            enabled = !isVerifying,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(if (isVerifying) "Checking Azure Key..." else "🔌 Test Azure API Key & Activate")
                        }
                    }

                    ScoringProvider.MOCK -> {
                        Text(
                            text = "Offline Demo Mode simulates passing scores locally without needing an internet connection or API key.",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }

                if (verifyStatus.isNotBlank()) {
                    Text(
                        text = verifyStatus,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = if (verifyStatus.startsWith("✅")) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                    )
                }
            }
        }

        Card(
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.secondaryContainer
            ),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("USB Android Auto Setup Note", fontWeight = FontWeight.SemiBold)
                Text(
                    text = "For sideloaded debug builds, open Android Auto settings on your phone, tap Version 10 times to enable Developer Mode, open the top-right menu -> Developer settings, and enable 'Unknown sources'.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}

private object ShadowingIcons {
    private val FillBrush = SolidColor(Color.White)

    val Play: ImageVector by lazy {
        ImageVector.Builder("Play", 24.dp, 24.dp, 24f, 24f).apply {
            path(fill = FillBrush) {
                moveTo(8f, 5f)
                lineTo(19f, 12f)
                lineTo(8f, 19f)
                close()
            }
        }.build()
    }

    val Pause: ImageVector by lazy {
        ImageVector.Builder("Pause", 24.dp, 24.dp, 24f, 24f).apply {
            path(fill = FillBrush) {
                moveTo(6f, 5f); lineTo(10f, 5f); lineTo(10f, 19f); lineTo(6f, 19f); close()
                moveTo(14f, 5f); lineTo(18f, 5f); lineTo(18f, 19f); lineTo(14f, 19f); close()
            }
        }.build()
    }

    val Replay: ImageVector by lazy {
        ImageVector.Builder("Replay", 24.dp, 24.dp, 24f, 24f).apply {
            path(fill = FillBrush) {
                moveTo(6f, 6f); lineTo(8f, 6f); lineTo(8f, 18f); lineTo(6f, 18f); close()
                moveTo(9.5f, 12f); lineTo(18f, 18f); lineTo(18f, 6f); close()
            }
        }.build()
    }

    val SkipNext: ImageVector by lazy {
        ImageVector.Builder("SkipNext", 24.dp, 24.dp, 24f, 24f).apply {
            path(fill = FillBrush) {
                moveTo(6f, 18f); lineTo(14.5f, 12f); lineTo(6f, 6f); close()
                moveTo(16f, 6f); lineTo(18f, 6f); lineTo(18f, 18f); lineTo(16f, 18f); close()
            }
        }.build()
    }

    val Mic: ImageVector by lazy {
        ImageVector.Builder("Mic", 24.dp, 24.dp, 24f, 24f).apply {
            path(fill = FillBrush) {
                // Mic capsule
                moveTo(12f, 14f)
                curveTo(13.66f, 14f, 15f, 12.66f, 15f, 11f)
                lineTo(15f, 5f)
                curveTo(15f, 3.34f, 13.66f, 2f, 12f, 2f)
                curveTo(10.34f, 2f, 9f, 3.34f, 9f, 5f)
                lineTo(9f, 11f)
                curveTo(9f, 12.66f, 10.34f, 14f, 12f, 14f)
                close()
                // Mic stand & base
                moveTo(17f, 11f)
                curveTo(17f, 13.76f, 14.76f, 16f, 12f, 16f)
                curveTo(9.24f, 16f, 7f, 13.76f, 7f, 11f)
                lineTo(5f, 11f)
                curveTo(5f, 14.53f, 7.61f, 17.43f, 11f, 17.92f)
                lineTo(11f, 21f)
                lineTo(13f, 21f)
                lineTo(13f, 17.92f)
                curveTo(16.39f, 17.43f, 19f, 14.53f, 19f, 11f)
                close()
            }
        }.build()
    }

    val VolumeUp: ImageVector by lazy {
        ImageVector.Builder("VolumeUp", 24.dp, 24.dp, 24f, 24f).apply {
            path(fill = FillBrush) {
                moveTo(3f, 9f); lineTo(3f, 15f); lineTo(7f, 15f); lineTo(12f, 20f); lineTo(12f, 4f); lineTo(7f, 9f); close()
                moveTo(16.5f, 12f)
                curveTo(16.5f, 10.23f, 15.48f, 8.71f, 14f, 7.97f)
                lineTo(14f, 16.02f)
                curveTo(15.48f, 15.29f, 16.5f, 13.77f, 16.5f, 12f)
                close()
            }
        }.build()
    }

    val Book: ImageVector by lazy {
        ImageVector.Builder("Book", 24.dp, 24.dp, 24f, 24f).apply {
            path(fill = FillBrush) {
                moveTo(18f, 2f)
                lineTo(6f, 2f)
                curveTo(4.9f, 2f, 4f, 2.9f, 4f, 4f)
                lineTo(4f, 20f)
                curveTo(4f, 21.1f, 4.9f, 22f, 6f, 22f)
                lineTo(18f, 22f)
                curveTo(19.1f, 22f, 20f, 21.1f, 20f, 20f)
                lineTo(20f, 4f)
                curveTo(20f, 2.9f, 19.1f, 2f, 18f, 2f)
                close()
                moveTo(6f, 4f)
                lineTo(11f, 4f)
                lineTo(11f, 12f)
                lineTo(8.5f, 10.5f)
                lineTo(6f, 12f)
                close()
            }
        }.build()
    }

    val Tune: ImageVector by lazy {
        ImageVector.Builder("Tune", 24.dp, 24.dp, 24f, 24f).apply {
            path(fill = FillBrush) {
                moveTo(3f, 17f); lineTo(3f, 19f); lineTo(9f, 19f); lineTo(9f, 17f); close()
                moveTo(3f, 5f); lineTo(3f, 7f); lineTo(13f, 7f); lineTo(13f, 5f); close()
                moveTo(13f, 21f); lineTo(13f, 19f); lineTo(21f, 19f); lineTo(21f, 17f); lineTo(13f, 17f); lineTo(13f, 15f); lineTo(11f, 15f); lineTo(11f, 21f); close()
                moveTo(7f, 9f); lineTo(7f, 11f); lineTo(3f, 11f); lineTo(3f, 13f); lineTo(7f, 13f); lineTo(7f, 15f); lineTo(9f, 15f); lineTo(9f, 9f); close()
                moveTo(21f, 13f); lineTo(21f, 11f); lineTo(11f, 11f); lineTo(11f, 13f); close()
                moveTo(15f, 9f); lineTo(17f, 9f); lineTo(17f, 7f); lineTo(21f, 7f); lineTo(21f, 5f); lineTo(17f, 5f); lineTo(17f, 3f); lineTo(15f, 3f); close()
            }
        }.build()
    }
}
