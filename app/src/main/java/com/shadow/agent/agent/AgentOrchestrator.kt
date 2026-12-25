package com.shadow.agent.agent

import com.shadow.agent.AppContainer
import com.shadow.agent.accessibility.ExecutionResult
import com.shadow.agent.accessibility.ShadowAccessibilityService
import com.shadow.agent.core.HardwareProfile
import com.shadow.agent.core.LlmModelSpec
import com.shadow.agent.llm.ActionParser
import com.shadow.agent.llm.InferenceConfig
import com.shadow.agent.llm.PromptBuilder
import com.shadow.agent.overlay.CursorTheme
import com.shadow.agent.safety.AgentActionType
import com.shadow.agent.safety.PlannedAction
import com.shadow.agent.safety.RiskLevel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * The autonomous loop: voice transcript in, real screen actions out.
 *
 * Each step captures a privacy-redacted snapshot, builds a prompt, runs
 * GGUF inference under the GBNF grammar, parses and validates the action,
 * passes it through SafetyGate (with user confirmation when required),
 * and executes it with the micro-pointer. A three-step identical-screen
 * loop guard injects one recovery hint, then aborts. [stop] cancels the
 * coroutine and the native generation together, and the overlay is
 * always removed in `finally`.
 */
class AgentOrchestrator(
    private val container: AppContainer
) {

    private val promptBuilder = PromptBuilder()
    private val actionParser = ActionParser()
    private val stepHistory = StepHistory()

    private val _state = MutableStateFlow<AgentState>(AgentState.Idle)
    val state: StateFlow<AgentState> = _state.asStateFlow()

    @Volatile
    private var goalJob: Job? = null

    fun isRunning(): Boolean = goalJob?.isActive == true

    fun history(): List<StepRecord> = stepHistory.all()

    /** Starts a goal, replacing any goal already running. */
    fun executeGoal(userCommand: String) {
        val command = userCommand.trim()
        if (command.isBlank()) return
        stop()
        goalJob = container.applicationScope.launch {
            runGoal(command)
        }
    }

    /**
     * Instant stop: native token generation is cancelled first so the
     * model halts at the next token, then the coroutine is cancelled.
     */
    fun stop() {
        container.llamaBridge.cancel()
        goalJob?.cancel()
        goalJob = null
    }

    private suspend fun runGoal(goal: String) {
        val service = ShadowAccessibilityService.instance
        if (service == null) {
            _state.value = AgentState.Error(
                "Shadow accessibility service is not enabled yet"
            )
            return
        }
        stepHistory.clear()
        var recoveryHint: String? = null
        var stuckDetections = 0
        try {
            val preferences = container.preferencesStore.preferences.first()
            if (!preferences.localProcessing) {
                _state.value = AgentState.Error(
                    "Local processing is off in Settings. Shadow only " +
                        "runs on-device, so turn it on to use the agent."
                )
                return
            }
            val profile = preferences.hardwareProfile
                ?: container.hardwareProfiler.profile()
            val modelSpec = resolveModelSpec(preferences.activeLlmId, profile)
                ?: run {
                    _state.value = AgentState.Error(
                        "No language model is downloaded yet. " +
                            "Download one in Shadow setup first."
                    )
                    return
                }
            val config = container.hardwareProfiler.getInferenceConfig(profile)
            ensureModelLoaded(modelSpec, config)

            val cursorManager = service.cursorOverlayManager
            cursorManager.show(
                theme = CursorTheme.fromName(preferences.cursorTheme),
                fps = container.hardwareProfiler.getCursorFps(profile)
            )
            cursorManager.showStopPill()

            for (step in 1..MAX_STEPS) {
                currentCoroutineContext().ensureActive()
                val snapshot = service.captureSnapshot()

                if (stepHistory.isStuckInLoop()) {
                    stuckDetections++
                    if (stuckDetections >= 2) {
                        _state.value = AgentState.Error(
                            "Shadow stopped because the screen did not " +
                                "change after several attempts. " +
                                "Please try a different command."
                        )
                        return
                    }
                    recoveryHint =
                        "The screen has not changed for 3 steps. " +
                            "Do not repeat the same action. Try a " +
                            "different element, scroll, or go BACK."
                }

                _state.value = AgentState.Thinking(step, goal)
                cursorManager.setThinking(true)
                val planned = generateAction(
                    goal = goal,
                    snapshot = snapshot,
                    recoveryHint = recoveryHint,
                    modelSpec = modelSpec,
                    config = config
                )
                cursorManager.setThinking(false)
                recoveryHint = null

                if (planned == null) {
                    _state.value = AgentState.Error(
                        "Shadow could not produce a valid action for " +
                            "this screen."
                    )
                    return
                }
                if (planned.type == AgentActionType.DONE) {
                    _state.value = AgentState.Completed(
                        summary = planned.thought.ifBlank { "Done: $goal" },
                        stepsTaken = stepHistory.size
                    )
                    return
                }

                val target = snapshot.elementById(planned.targetId)
                val verdict = container.safetyGate.evaluate(
                    action = planned,
                    target = target,
                    packageName = snapshot.packageName,
                    screenText = snapshot.compactPromptText,
                    strictMode = preferences.safetyStrictMode
                )
                if (verdict.level == RiskLevel.BLOCKED) {
                    stepHistory.add(
                        StepRecord(
                            stepIndex = step,
                            timestamp = System.currentTimeMillis(),
                            screenHash = snapshot.screenHash,
                            action = planned,
                            verdict = verdict,
                            succeeded = false,
                            note = "blocked: ${verdict.reason}"
                        )
                    )
                    _state.value = AgentState.Error(
                        "Stopped for safety: ${verdict.reason}"
                    )
                    return
                }
                if (verdict.level == RiskLevel.CONFIRM_REQUIRED) {
                    _state.value = AgentState.AwaitingConfirmation(
                        action = planned,
                        reason = verdict.reason
                    )
                    val targetLabel = target?.text?.ifBlank { target.contentDesc }
                        ?: target?.contentDesc.orEmpty()
                    val approved = service.confirmationOverlay.requestApproval(
                        actionDescription = planned.describe(targetLabel),
                        targetLabel = targetLabel,
                        verdict = verdict
                    )
                    if (!approved) {
                        stepHistory.add(
                            StepRecord(
                                stepIndex = step,
                                timestamp = System.currentTimeMillis(),
                                screenHash = snapshot.screenHash,
                                action = planned,
                                verdict = verdict,
                                succeeded = false,
                                note = "user declined confirmation"
                            )
                        )
                        _state.value = AgentState.Completed(
                            summary = "Stopped: you declined " +
                                planned.describe(targetLabel),
                            stepsTaken = stepHistory.size
                        )
                        return
                    }
                }

                val targetLabel = target?.text?.ifBlank { target.contentDesc }
                    ?: target?.contentDesc.orEmpty()
                _state.value = AgentState.Acting(
                    stepIndex = step,
                    actionDescription = planned.describe(targetLabel)
                )
                val actionStartedAt = System.currentTimeMillis()
                val result = service.actionExecutor.execute(
                    action = planned,
                    snapshot = snapshot,
                    strictMode = preferences.safetyStrictMode,
                    safetyPreApproved = true
                )
                val succeeded = result is ExecutionResult.Success
                stepHistory.add(
                    StepRecord(
                        stepIndex = step,
                        timestamp = actionStartedAt,
                        screenHash = snapshot.screenHash,
                        action = planned,
                        verdict = verdict,
                        succeeded = succeeded,
                        note = when (result) {
                            is ExecutionResult.Success -> "executed"
                            is ExecutionResult.Blocked ->
                                "blocked: ${result.reason}"
                            is ExecutionResult.Rejected ->
                                "rejected: ${result.reason}"
                            is ExecutionResult.Failed ->
                                "failed: ${result.message}"
                        }
                    )
                )
                if (!succeeded) {
                    _state.value = AgentState.Error(
                        "Step $step failed: " +
                            planned.describe(targetLabel)
                    )
                    return
                }
                waitForUiSettle(actionStartedAt)
            }
            _state.value = AgentState.Error(
                "Shadow reached the $MAX_STEPS step limit without " +
                    "finishing. Please try a shorter command."
            )
        } catch (cancelled: CancellationException) {
            _state.value = AgentState.Idle
            throw cancelled
        } catch (error: Exception) {
            _state.value = AgentState.Error(
                error.message ?: "Shadow agent failed"
            )
        } finally {
            service.cursorOverlayManager.setThinking(false)
            service.cursorOverlayManager.hideStopPill()
            service.cursorOverlayManager.removeAll()
            service.confirmationOverlay.dismiss()
        }
    }

    /**
     * One grammar-constrained generation, with a single repair retry when
     * the parsed action does not validate against the current screen.
     */
    private suspend fun generateAction(
        goal: String,
        snapshot: com.shadow.agent.accessibility.ScreenSnapshot,
        recoveryHint: String?,
        modelSpec: LlmModelSpec,
        config: InferenceConfig
    ): PlannedAction? {
        var hint = recoveryHint
        repeat(2) { attempt ->
            val prompt = promptBuilder.build(
                goal = goal,
                snapshot = snapshot,
                recentStepSummaries = stepHistory.recentSummaries(3),
                recoveryHint = hint,
                modelSpec = modelSpec,
                config = config
            )
            val rawOutput = container.llamaBridge.generateActionJson(prompt)
            val parsed = actionParser.parse(rawOutput, snapshot)
            if (parsed.isSuccess) {
                return parsed.getOrThrow().toPlannedAction()
            }
            if (attempt == 0) {
                val error = parsed.exceptionOrNull()?.message
                    ?: "invalid action"
                hint = "Your previous output was invalid ($error). " +
                    "Choose a target_id that exists in the element list."
            }
        }
        return null
    }

    private fun resolveModelSpec(
        activeLlmId: String?,
        profile: HardwareProfile
    ): LlmModelSpec? {
        val registry = container.modelRegistry
        val preferred = activeLlmId?.let { registry.llmById(it) }
            ?: registry.recommendedLlm(profile)
        if (registry.isLlmDownloaded(preferred)) return preferred
        return registry.downloadedLlms().firstOrNull()
    }

    private suspend fun ensureModelLoaded(
        modelSpec: LlmModelSpec,
        config: InferenceConfig
    ) {
        if (container.llamaBridge.isModelLoaded()) return
        val modelFile = container.modelRegistry.llmFile(modelSpec)
        container.llamaBridge.loadModel(modelFile.absolutePath, config)
    }

    /** Waits for a window change, or the settle window, whichever is first. */
    private suspend fun waitForUiSettle(actionStartedAtMs: Long) {
        val deadline = actionStartedAtMs + UI_SETTLE_MS
        while (System.currentTimeMillis() < deadline) {
            if (ShadowAccessibilityService.lastWindowChangeAtMs.value >
                actionStartedAtMs
            ) {
                delay(WINDOW_CHANGE_SETTLE_MS)
                return
            }
            delay(SETTLE_POLL_MS)
        }
    }

    companion object {
        private const val MAX_STEPS = 15
        private const val UI_SETTLE_MS = 750L
        private const val WINDOW_CHANGE_SETTLE_MS = 250L
        private const val SETTLE_POLL_MS = 50L
    }
}
