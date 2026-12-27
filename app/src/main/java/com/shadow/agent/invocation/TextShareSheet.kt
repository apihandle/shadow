package com.shadow.agent.invocation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.shadow.agent.AppContainer
import com.shadow.agent.live.ChatRole
import com.shadow.agent.live.ConnectionState
import com.shadow.agent.study.StudyProfileStore
import com.shadow.agent.ui.theme.ShadowAmber
import com.shadow.agent.ui.theme.ShadowSurface
import com.shadow.agent.ui.theme.ShadowTextPrimary
import com.shadow.agent.ui.theme.ShadowTextSecondary
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Shared Mini Orb sheet for the v1.5.4 text-selection and
 * share-sheet activities: translucent scrim, selected/shared
 * preview, action chips, streaming Nova reply, and an explicit
 * approve button for editable rewrites. Scrim tap dismisses.
 */
@Composable
fun TextShareSheet(
    title: String,
    preview: String,
    status: String?,
    reply: String?,
    chips: List<Pair<String, () -> Unit>>,
    approveLabel: String?,
    onApprove: () -> Unit,
    onDismiss: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.45f))
            .clickable { onDismiss() },
        contentAlignment = Alignment.BottomCenter
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
                .clip(RoundedCornerShape(28.dp))
                .background(ShadowSurface)
                .clickable(enabled = false) {}
                .padding(horizontal = 24.dp, vertical = 24.dp)
        ) {
            Text(
                title, color = ShadowTextPrimary, fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold
            )
            if (preview.isNotBlank()) {
                Spacer(Modifier.height(10.dp))
                Text(
                    preview, color = ShadowTextSecondary,
                    fontSize = 14.sp, maxLines = 4
                )
            }
            if (chips.isNotEmpty()) {
                Spacer(Modifier.height(16.dp))
                Row(
                    horizontalArrangement =
                        Arrangement.spacedBy(8.dp)
                ) {
                    chips.forEach { (label, onTap) ->
                        Text(
                            label, color = Color.Black,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(ShadowAmber)
                                .clickable { onTap() }
                                .padding(
                                    horizontal = 14.dp,
                                    vertical = 8.dp
                                )
                        )
                    }
                }
            }
            if (!status.isNullOrBlank()) {
                Spacer(Modifier.height(14.dp))
                Text(
                    status, color = ShadowAmber, fontSize = 13.sp
                )
            }
            if (!reply.isNullOrBlank()) {
                Spacer(Modifier.height(12.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 220.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    Text(
                        reply, color = ShadowTextPrimary,
                        fontSize = 15.sp
                    )
                }
            }
            if (approveLabel != null) {
                Spacer(Modifier.height(16.dp))
                Text(
                    approveLabel, color = ShadowAmber,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clickable { onApprove() }
                )
            }
        }
    }
}

/**
 * Connects Gemini Live (optionally in Study Mode with the saved
 * profile) and waits for setupComplete, bounded at 15 s. Returns
 * false when there is no API key or the connect timed out — the
 * caller shows an honest status instead of pretending.
 */
suspend fun ensureLiveConnected(
    container: AppContainer,
    studyMode: Boolean
): Boolean {
    if (!container.apiKeyStore.hasApiKey()) return false
    val client = container.geminiLiveClient
    if (studyMode && !client.isStudyMode) {
        val profile = StudyProfileStore(container.appContext).load()
        client.reconnectWithMode(true, profile)
    }
    if (client.connectionState.value != ConnectionState.CONNECTED) {
        container.connectLive()
    }
    val state = withTimeoutOrNull(15_000L) {
        client.connectionState.first {
            it == ConnectionState.CONNECTED ||
                it == ConnectionState.ERROR
        }
    }
    return state == ConnectionState.CONNECTED
}

/**
 * Latest Nova reply text after [afterMessageCount] messages, for
 * showing the streaming answer (and the rewrite candidate) in the
 * sheet. Null until Nova starts replying.
 */
fun latestReplyAfter(
    container: AppContainer,
    afterMessageCount: Int
): String? {
    val messages = container.geminiLiveClient.messages.value
    if (messages.size <= afterMessageCount) return null
    return messages.drop(afterMessageCount)
        .lastOrNull { it.role == ChatRole.SHADOW }
        ?.text?.takeIf { it.isNotBlank() }
}
