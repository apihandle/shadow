package com.shadow.agent.widget

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalSize
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionParametersOf
import androidx.glance.action.actionStartActivity
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.color.ColorProvider
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.ContentScale
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import com.shadow.agent.R
import com.shadow.agent.invocation.NovaAssistActivity
import com.shadow.agent.superassistant.RoutinesStore

/**
 * Zero-polling home-screen widget (v1.5.5): Talk / Study / top
 * Routine in one pill. updatePeriodMillis=0 in the widget info —
 * it refreshes only when placed, resized, or tapped (the Nova
 * label runs [NovaWidgetRefreshCallback]). Buttons use
 * actionStartActivity into NovaAssistActivity; nothing here ever
 * calls startForegroundService from a broadcast.
 *
 * Colours are day/night [ColorProvider]s over single vector
 * drawables — no duplicated light/dark bitmaps.
 */
class NovaGlanceWidget : GlanceAppWidget() {

    override val sizeMode: SizeMode = SizeMode.Responsive(
        setOf(
            DpSize(
                NovaWidgetLogic.COMPACT_WIDTH_DP.dp,
                NovaWidgetLogic.WIDGET_HEIGHT_DP.dp
            ),
            DpSize(
                NovaWidgetLogic.FULL_WIDTH_DP.dp,
                NovaWidgetLogic.WIDGET_HEIGHT_DP.dp
            )
        )
    )

    override suspend fun provideGlance(
        context: Context,
        id: GlanceId
    ) {
        val topRoutine = runCatching {
            NovaWidgetLogic.topRoutineName(
                RoutinesStore(context).loadCustom().map { it.name }
            )
        }.getOrDefault(NovaWidgetLogic.DEFAULT_TOP_ROUTINE)
        provideContent { WidgetContent(topRoutine) }
    }
}

class NovaGlanceWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = NovaGlanceWidget()
}

/**
 * Zero-argument refresh callback (R8 keep rule in
 * proguard-rules.pro). Re-reads the top routine name so a newly
 * created custom routine shows on the widget after one tap on
 * the Nova label — still zero periodic polling.
 */
class NovaWidgetRefreshCallback : ActionCallback {
    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters
    ) {
        NovaGlanceWidget().update(context, glanceId)
    }
}

private val PillBackground = ColorProvider(
    day = Color(0xFFFFFFFF),
    night = Color(0xFF14161C)
)
private val PillText = ColorProvider(
    day = Color(0xFF14213D),
    night = Color(0xFFF2F4F8)
)
private val PillAccent = ColorProvider(
    day = Color(0xFF2563EB),
    night = Color(0xFFF5A623)
)

@Composable
private fun WidgetContent(topRoutine: String) {
    val widthDp = LocalSize.current.width.value.toInt()
    Row(
        modifier = GlanceModifier
            .fillMaxSize()
            .background(PillBackground)
            .cornerRadius(28.dp)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "Nova",
            style = TextStyle(
                color = PillAccent,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold
            ),
            modifier = GlanceModifier.clickable(
                actionRunCallback<NovaWidgetRefreshCallback>()
            )
        )
        Spacer(GlanceModifier.width(10.dp))
        WidgetButton(
            iconRes = R.drawable.ic_nova_mic,
            label = "Talk",
            action = NovaWidgetLogic.Action.TALK,
            routine = null
        )
        Spacer(GlanceModifier.width(8.dp))
        WidgetButton(
            iconRes = R.drawable.ic_nova_school,
            label = "Study",
            action = NovaWidgetLogic.Action.STUDY,
            routine = null
        )
        if (NovaWidgetLogic.showsRoutine(widthDp)) {
            Spacer(GlanceModifier.width(8.dp))
            WidgetButton(
                iconRes = R.drawable.ic_nova_routine,
                label = topRoutine,
                action = NovaWidgetLogic.Action.ROUTINE,
                routine = topRoutine
            )
        }
    }
}

@Composable
private fun WidgetButton(
    iconRes: Int,
    label: String,
    action: NovaWidgetLogic.Action,
    routine: String?
) {
    val parameters = if (routine != null) {
        actionParametersOf(
            ActionParameters.Key<String>(
                NovaWidgetLogic.EXTRA_ACTION
            ) to action.id,
            ActionParameters.Key<String>(
                NovaWidgetLogic.EXTRA_ROUTINE
            ) to routine
        )
    } else {
        actionParametersOf(
            ActionParameters.Key<String>(
                NovaWidgetLogic.EXTRA_ACTION
            ) to action.id
        )
    }
    Box(
        modifier = GlanceModifier
            .background(
                ColorProvider(
                    day = Color(0xFFEDF2FF),
                    night = Color(0xFF1E2430)
                )
            )
            .cornerRadius(20.dp)
            .clickable(
                actionStartActivity<NovaAssistActivity>(parameters)
            )
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Image(
                provider = ImageProvider(iconRes),
                contentDescription = label,
                modifier = GlanceModifier.size(18.dp),
                contentScale = ContentScale.Fit
            )
            Spacer(GlanceModifier.width(6.dp))
            Text(
                text = label,
                style = TextStyle(
                    color = PillText,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium
                ),
                maxLines = 1
            )
        }
    }
}
