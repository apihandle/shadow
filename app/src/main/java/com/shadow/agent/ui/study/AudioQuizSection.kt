package com.shadow.agent.ui.study

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.shadow.agent.study.AudioQuizLogic
import com.shadow.agent.study.Flashcard
import com.shadow.agent.study.FlashcardStore
import com.shadow.agent.tts.NovaOfflineTtsEngine
import com.shadow.agent.tts.TtsSpeechSanitizer
import com.shadow.agent.ui.theme.ShadowPalette
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Hands-Free Audio Quiz (Offline) — v1.5.10 Feature 3.
 *
 * Reads due SM-2 card fronts aloud via [NovaOfflineTtsEngine],
 * pauses for recall (default 4 s, selectable), speaks the
 * answer, then takes an Easy/Good/Hard tap that grades through
 * the existing [FlashcardStore.grade] SM-2 path. Zero Gemini
 * tokens, works fully offline. Kept in its own file so the
 * flashcards section in StudyScreen only gains one call.
 *
 * [ttsProvider] is resolved on first tap, so merely opening
 * Study Mode never initialises the TTS engine. Leaving the
 * screen stops speech and shuts the engine down (it lazily
 * re-initialises on the next offline confirmation/quiz).
 * No system voice = the quiz still runs visually with a note.
 */
@Composable
fun AudioFlashcardQuiz(
    palette: ShadowPalette,
    store: FlashcardStore,
    ttsProvider: () -> NovaOfflineTtsEngine,
    onCardsChanged: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val hapticView =
        androidx.compose.ui.platform.LocalView.current
    var engine by remember { mutableStateOf<NovaOfflineTtsEngine?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var pauseMs by remember {
        mutableStateOf(AudioQuizLogic.DEFAULT_PAUSE_MS)
    }
    var phase by remember { mutableStateOf(QuizPhase.IDLE) }
    var current by remember { mutableStateOf<Flashcard?>(null) }
    var progress by remember { mutableStateOf("") }
    var note by remember { mutableStateOf<String?>(null) }
    var ratingWaiter by remember {
        mutableStateOf<CompletableDeferred<Int>?>(null)
    }

    val running = job?.isActive == true

    // Screen-awake while the hands-free quiz runs (v1.5.12,
    // route-scoped FLAG_KEEP_SCREEN_ON, no WAKE_LOCK).
    KeepScreenOnEffect(enabled = running)

    DisposableEffect(Unit) {
        onDispose {
            job?.cancel()
            // Deterministic teardown; no-op if never started.
            engine?.shutdown()
        }
    }

    fun stopQuiz() {
        job?.cancel()
        job = null
        engine?.stop()
        ratingWaiter?.cancel()
        ratingWaiter = null
        phase = QuizPhase.IDLE
        current = null
        progress = ""
        note = "Audio quiz ruk gaya."
    }

    fun startQuiz() {
        if (running) return
        val tts = engine ?: ttsProvider().also { engine = it }
        val due = store.dueCards(
            limit = AudioQuizLogic.MAX_CARDS_PER_QUIZ
        )
        if (due.isEmpty()) {
            note = "Abhi koi card due nahi hai — audio quiz ke " +
                "liye pehle kuch flashcards banao ya due hone do."
            return
        }
        note = null
        job = scope.launch {
            var graded = 0
            try {
                due.forEachIndexed { index, card ->
                    current = card
                    progress = "Card ${index + 1}/${due.size}" +
                        if (card.topic.isNotBlank()) {
                            " — ${card.topic}"
                        } else {
                            ""
                        }
                    // Question: speak the front (sanitizer may
                    // refuse secrets; card still shows on screen).
                    phase = QuizPhase.QUESTION
                    speakCardSide(tts, card.front) { note = it }
                    // Recall pause.
                    phase = QuizPhase.THINKING
                    delay(AudioQuizLogic.normalizedPauseMs(pauseMs))
                    // Answer.
                    phase = QuizPhase.ANSWER
                    speakCardSide(tts, card.back) { note = it }
                    // Self-rating -> existing SM-2 grade.
                    phase = QuizPhase.RATING
                    val waiter = CompletableDeferred<Int>()
                    ratingWaiter = waiter
                    val quality = waiter.await()
                    ratingWaiter = null
                    store.grade(card.id, quality)
                    graded++
                    onCardsChanged()
                }
                phase = QuizPhase.DONE
                current = null
                progress = ""
                note = "Audio quiz khatam — $graded card(s) " +
                    "grade ho gaye. Bahut badhiya!"
            } catch (e: CancellationException) {
                throw e
            } finally {
                if (phase != QuizPhase.DONE) {
                    phase = QuizPhase.IDLE
                    current = null
                    progress = ""
                }
                ratingWaiter = null
                job = null
            }
        }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        if (!running) {
            Button(
                onClick = { startQuiz() },
                colors = ButtonDefaults.buttonColors(
                    containerColor = palette.accent,
                    contentColor = palette.onAccent
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Hands-Free Audio Quiz (Offline)")
            }
            Spacer(Modifier.height(6.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    "Sochne ka time:",
                    color = palette.textSecondary,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(top = 8.dp)
                )
                AudioQuizLogic.PAUSE_OPTIONS_MS.forEach { option ->
                    val selected = option == pauseMs
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(
                                if (selected) {
                                    palette.accent
                                } else {
                                    palette.accent.copy(alpha = 0.12f)
                                }
                            )
                            .clickable { pauseMs = option }
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text(
                            "${option / 1_000}s",
                            color = if (selected) {
                                palette.onAccent
                            } else {
                                palette.textPrimary
                            },
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    progress,
                    color = palette.textSecondary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = 10.dp)
                )
                TextButton(onClick = { stopQuiz() }) {
                    Text("Quiz roko", color = palette.accent)
                }
            }
            current?.let { card ->
                Spacer(Modifier.height(6.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(palette.accent.copy(alpha = 0.12f))
                        .padding(horizontal = 16.dp, vertical = 14.dp)
                ) {
                    Column {
                        Text(
                            when (phase) {
                                QuizPhase.QUESTION ->
                                    "Sawal suno: ${card.front}"
                                QuizPhase.THINKING ->
                                    "Jawab socho… ${card.front}"
                                else ->
                                    "Jawab: ${card.back}"
                            },
                            color = palette.textPrimary,
                            fontSize = 15.sp,
                            lineHeight = 21.sp
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            when (phase) {
                                QuizPhase.QUESTION ->
                                    "Nova sawal bol raha hai."
                                QuizPhase.THINKING ->
                                    "Thodi der me jawab bolega."
                                QuizPhase.ANSWER ->
                                    "Nova jawab bol raha hai."
                                QuizPhase.RATING ->
                                    "Kitna yaad aaya tha? Rate karo."
                                else -> ""
                            },
                            color = palette.textSecondary,
                            fontSize = 12.sp
                        )
                    }
                }
            }
            if (phase == QuizPhase.RATING) {
                Spacer(Modifier.height(10.dp))
                Row(
                    horizontalArrangement =
                        Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    AudioQuizLogic.Rating.entries.forEach { rating ->
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(50))
                                .background(palette.accent)
                                .clickable {
                                    if (rating ==
                                        AudioQuizLogic.Rating.HARD
                                    ) {
                                        com.shadow.agent.core
                                            .NovaHapticsController
                                            .reject(hapticView)
                                    } else {
                                        com.shadow.agent.core
                                            .NovaHapticsController
                                            .confirm(hapticView)
                                    }
                                    ratingWaiter?.complete(
                                        AudioQuizLogic
                                            .qualityFor(rating)
                                    )
                                }
                                .padding(vertical = 10.dp),
                            contentAlignment =
                                androidx.compose.ui.Alignment.Center
                        ) {
                            Text(
                                rating.label,
                                color = palette.onAccent,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }
        note?.let {
            Spacer(Modifier.height(6.dp))
            Text(
                it,
                color = palette.textSecondary,
                fontSize = 13.sp,
                lineHeight = 18.sp
            )
        }
    }
}

private enum class QuizPhase {
    IDLE, QUESTION, THINKING, ANSWER, RATING, DONE
}

/**
 * Speaks one card side; reports a user-visible note instead of
 * failing when the sanitizer refuses a secret or the device
 * has no TTS voice (visual quiz continues either way).
 */
private suspend fun speakCardSide(
    tts: NovaOfflineTtsEngine,
    text: String,
    onNote: (String) -> Unit
) {
    if (TtsSpeechSanitizer.sanitize(text).isRefused) {
        onNote(
            "Ye card bol kar nahi padha gaya (sensitive text) " +
                "— screen par dekho."
        )
        return
    }
    val spoken = tts.speakAndAwait(text)
    if (!spoken && tts.available.value == false) {
        onNote(
            "Phone me TTS voice nahi mila — quiz screen par " +
                "chalega, jawab soch kar rate karo."
        )
    }
}
