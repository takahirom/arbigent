package io.github.takahirom.arbigent

import io.github.takahirom.arbigent.result.ArbigentProjectExecutionResult
import io.github.takahirom.arbigent.result.ArbigentScenarioDeviceFormFactor
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.io.File
import kotlin.math.min
import kotlin.time.Duration.Companion.milliseconds

public class FailedToArchiveException(message: String) : RuntimeException(message)

public class ArbigentProject(
  public val settings: ArbigentProjectSettings,
  initialScenarios: List<ArbigentScenario>,
  public val appSettings: ArbigentAppSettings,
  // Required: dispatcher for the per-scenario executors this project creates, originating at the
  // application composition root. No default so the compiler rejects any path that forgets it.
  dispatcher: CoroutineDispatcher,
) {
  private val _scenarioAssignmentsFlow =
    MutableStateFlow<List<ArbigentScenarioAssignment>>(listOf())
  public val scenarioAssignmentsFlow: Flow<List<ArbigentScenarioAssignment>> =
    _scenarioAssignmentsFlow.asSharedFlow()

  public fun scenarioAssignments(): List<ArbigentScenarioAssignment> =
    _scenarioAssignmentsFlow.value

  public val scenarios: List<ArbigentScenario> get() = scenarioAssignments().map { it.scenario }

  init {
    val projectDispatcher = dispatcher
    _scenarioAssignmentsFlow.value = initialScenarios.map { scenario ->
      ArbigentScenarioAssignment(scenario, ArbigentScenarioExecutor(projectDispatcher))
    }
  }

  /**
   * Executes the given block within an MCP scope, connecting to the MCP server before execution
   * and closing the connection after execution.
   *
   * @param block The block of code to execute within the MCP scope.
   * @return The result of the block execution.
   */
  public suspend fun <T> mcpScope(block: suspend (mcpClient: MCPClient) -> T): T {
    val mcpClient = MCPClient(settings.mcpJson, appSettings)
    if(!mcpClient.doesConfigHaveMcpServers()) {
      arbigentInfoLog("No MCP servers found in configuration, skipping MCP connection")
      return block(mcpClient)
    }
    try {
      arbigentInfoLog("Connecting to MCP server...")
      mcpClient.connect()
      arbigentInfoLog("Connected to MCP server")
      return block(mcpClient)
    } finally {
      arbigentInfoLog("Closing MCP connection...")
      mcpClient.close()
      arbigentInfoLog("MCP connection closed")
    }
  }

  public suspend fun execute() {
    executeScenarios(leafScenarioAssignments().map { it.scenario })
  }

  public suspend fun executeScenarios(scenarios: List<ArbigentScenario>) {
    // Rejected scenarios are decided before anything starts: one of them must not stop the
    // others, but it must not start MCP servers either, so nothing runs if none of them can.
    val runnableScenarios = scenarios.filter { scenario ->
      val rejection = scenarioExecutorOf(scenario).rejectUnresolvedVariables(scenario)
      if (rejection != null) {
        arbigentErrorLog { "🔴 ${scenario.id} scenario was not run: ${rejection.message}" }
      }
      rejection == null
    }
    if (runnableScenarios.isEmpty()) return
    mcpScope { mcpClient ->
      runnableScenarios.forEach { scenario ->
        arbigentInfoLog("⏺ ${scenario.id} scenario has been started")
        
        try {
          val scenarioExecutor =
            scenarioAssignments().first { it.scenario.id == scenario.id }.scenarioExecutor
          scenarioExecutor.execute(scenario, mcpClient)
          
        } catch (e: FailedToArchiveException) {
          arbigentErrorLog {
            "🔴 ${scenario.id} scenario failed to archive: ${e.stackTraceToString()}"
          }
        } catch (e: Exception) {
          arbigentErrorLog {
            "🔴 ${scenario.id} scenario failed with unexpected exception: ${e.message}"
          }
        }
        
        val scenarioExecutor =
          scenarioAssignments().first { it.scenario.id == scenario.id }.scenarioExecutor
        val finalStatus = scenarioExecutor.statusText()
        arbigentDebugLog(finalStatus)
      }
    }
  }

  public fun leafScenarioAssignments(): List<ArbigentScenarioAssignment> = scenarioAssignments()
    .filter { it.scenario.isLeaf }

  public suspend fun execute(scenario: ArbigentScenario) {
    val scenarioExecutor = scenarioExecutorOf(scenario)
    // Before mcpScope: a scenario that cannot run is no reason to start MCP servers.
    scenarioExecutor.rejectUnresolvedVariables(scenario)?.let { throw it }
    mcpScope { mcpClient ->
      arbigentInfoLog("⏺ ${scenario.id} scenario has been started")
      scenarioExecutor.execute(scenario, mcpClient)
      arbigentDebugLog(scenarioExecutor.statusText())
    }
  }

  private fun scenarioExecutorOf(scenario: ArbigentScenario): ArbigentScenarioExecutor =
    scenarioAssignments().first { it.scenario.id == scenario.id }.scenarioExecutor

  public fun cancel() {
    scenarioAssignments().forEach { (_, scenarioExecutor) ->
      scenarioExecutor.cancel()
    }
  }

  public fun isScenariosSuccessful(scenarios: List<ArbigentScenario>): Boolean {
    return scenarios
      .map { selectedScenario ->
        scenarioAssignments().first { it.scenario.id == selectedScenario.id }.scenarioExecutor
      }
      .all { it.isSuccessful() }
  }

  public fun getResult(selectedScenarios: List<ArbigentScenario> = scenarioAssignments().map { it.scenario }): ArbigentProjectExecutionResult {
    return ArbigentProjectExecutionResult(
      selectedScenarios.map { selectedScenario ->
        scenarioAssignments().first { selectedScenario.id == it.scenario.id }.getResult()
      }
    )
  }
}

public fun ArbigentProject(
  projectFileContent: ArbigentProjectFileContent,
  aiFactory: () -> ArbigentAi,
  deviceFactory: () -> ArbigentDevice,
  appSettings: ArbigentAppSettings,
  dispatcher: CoroutineDispatcher,
): ArbigentProject {
  // One instance for every scenario. A disk cache indexes its directory in memory, so with one per
  // scenario, an entry purged by one of them would stay in the index of the others.
  val aiDecisionCache = projectFileContent.settings.cacheStrategy.aiDecisionCacheStrategy.toCache()
  return ArbigentProject(
    settings = projectFileContent.settings,
    initialScenarios = projectFileContent.scenarioContents.map {
      projectFileContent.scenarioContents.createArbigentScenario(
        projectSettings = projectFileContent.settings,
        scenario = it,
        aiFactory = aiFactory,
        deviceFactory = deviceFactory,
        aiDecisionCache = aiDecisionCache,
        appSettings = appSettings,
        fixedScenarios = projectFileContent.fixedScenarios,
        reusableScenarios = projectFileContent.reusableScenarios
      )
    },
    appSettings = appSettings,
    dispatcher = dispatcher,
  )
}

public fun ArbigentProject(
  file: File,
  aiFactory: () -> ArbigentAi,
  deviceFactory: () -> ArbigentDevice,
  appSettings: ArbigentAppSettings,
  dispatcher: CoroutineDispatcher,
): ArbigentProject {
  val projectContentFileContent = ArbigentProjectSerializer().load(file)
  return ArbigentProject(projectContentFileContent, aiFactory, deviceFactory, appSettings, dispatcher)
}

public data class ArbigentScenario(
  val id: String,
  val agentTasks: List<ArbigentAgentTask>,
  val maxRetry: Int = 0,
  val replayRecording: ArbigentReplayRecording = ArbigentReplayRecording.Never,
  val maxStepCount: Int,
  val tags: ArbigentContentTags,
  val deviceFormFactor: ArbigentScenarioDeviceFormFactor = ArbigentScenarioDeviceFormFactor.Mobile,
  // Leaf means that the scenario does not have any dependant scenarios.
  // Even if we only run leaf scenarios, we can run all scenarios.
  val isLeaf: Boolean,
  val cacheOptions: ArbigentScenarioCacheOptions? = null,
  val mcpOptions: ArbigentMcpOptions? = null,
) {
  /**
   * What the tasks of this scenario reference and the run's variables do not define.
   * [ArbigentScenarioExecutor.execute] rejects the run when this is not empty. Derived from the
   * tasks so that trimming the chain — the UI's Debug runs only the last task — also trims what
   * has to resolve.
   */
  public val unresolvedVariables: List<ArbigentUnresolvedVariable>
    get() = agentTasks.flatMap { it.unresolvedVariables }.distinct()

  /**
   * Whether running exactly [agentTasks] reads, writes and deletes replay traces. Derived rather
   * than stored, so a copy holding part of the chain decides for its own first task.
   */
  public val replayTraces: ArbigentReplayTraces
    get() = when (replayRecording) {
      ArbigentReplayRecording.Never -> ArbigentReplayTraces.NotRecorded
      ArbigentReplayRecording.Always -> ArbigentReplayTraces.Recorded
      ArbigentReplayRecording.WhenFirstTaskReplays ->
        if (agentTasks.firstOrNull()?.replay == ArbigentTaskReplay.Replayed) {
          ArbigentReplayTraces.Recorded
        } else {
          ArbigentReplayTraces.NotRecorded
        }
    }

  /**
   * How many tasks from the start are replayed: the index of the first task that runs under the
   * AI, or every task when none does. The tasks from there on run under the AI even when they
   * would replay on their own, since the screen an AI-driven task ends on need not be the one the
   * next task's recording starts from. Zero when the scenario records no traces.
   */
  public val replayedTaskCount: Int
    get() = when (replayTraces) {
      ArbigentReplayTraces.NotRecorded -> 0
      ArbigentReplayTraces.Recorded -> agentTasks
        .indexOfFirst { it.replay == ArbigentTaskReplay.AiDriven }
        .let { if (it < 0) agentTasks.size else it }
    }

  public fun goal(): String? {
    return agentTasks.lastOrNull()?.goal
  }
}

/**
 * [index] starts from 1
 */
public data class ArbigentShard(val index: Int, val total: Int) {
  init {
    require(total >= 1) { "Total shards must be at least 1" }
    require(index >= 1) { "Shard number must be at least 1" }
    require(index <= total) { "Shard number ($index) exceeds total ($total)" }
  }

  override fun toString(): String {
    if (total == 1) return ""
    return "Shard($index/$total)"
  }
}

@ArbigentInternalApi
public fun <T> List<T>.shard(
  shard: ArbigentShard
): List<T> {
  val (current, total) = shard

  if (current > total || total <= 0 || current <= 0) {
    return emptyList()
  }

  val size = this.size
  if (size == 0) return emptyList()

  val baseShardSize = size / total
  val remainder = size % total

  val shardSize = if (current <= remainder) baseShardSize + 1 else baseShardSize

  val start = if (current <= remainder) {
    (current - 1) * (baseShardSize + 1)
  } else {
    remainder * (baseShardSize + 1) + (current - 1 - remainder) * baseShardSize
  }

  if (start >= size) {
    return emptyList()
  }

  val end = start + shardSize
  val adjustedEnd = min(end, size)

  return subList(start, adjustedEnd)
}

@ArbigentInternalApi
public fun AiDecisionCacheStrategy.toCache(): ArbigentAiDecisionCache =
  when (val decisionStrategy = this) {
    is AiDecisionCacheStrategy.Disabled -> {
      ArbigentAiDecisionCache.Disabled
    }

    is AiDecisionCacheStrategy.InMemory -> {
      ArbigentAiDecisionCache.Memory.create(
        decisionStrategy.maxCacheSize,
        decisionStrategy.expireAfterWriteMs.milliseconds
      )
    }

    is AiDecisionCacheStrategy.Disk -> {
      ArbigentAiDecisionCache.Disk.create(
        maxSize = decisionStrategy.maxCacheSize
      )
    }
  }
