package com.shadow.agent.shortcuts

import android.content.Context
import android.content.Intent
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.shadow.agent.R
import com.shadow.agent.invocation.NovaAssistActivity
import com.shadow.agent.widget.NovaWidgetLogic

/**
 * Launcher shortcuts (v1.5.5): up to 4 dynamic shortcuts pushed
 * on app init (Talk, Study, Morning Brief, Quick Ask) plus
 * user-pinned routine shortcuts from the Tools tab. Zero runtime
 * permissions, zero background work; every shortcut just opens
 * NovaAssistActivity with the shared action extras.
 */
object NovaShortcuts {

    /** Android's launcher cap; Nova never exceeds it. */
    const val MAX_DYNAMIC_SHORTCUTS = 4

    data class ShortcutSpec(
        val id: String,
        val shortLabel: String,
        val longLabel: String,
        val action: NovaWidgetLogic.Action,
        val routine: String? = null,
        val iconRes: Int
    )

    /** The dynamic set, in launcher order. Bounded to <= 4. */
    fun dynamicSpecs(): List<ShortcutSpec> = listOf(
        ShortcutSpec(
            id = "nova_talk",
            shortLabel = "Talk to Nova",
            longLabel = "Talk to Nova",
            action = NovaWidgetLogic.Action.TALK,
            iconRes = R.drawable.ic_nova_mic
        ),
        ShortcutSpec(
            id = "nova_study",
            shortLabel = "Study Tutor",
            longLabel = "Study Tutor",
            action = NovaWidgetLogic.Action.STUDY,
            iconRes = R.drawable.ic_nova_school
        ),
        ShortcutSpec(
            id = "nova_morning_brief",
            shortLabel = "Morning Brief",
            longLabel = "Morning Brief routine",
            action = NovaWidgetLogic.Action.ROUTINE,
            routine = "Morning Brief",
            iconRes = R.drawable.ic_nova_routine
        ),
        ShortcutSpec(
            id = "nova_quick_ask",
            shortLabel = "Quick Ask",
            longLabel = "Quick Ask (text)",
            action = NovaWidgetLogic.Action.QUICK_ASK,
            iconRes = R.drawable.ic_nova_mic
        )
    ).take(MAX_DYNAMIC_SHORTCUTS)

    /** Stable pinned-shortcut id for a routine name. */
    fun pinnedIdForRoutine(routineName: String): String =
        "nova_routine_" + routineName.trim().lowercase()
            .replace(Regex("[^a-z0-9]+"), "_").trim('_')
            .ifEmpty { "routine" }

    fun pinnedSpec(routineName: String): ShortcutSpec =
        ShortcutSpec(
            id = pinnedIdForRoutine(routineName),
            shortLabel = routineName.take(25),
            longLabel = "$routineName routine",
            action = NovaWidgetLogic.Action.ROUTINE,
            routine = routineName,
            iconRes = R.drawable.ic_nova_routine
        )

    private fun assistIntent(
        context: Context,
        spec: ShortcutSpec
    ): Intent = Intent(context, NovaAssistActivity::class.java)
        .setAction(Intent.ACTION_VIEW)
        .putExtra(NovaWidgetLogic.EXTRA_ACTION, spec.action.id)
        .apply {
            spec.routine?.let {
                putExtra(NovaWidgetLogic.EXTRA_ROUTINE, it)
            }
        }

    private fun build(
        context: Context,
        spec: ShortcutSpec
    ): ShortcutInfoCompat =
        ShortcutInfoCompat.Builder(context, spec.id)
            .setShortLabel(spec.shortLabel)
            .setLongLabel(spec.longLabel)
            .setIcon(
                IconCompat.createWithResource(context, spec.iconRes)
            )
            .setIntent(assistIntent(context, spec))
            .build()

    /**
     * Pushes the dynamic set on app init. Replaces any previous
     * dynamic shortcuts first so the count can never exceed the
     * cap. Best-effort: launcher refusal never crashes Nova.
     */
    fun pushDynamic(context: Context) {
        runCatching {
            ShortcutManagerCompat
                .removeAllDynamicShortcuts(context)
            dynamicSpecs().forEach { spec ->
                ShortcutManagerCompat.pushDynamicShortcut(
                    context, build(context, spec)
                )
            }
        }
    }

    /** True when the launcher supports pinning (API 26+ launchers). */
    fun isPinSupported(context: Context): Boolean =
        runCatching {
            ShortcutManagerCompat
                .isRequestPinShortcutSupported(context)
        }.getOrDefault(false)

    /**
     * Asks the launcher to pin [routineName] to the home screen.
     * Returns false (honestly, no fake success) when unsupported
     * or refused.
     */
    fun requestPinRoutine(
        context: Context,
        routineName: String
    ): Boolean {
        if (!isPinSupported(context)) return false
        return runCatching {
            ShortcutManagerCompat.requestPinShortcut(
                context,
                build(context, pinnedSpec(routineName)),
                null
            )
        }.getOrDefault(false)
    }
}
