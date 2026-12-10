package io.github.takahirom.arbigent

import io.github.takahirom.arbigent.result.ArbigentStepSource

import io.github.takahirom.arbigent.result.ArbigentAgentTaskStepResult
import io.github.takahirom.arbigent.result.ArbigentUiTreeStrings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.serialization.Serializable

private var stepCount = 1
private const val TARGET_NAME_MAX_LENGTH = 80
internal const val REPLAYED_MARK = "[replayed]"
internal const val REPLAYED_EXPLANATION =
  "Steps marked $REPLAYED_MARK were replayed from a recording. Their memo and image description " +
    "describe the recorded run's screen, not the current one."

public class ArbigentContextHolder(
  public val goal: String,
  public val maxStep: Int,
  public val startTimestamp: Long = TimeProvider.get().currentTimeMillis(),
  private val userPromptTemplate: UserPromptTemplate = UserPromptTemplate(UserPromptTemplate.DEFAULT_TEMPLATE),
) {
  public fun generateStepId(): String {
    return String.format("%06d", stepCount++) + "_" + goal.hashCode() + "_" +
      steps().size + "_" + startTimestamp + "_" + TimeProvider.get().currentTimeMillis().toString()
  }

  @Serializable
  public data class Step(
    public val stepId: String,
    public val agentAction: ArbigentAgentAction? = null,
    public val action: String? = null,
    public val feedback: String? = null,
    public val memo: String? = null,
    public val imageDescription: String? = null,
    public val uiTreeStrings: ArbigentUiTreeStrings? = null,
    public val aiRequest: String? = null,
    public val aiResponse: String? = null,
    public val cacheKey: String,
    public val timestamp: Long = TimeProvider.get().currentTimeMillis(),
    public val screenshotFilePath: String,
    public val apiCallJsonLFilePath: String? = null,
    public val stepSource: ArbigentStepSource = ArbigentStepSource.Ai,
    public val targetElement: ArbigentElementIdentity? = null,
    /**
     * Where focus sat when this step was decided, on the screen the decision was made against.
     * Null when nothing was focused, when the device could not say, and on every step of a trace
     * recorded before this was captured — replay then paces that step the way it always has.
     */
    public val focusedElement: ArbigentFocusedElement? = null,
    /**
     * The size of the screen this step was decided against. A coordinate tap means nothing on a
     * screen of another size, so replay refuses to repeat one there. Null when the device could
     * not say.
     */
    public val viewport: ArbigentViewport? = null,
    /**
     * Elements that appeared on the screen this step was decided against and were not on the
     * screen of the step before it, at most [ArbigentReplayAnchors.MAX_ANCHORS] of them. Replay
     * refuses the step when none of them is present, so a recorded action is not carried out on a
     * screen that merely still holds the action's target. Empty when nothing new appeared, which
     * is every focus-only D-pad move; null on steps recorded before anchors were captured.
     */
    public val anchors: List<ArbigentElementIdentity>? = null,
  ) {
    public fun isFailed(): Boolean {
      return feedback?.contains("Failed") == true
    }

    public fun text(): String {
      return buildString {
        imageDescription?.let { append("image description: $it\n") }
        memo?.let { append("memo: $it\n") }
        feedback?.let { append("feedback: $it\n") }
        if (feedback == null) {
          agentAction?.let { append("action done: ${it.stepLogText()}${targetText(it)}\n") }
        }
      }
    }

    // An index only means something on the screen it was chosen from, so name what it pointed at.
    private fun targetText(action: ArbigentAgentAction): String {
      val name = targetElement?.let { it.text ?: it.accessibilityId } ?: return ""
      val quoted = "\"${name.replace(Regex("\\s+"), " ").trim().take(TARGET_NAME_MAX_LENGTH)}\""
      return when (action) {
        is DpadAutoFocusWithIndexAgentAction,
        is DpadAutoFocusWithTextAgentAction,
        is DpadAutoFocusWithIdAgentAction -> " (target: $quoted; focus only, not pressed or selected)"
        else -> " (target: $quoted)"
      }
    }

    public fun getResult(): ArbigentAgentTaskStepResult {
      return ArbigentAgentTaskStepResult(
        stepId = stepId,
        summary = text(),
        timestamp = timestamp,
        screenshotFilePath = screenshotFilePath,
        apiCallJsonPath = apiCallJsonLFilePath,
        agentAction = agentAction?.stepLogText(),
//        uiTreeStrings = uiTreeStrings,
        stepSource = stepSource
      )
    }
  }

  private val _steps = MutableStateFlow<List<Step>>(listOf())
  public val stepsFlow: Flow<List<Step>> = _steps.asSharedFlow()
  public fun isGoalAchieved(): Boolean =
    steps().any { it.agentAction is GoalAchievedAgentAction }

  public fun steps(): List<Step> = _steps.value
  public fun addStep(step: Step) {
    _steps.value = steps().toMutableList() + step
  }
  
  // Count meaningful actions (excluding null actions and FailedAgentAction)
  public fun countMeaningfulActions(): Int {
    return steps().count { step ->
      step.agentAction != null && step.agentAction !is FailedAgentAction
    }
  }

  public fun getStepsText(aiOptions: ArbigentAiOptions?): String {
    val allSteps = steps().withIndex().toList()
    val stepsToInclude = aiOptions?.historicalStepLimit?.let { count ->
      allSteps.takeLast(count)
    } ?: allSteps
    val stepsText = stepsToInclude.map { (index, turn) ->
      val mark = if (turn.stepSource == ArbigentStepSource.Replay) REPLAYED_MARK else ""
      "Step ${index + 1}. $mark\n" + turn.text()
    }.joinToString("\n")
    // A replayed step keeps the memo and image description the recording run wrote, so say once
    // that they describe that run's screen. A run that replayed nothing gets the prompt it always had.
    if (stepsToInclude.none { (_, turn) -> turn.stepSource == ArbigentStepSource.Replay }) return stepsText
    return REPLAYED_EXPLANATION + "\n\n" + stepsText
  }

  public fun prompt(
    uiElements: String,
    focusedTree: String,
    aiOptions: ArbigentAiOptions,
    aiHints: List<String> = emptyList(),
  ): String {
    return userPromptTemplate.format(
      goal = goal,
      currentStep = countMeaningfulActions() + 1,
      maxStep = maxStep,
      steps = getStepsText(aiOptions),
      uiElements = uiElements,
      focusedTree = focusedTree,
      aiHints = aiHints,
    )
  }

  public fun context(aiOptions: ArbigentAiOptions): String {
    return userPromptTemplate.format(
      goal = goal,
      currentStep = countMeaningfulActions() + 1,
      maxStep = maxStep,
      steps = getStepsText(aiOptions)
    )
  }
}
