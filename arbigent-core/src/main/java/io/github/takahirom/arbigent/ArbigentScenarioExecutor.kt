package io.github.takahirom.arbigent

import io.github.takahirom.arbigent.coroutines.buildSingleSourceStateFlow
import io.github.takahirom.arbigent.coroutines.buildFlatMapLatestSingleSourceStateFlow
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.Serializable
import kotlin.coroutines.cancellation.CancellationException

public data class ArbigentScenarioRunningInfo(
  val allTasks: Int,
  val runningTasks: Int,
  val maxStep: Int,
  val currentStep: Int,
  val retriedTasks: Int,
  val maxRetry: Int,
) {
  override fun toString(): String {
    return """
        task: $runningTasks/$allTasks
        step: $currentStep (limit: $maxStep)
        retry: $retriedTasks/$maxRetry
    """.trimIndent()
  }
}

public data class ArbigentImageAssertions(
  val assertions: List<ArbigentImageAssertion> = listOf(),
  val historyCount: Int = 1,
) {
  public operator fun plus(assertions: ArbigentImageAssertions): ArbigentImageAssertions {
    return ArbigentImageAssertions(
      assertions = this.assertions + assertions.assertions,
      historyCount = maxOf(this.historyCount, assertions.historyCount)
    )
  }

  public fun isEmpty(): Boolean {
    return assertions.isEmpty()
  }

  public fun assertionPromptSummary(): String {
    return assertions.joinToString("\n") { it.assertionPrompt }
  }
}

@Serializable
public data class ArbigentImageAssertion(
  public val assertionPrompt: String,
  public val requiredFulfillmentPercent: Int = 80,
)

public sealed interface ArbigentScenarioExecutorState {
  public object Idle : ArbigentScenarioExecutorState
  public object Running : ArbigentScenarioExecutorState
  public object Success : ArbigentScenarioExecutorState
  public object Failed : ArbigentScenarioExecutorState

  public fun name(): String = when (this) {
    Idle -> "Idle"
    Running -> "Running"
    Success -> "Success"
    Failed -> "Failed"
  }
}

public class ArbigentScenarioExecutor internal constructor(
  // Required: threaded into every ArbigentAgent this executor creates, originating at the
  // application composition root. No default so the compiler rejects any path that forgets it.
  private val dispatcher: CoroutineDispatcher,
) {
  private val replayTraceStore = ArbigentReplayTraceStore()

  /**
   * A stored trace holds variable values as placeholders; this fills them in with the variables this
   * run resolves its goals with. A trace recorded under a variable the run no longer defines cannot
   * be filled in, so it is not replayed, and the run records a fresh one.
   */
  private fun readReplayTrace(
    key: ArbigentReplayTraceKey,
    task: ArbigentAgentTask,
  ): ArbigentReplayTrace? {
    val stored = replayTraceStore.read(key) ?: return null
    return when (val resolution = ArbigentReplayTraceVariables.fromPlaceholders(stored, task.replayVariables())) {
      is ArbigentReplayTraceVariables.Resolution.Resolved -> resolution.trace
      is ArbigentReplayTraceVariables.Resolution.Unresolved -> {
        arbigentInfoLog(
          "Not replaying the stored trace for task ${key.taskIndex + 1}: it was recorded with " +
            "variables this run does not define: ${resolution.missingNames.joinToString()}",
        )
        null
      }
    }
  }

  private val _taskAssignmentsStateFlow =
    MutableStateFlow<List<ArbigentTaskAssignment>>(listOf())
  private val _taskAssignmentsHistoryStateFlow =
    MutableStateFlow<List<List<ArbigentTaskAssignment>>>(listOf())
  public val taskAssignmentsHistoryFlow: Flow<List<List<ArbigentTaskAssignment>>> =
    _taskAssignmentsHistoryStateFlow.asSharedFlow()

  public fun taskAssignmentsHistory(): List<List<ArbigentTaskAssignment>> =
    _taskAssignmentsHistoryStateFlow.value

  public val taskAssignmentsFlow: Flow<List<ArbigentTaskAssignment>> =
    _taskAssignmentsStateFlow.asSharedFlow()

  public fun taskAssignments(): List<ArbigentTaskAssignment> = _taskAssignmentsStateFlow.value
  private var executeJob: Job? = null
  private val coroutineScope =
    CoroutineScope(dispatcher + SupervisorJob())
  private val _arbigentScenarioRunningInfoStateFlow: MutableStateFlow<ArbigentScenarioRunningInfo?> =
    MutableStateFlow(null)
  public val runningInfoFlow: StateFlow<ArbigentScenarioRunningInfo?> =
    coroutineScope.buildSingleSourceStateFlow(_arbigentScenarioRunningInfoStateFlow) {
      it
    }

  public fun runningInfo(): ArbigentScenarioRunningInfo? =
    runningInfoFlow.value

  public val isSuccessFlow: StateFlow<Boolean> = coroutineScope.buildFlatMapLatestSingleSourceStateFlow(
    _taskAssignmentsStateFlow,
    transformForFlow = { taskToAgents ->
      if (taskToAgents.isEmpty()) {
        return@buildFlatMapLatestSingleSourceStateFlow flowOf(false)
      }
      combine(taskToAgents.map { it.agent.isGoalAchievedFlow }) { booleans ->
        booleans.all { it }
      }
    },
    transformForValue = { taskToAgents: List<ArbigentTaskAssignment> ->
      if (taskToAgents.isEmpty()) {
        return@buildFlatMapLatestSingleSourceStateFlow false
      }
      taskToAgents.all { it.agent.isGoalAchieved() }
    }
  )

  public fun isSuccessful(): Boolean {
    return isSuccessFlow.value
  }

  private val _isFailedToArchiveFlow = MutableStateFlow(false)
  public val isFailedToArchiveFlow: Flow<Boolean> = _isFailedToArchiveFlow.asSharedFlow()
  public fun isFailedToArchive(): Boolean = _isFailedToArchiveFlow.value

  // Why the scenario was rejected before it ran, so the UI can show Failed instead of an untouched
  // Idle for a run that never started.
  private val _preflightErrorFlow = MutableStateFlow<String?>(null)
  public val preflightErrorFlow: Flow<String?> = _preflightErrorFlow.asSharedFlow()
  public fun preflightError(): String? = _preflightErrorFlow.value

  // isAchievedStateFlow is WhileSubscribed so we can't use it in waitUntilFinished
  public fun isGoalAchieved(): Boolean {
    if (taskAssignments().isEmpty()) {
      return false
    }
    return taskAssignments().all { it.agent.isGoalAchieved() }
  }

  public val isRunningFlow: Flow<Boolean> = taskAssignmentsFlow.flatMapLatest { taskToAgents ->
    // combine() of nothing never emits, so a run that assigned no agent — one rejected before it
    // started — would leave every flow built on this one stuck at its initial value.
    if (taskToAgents.isEmpty()) {
      return@flatMapLatest flowOf(false)
    }
    val flows: List<Flow<Boolean>> = taskToAgents.map { taskToAgent ->
      taskToAgent.agent.isRunningFlow
    }
    combine(flows) { booleans ->
      booleans.any { it as Boolean }
    }
  }
    .shareIn(
      scope = coroutineScope,
      started = SharingStarted.WhileSubscribed(),
      replay = 1
    )

  public fun isRunning(): Boolean = _taskAssignmentsStateFlow.value.any { it.agent.isRunning() }

  private val _stateFlow: StateFlow<ArbigentScenarioExecutorState> = combine(
    isRunningFlow,
    isSuccessFlow,
    isFailedToArchiveFlow,
    preflightErrorFlow,
  ) { isRunning, success, isFailedToArchive, preflightError ->
    when {
      preflightError != null -> ArbigentScenarioExecutorState.Failed
      isFailedToArchive -> ArbigentScenarioExecutorState.Failed
      isRunning -> ArbigentScenarioExecutorState.Running
      success -> ArbigentScenarioExecutorState.Success
      else -> ArbigentScenarioExecutorState.Idle
    }
  }
    .stateIn(
      scope = coroutineScope,
      started = SharingStarted.WhileSubscribed(),
      initialValue = ArbigentScenarioExecutorState.Idle
    )
  public val scenarioStateFlow: Flow<ArbigentScenarioExecutorState> = _stateFlow
  public fun scenarioState(): ArbigentScenarioExecutorState {
    val isRunning = isRunning()
    val isAchieved = isSuccessful()
    val isFailedToArchive = isFailedToArchive()
    return when {
      preflightError() != null -> ArbigentScenarioExecutorState.Failed
      isFailedToArchive -> ArbigentScenarioExecutorState.Failed
      isRunning -> ArbigentScenarioExecutorState.Running
      isAchieved -> ArbigentScenarioExecutorState.Success
      else -> ArbigentScenarioExecutorState.Idle
    }
  }

  public suspend fun waitUntilFinished() {
    arbigentDebugLog("Arbigent.waitUntilFinished start")
    isRunningFlow.debounce(100).first { !it }
    arbigentDebugLog("Arbigent.waitUntilFinished end")
  }

  /** Forgets the previous run so nothing it produced can be read as this run's result. */
  private fun clearPreviousRun() {
    _isFailedToArchiveFlow.value = false
    _preflightErrorFlow.value = null
    _taskAssignmentsStateFlow.value.forEach { it.agent.cancel() }
    _taskAssignmentsStateFlow.value = listOf()
    _taskAssignmentsHistoryStateFlow.value = listOf()
    _arbigentScenarioRunningInfoStateFlow.value = null
  }

  /**
   * Rejects [scenario] when it references a `{{name}}` nothing defines: that cannot be what the
   * author meant, and running with the placeholder as literal text only turns a typo into a
   * confusing failure later. Every reference is reported at once so one run fixes them all.
   *
   * Callers run this before any device, AI or MCP work, and throw the exception it returns; it
   * returns null when the scenario may run. Either way the previous run is forgotten first, so a
   * rejection can never show the last run's success, progress or history.
   */
  internal fun rejectUnresolvedVariables(scenario: ArbigentScenario): ArbigentUnresolvedVariableException? {
    val unresolved = scenario.unresolvedVariables
    clearPreviousRun()
    if (unresolved.isEmpty()) return null
    val message = unresolvedVariableMessage(
      header = "Scenario \"${scenario.id}\" references variables that are not defined:",
      unresolved = unresolved,
    )
    _preflightErrorFlow.value = message
    return ArbigentUnresolvedVariableException(message)
  }

  public suspend fun execute(scenario: ArbigentScenario, mcpClient: MCPClient) {
    arbigentTimed("scenario ${scenario.id}") { executeScenario(scenario, mcpClient) }
  }

  private suspend fun executeScenario(scenario: ArbigentScenario, mcpClient: MCPClient) {
    arbigentDebugLog("Arbigent.execute start")
    rejectUnresolvedVariables(scenario)?.let { throw it }

    val replayTraceKeys = scenario.replayTraceKeys()
    // Only the tasks before it replay. The ones from it onward run under the AI from the start, so
    // their traces need not exist for the replay to begin.
    val replayedTaskCount = scenario.replayedTaskCount
    val replayTraces = replayTraceKeys.take(replayedTaskCount)
      .mapIndexed { index, key -> readReplayTrace(key, scenario.agentTasks[index]) }
      .takeIf { traces -> traces.isNotEmpty() && traces.all { it != null } }
      ?.map { trace -> requireNotNull(trace) }
    var attemptMode = if (replayTraces != null) {
      ArbigentAttemptMode.ReplayWithFallback
    } else {
      ArbigentAttemptMode.Normal
    }
    if (attemptMode == ArbigentAttemptMode.ReplayWithFallback) {
      arbigentInfoLog("Starting replay for scenario ${scenario.id}")
    }

    var finishedSuccessfully = false
    var retryRemain = scenario.maxRetry
    var normalRetriesExhausted = false
    // What a task replayed before it fell back, by task index. A replacement agent starts from the
    // device state those actions left behind and records only what it did from there, so a trace
    // written from its steps alone would not be replayable from the start of the task.
    val replayedPrefixes = mutableMapOf<Int, List<ArbigentContextHolder.Step>>()
    try {
      do {
        yield()
        replayedPrefixes.clear()
        _taskAssignmentsStateFlow.value.forEach {
          it.agent.cancel()
        }
        // Tasks that already fell back to normal execution in this attempt. A task gets one
        // fallback: failing again is an ordinary failure and restarts the whole scenario.
        val fellBackTaskIndexes = mutableSetOf<Int>()
        // The task that stopped this attempt, when one did.
        var failedTaskIndex = -1
        _taskAssignmentsStateFlow.value = scenario.agentTasks.mapIndexed { index, task ->
          ArbigentTaskAssignment(
            task,
            ArbigentAgent(
              agentConfig = task.agentConfig,
              dispatcher = dispatcher,
              // Holds the replayed tasks only, so a task from replayedTaskCount on gets none.
              replayTrace = replayTraces?.getOrNull(index)
                .takeIf { attemptMode == ArbigentAttemptMode.ReplayWithFallback },
              // Asked while the task runs, when whether the task before it fell back is known.
              previousTaskReplayTrace = {
                previousReplayedTaskTrace(
                  index = index,
                  replayTraces = replayTraces,
                  attemptMode = attemptMode,
                  fellBackTaskIndexes = fellBackTaskIndexes,
                )
              },
            ),
          )
        }
        _taskAssignmentsHistoryStateFlow.value += listOf(taskAssignments())
        var index = 0
        while (index < taskAssignments().size) {
          val (task, agent) = taskAssignments()[index]
          _arbigentScenarioRunningInfoStateFlow.value = ArbigentScenarioRunningInfo(
            allTasks = taskAssignments().size,
            runningTasks = index + 1,
            retriedTasks = scenario.maxRetry - retryRemain,
            maxRetry = scenario.maxRetry,
            maxStep = 0,
            currentStep = 0,
          )
          supervisorScope {
            agent.latestArbigentContextFlow
              .flatMapLatest {
                it?.stepsFlow ?: emptyFlow()
              }
              .onEach { steps ->
                val context = agent.latestArbigentContext()
                _arbigentScenarioRunningInfoStateFlow.value = _arbigentScenarioRunningInfoStateFlow.value?.copy(
                  maxStep = task.maxStep,
                  currentStep = context?.countMeaningfulActions() ?: 0
                )
              }
              .launchIn(coroutineScope)
            agent.execute(
              agentTask = task,
              mcpClient = mcpClient,
            )
          }
          if (!agent.isGoalAchieved()) {
            // A replayed task that fails is not evidence that the tasks before it are wrong: it is
            // this task's recorded actions, or the assertion judging them, that did not hold. Only
            // this task is re-run under the AI, and the tasks after it replay again — a trace that
            // no longer starts from the screen the AI left behind diverges on its first step and
            // falls back the same way. Restarting the whole scenario instead would throw away
            // every task already replayed, which is the entire saving the mode exists for.
            if (attemptMode == ArbigentAttemptMode.ReplayWithFallback &&
              // A task from replayedTaskCount on already ran under the AI, so there is nothing to
              // fall back from: its failure is an ordinary one. Checked before the add below,
              // which records the fallback.
              index < replayedTaskCount &&
              // An initializer that failed left the device wherever the failure did, and the
              // replacement skips initializers, so there is no state for it to carry on from.
              agent.initializerCompleted &&
              fellBackTaskIndexes.add(index)
            ) {
              arbigentInfoLog(
                "Replay fallback for scenario ${scenario.id}, task ${index + 1}: " +
                  "${replayFailureReason(agent)}. Re-running this task in normal mode and keeping the " +
                  "tasks before it.",
              )
              // The replacement carries on from the device state the replayed actions produced, so
              // its own steps do not stand alone: the actions already replayed go back in front of
              // them, or the trace would not be replayable from the start of the task.
              replayedPrefixes[index] = agent.latestArbigentContext()?.steps().orEmpty()
              agent.cancel()
              _taskAssignmentsStateFlow.value = taskAssignments().toMutableList().also {
                it[index] = ArbigentTaskAssignment(
                  task,
                  ArbigentAgent(
                    agentConfig = task.agentConfig,
                    dispatcher = dispatcher,
                    replayTrace = null,
                    runInitializers = false,
                    precedingSteps = replayedPrefixes[index].orEmpty(),
                  ),
                )
              }
              _taskAssignmentsHistoryStateFlow.value += listOf(taskAssignments())
              yield()
              continue
            }
            arbigentDebugLog("Arbigent.execute break because agent is not achieved")
            failedTaskIndex = index
            break
          }
          if (index == taskAssignments().size - 1) {
            arbigentDebugLog("Arbigent.execute all agents are achieved")
            finishedSuccessfully = true
          }
          index++
          yield()
        }
        if (!finishedSuccessfully) {
          if (attemptMode == ArbigentAttemptMode.ReplayWithFallback) {
            // A task failed even after its own fallback to normal execution. The tasks before it
            // are now the suspect: a replayed one may have ended somewhere close enough that its
            // assertions passed but wrong enough that this task cannot proceed. Every retry from
            // here is fully AI-driven, so replaying a drifting prefix cannot burn them all. The
            // same holds for a task after the replayed ones, which ran under the AI from the start:
            // the replayed tasks are the suspect there too.
            if (failedTaskIndex >= replayedTaskCount) {
              arbigentInfoLog(
                "Task ${failedTaskIndex + 1} of scenario ${scenario.id}, run under the AI after " +
                  "$replayedTaskCount replayed task(s), failed. Restarting all tasks and " +
                  "initializers in normal mode.",
              )
            } else {
              arbigentInfoLog(
                "Replay fallback for scenario ${scenario.id} did not recover. " +
                  "Restarting all tasks and initializers in normal mode.",
              )
            }
            attemptMode = ArbigentAttemptMode.Normal
          } else if (retryRemain > 0) {
            retryRemain--
          } else {
            normalRetriesExhausted = true
          }
        }
      } while (!finishedSuccessfully && !normalRetriesExhausted)
    } catch (e: CancellationException) {
      arbigentDebugLog("Arbigent.execute canceled")
    } catch (e: Exception) {
      errorHandler(e)
    } finally {
      // To see after tests
//      _arbigentScenarioRunningInfoStateFlow.value = null
      _taskAssignmentsStateFlow.value.forEach {
        it.agent.cancel()
      }
    }
    if (!isGoalAchieved()) {
      if (normalRetriesExhausted && scenario.replayTraces == ArbigentReplayTraces.Recorded) {
        replayTraceKeys.forEach(replayTraceStore::delete)
      }
      _isFailedToArchiveFlow.value = true
      arbigentErrorLog("🔴 ${scenario.id} scenario failed")
      throw FailedToArchiveException(
        "Failed to archive scenario:" + statusText() + " retryRemain:$retryRemain"
      )
    } else {
      // Every task's trace, including those that ran under the AI, so that a task changed back to
      // replayed can replay on the next run.
      if (scenario.replayTraces == ArbigentReplayTraces.Recorded) {
        taskAssignments().forEachIndexed { index, assignment ->
          val key = replayTraceKeys[index]
          val candidate = assignment.agent.latestArbigentContext()
            ?.let {
              ArbigentReplayTrace.candidateFrom(
                key = key,
                contextHolder = it,
                precedingSteps = replayedPrefixes[index].orEmpty(),
                recordedTrace = replayTraces?.getOrNull(index),
              )
            }
          val reason = if (candidate == null) {
            "the run produced no steps to record"
          } else {
            candidate.invalidReasonFor(key)
          }
          if (reason == null) {
            replayTraceStore.write(
              key,
              ArbigentReplayTraceVariables.toPlaceholders(
                trace = requireNotNull(candidate),
                variables = assignment.task.replayVariables(),
              ),
            )
          } else {
            replayTraceStore.delete(key)
            arbigentInfoLog(
              "Not recording a replay trace for scenario ${scenario.id}, task ${index + 1}: $reason",
            )
          }
        }
      }
      arbigentInfoLog("🟢 ${scenario.id} scenario completed successfully")
    }
    arbigentDebugLog("Arbigent.execute end")
  }

  /**
   * Why the replayed [agent] gave up, taken from its own steps. Reading every task's steps instead
   * would report a divergence an earlier task recovered from, in preference to the one that
   * actually stopped this task.
   */
  private fun replayFailureReason(agent: ArbigentAgent): String {
    return listOfNotNull(agent.latestArbigentContext()).asSequence()
      .flatMap { contextHolder -> contextHolder.steps().asReversed().asSequence() }
      .mapNotNull { step -> step.feedback }
      .firstOrNull { feedback ->
        feedback.startsWith("Replay diverged") ||
          feedback.startsWith("Failed replay image assertion")
      }
      ?: "replay task execution failed"
  }

  public fun cancel() {
    executeJob?.cancel()
    _taskAssignmentsStateFlow.value.forEach {
      it.agent.cancel()
    }
  }

  public fun statusText(): String {
    return "Goal:${taskAssignments().lastOrNull()?.task?.goal}\n${
      taskAssignments().map { (task, agent) ->
        buildString {
          append(task.goal)
          appendLine(":")
          appendLine("  isAchieved:" + agent.isGoalAchieved())
          agent.latestArbigentContext()?.let {
            appendLine("  context:")
            it.steps().forEachIndexed { index, step ->
              appendLine("    step ${index + 1}.")
              appendLine(step.text().lines().joinToString("\n") { "      $it" })
              appendLine("      screenshots:${step.screenshotFilePath}")
            }
          }
        }
      }.joinToString("\n")
    }"
  }

  public class Builder(
    // Required — supplied by the ArbigentScenarioExecutor(dispatcher) factory.
    public val dispatcher: CoroutineDispatcher,
  ) {
    public fun build(): ArbigentScenarioExecutor {
      return ArbigentScenarioExecutor(dispatcher)
    }
  }
}

/** The variables a task's goal is resolved with, so a trace is protected and filled with the same ones. */
private fun ArbigentAgentTask.replayVariables(): Map<String, String> =
  agentConfig.appSettings?.variables.orEmpty()

private fun ArbigentScenario.replayTraceKeys(): List<ArbigentReplayTraceKey> =
  agentTasks.mapIndexed { index, task ->
    ArbigentReplayTraceKey(
      version = BuildConfig.VERSION_NAME,
      scenarioId = id,
      taskIndex = index,
      taskIdentity = buildString {
        append(task.scenarioId)
        task.callBreadcrumb?.let { breadcrumb ->
          append(":")
          append(breadcrumb)
        }
      },
      goal = task.agentConfig.resolveGoal(task.goal),
      maxStep = task.maxStep,
    )
  }

// The recording of what actually ran before the task at [index], which is what its first replayed
// step compares the screen against. A task that fell back stopped following its recording partway
// and finished under the AI: the screen it left behind is not the one its recording ends on, and a
// focus taken from that recording would be ruling out a screen that was never there. Answering null
// makes the next step watch the move happen instead, which is what it does with no recording at all.
internal fun previousReplayedTaskTrace(
  index: Int,
  replayTraces: List<ArbigentReplayTrace>?,
  attemptMode: ArbigentAttemptMode,
  fellBackTaskIndexes: Set<Int>,
): ArbigentReplayTrace? {
  if (attemptMode != ArbigentAttemptMode.ReplayWithFallback) return null
  val previousIndex = index - 1
  if (previousIndex in fellBackTaskIndexes) return null
  return replayTraces?.getOrNull(previousIndex)
}

public fun ArbigentScenarioExecutor(
  dispatcher: CoroutineDispatcher,
  block: ArbigentScenarioExecutor.Builder.() -> Unit = {},
): ArbigentScenarioExecutor {
  val builder = ArbigentScenarioExecutor.Builder(dispatcher)
  builder.block()
  return builder.build()
}
