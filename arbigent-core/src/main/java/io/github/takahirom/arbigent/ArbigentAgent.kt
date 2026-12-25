package io.github.takahirom.arbigent

import io.github.takahirom.arbigent.result.ArbigentStepSource

import com.mayakapps.kache.JavaFileKache
import com.mayakapps.kache.KacheStrategy
import io.github.takahirom.arbigent.ArbigentAgent.*
import io.github.takahirom.arbigent.result.ArbigentAgentResult
import io.github.takahirom.arbigent.result.ArbigentScenarioDeviceFormFactor
import io.grpc.StatusRuntimeException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.serialization.json.Json
import maestro.MaestroException
import maestro.orchestra.*
import maestro.orchestra.yaml.MaestroFlowParser
import org.mobilenativefoundation.store.cache5.CacheBuilder
import java.io.File
import java.io.FileNotFoundException
import javax.imageio.ImageIO
import kotlin.io.path.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

public class ArbigentAgent internal constructor(
  agentConfig: AgentConfig,
  // Required (no default): the scenario executor threads its own dispatcher in, which ultimately
  // originates at the application composition root. Keeping it mandatory means the compiler rejects
  // any construction path that forgets to propagate it, so there is no silent fallback.
  dispatcher: CoroutineDispatcher,
  // Required (no default), for the same reason as dispatcher: a forgotten trace would silently
  // degrade to normal execution, and the failed attempt would then purge the AI-decision cache as
  // if it were an ordinary failure. Null means normal AI-driven execution.
  private val replayTrace: ArbigentReplayTrace?,
  // The trace of the task replayed just before this one, so this task's first step can tell where
  // the recording had focus before it. Answers null for the first task of a scenario, and for a
  // previous task that fell back: the recorded focus is used to rule out the screen that task left
  // behind, and once it stopped following its recording that screen is not the one described.
  private val previousTaskReplayTrace: () -> ArbigentReplayTrace? = { null },
  // False for the agent that replaces a task which fell back from replay: that task's initializers
  // already ran for the replay attempt, and running them again would undo the device state the
  // replayed actions produced, which is exactly what the replacement carries on from.
  private val runInitializers: Boolean = true,
  private val precedingSteps: List<ArbigentContextHolder.Step> = emptyList(),
) {
  private val attemptMode: ArbigentAttemptMode = if (replayTrace != null) {
    ArbigentAttemptMode.ReplayWithFallback
  } else {
    ArbigentAttemptMode.Normal
  }

  private val ai by lazy { agentConfig.aiFactory() }
  public val device: ArbigentDevice by lazy { agentConfig.deviceFactory() }
  private val interceptors: List<ArbigentInterceptor> = agentConfig.interceptors
  private val deviceFormFactor = agentConfig.deviceFormFactor
  private val prompt = agentConfig.prompt
  private val aiOptions = agentConfig.aiOptions
  private val appSettings = agentConfig.appSettings

  private val executeInterceptors: List<ArbigentExecutionInterceptor> = interceptors
    .filterIsInstance<ArbigentExecutionInterceptor>()

  private val executeChain: suspend (ExecuteInput) -> ExecutionResult = { input ->
    var chain: suspend (ExecuteInput) -> ExecutionResult = { executeInput ->
      executeDefault(executeInput, precedingSteps)
    }
    executeInterceptors.reversed().forEach { interceptor ->
      val previousChain = chain
      chain = { currentInput ->
        interceptor.intercept(currentInput) { previousChain(it) }
      }
    }
    chain(input)
  }


  private val initializerInterceptors: List<ArbigentInitializerInterceptor> = interceptors
    .filterIsInstance<ArbigentInitializerInterceptor>()
  private val initializerChain: (ArbigentDevice) -> Unit = initializerInterceptors.foldRight(
    { device: ArbigentDevice ->
      // do nothing
    },
    { interceptor, acc ->
      { device ->
        interceptor.intercept(device) { d -> acc(d) }
      }
    }
  )
  // Whether this agent's initializers got through. A task whose initializer failed left the device
  // wherever the failure did, so there is nothing for a replacement agent to carry on from.
  internal var initializerCompleted: Boolean = false
    private set

  private val stepInterceptors: List<ArbigentStepInterceptor> = buildList {
    if (replayTrace != null) {
      add(
        ArbigentReplayPacingStepInterceptor(
          trace = replayTrace,
          previousTaskTrace = previousTaskReplayTrace,
          runsInitializers = runInitializers && initializerInterceptors.isNotEmpty(),
        ),
      )
    }
    addAll(interceptors.filterIsInstance<ArbigentStepInterceptor>())
  }
  private val stepChain: suspend (StepInput) -> StepResult = { input ->
    var chain: suspend (StepInput) -> StepResult = { stepInput -> step(stepInput) }
    stepInterceptors.reversed().forEach { interceptor ->
      val previousChain = chain
      chain = { currentInput ->
        interceptor.intercept(currentInput) { previousChain(it) }
      }
    }
    chain(input)
  }

  private val decisionInterceptors: List<ArbigentDecisionInterceptor> = buildList {
    if (replayTrace != null) {
      add(ArbigentReplayDecisionInterceptor(replayTrace))
    }
    addAll(interceptors.filterIsInstance<ArbigentDecisionInterceptor>())
  }
  private val decisionChain: suspend (ArbigentAi.DecisionInput) -> ArbigentAi.DecisionOutput = { input ->
    var chain: suspend (ArbigentAi.DecisionInput) -> ArbigentAi.DecisionOutput = { decisionInput ->
      ArbigentGlobalStatus.onAi {
        ai.decideAgentActions(decisionInput)
      }
    }
    decisionInterceptors.reversed().forEach { interceptor ->
      val previousChain = chain
      chain = { currentInput ->
        interceptor.intercept(currentInput) { previousChain(it) }
      }
    }
    chain(input)
  }


  private val imageAssertionInterceptors: List<ArbigentImageAssertionInterceptor> = interceptors
    .filterIsInstance<ArbigentImageAssertionInterceptor>()
  private val imageAssertionChain: (ArbigentAi.ImageAssertionInput) -> ArbigentAi.ImageAssertionOutput =
    imageAssertionInterceptors.foldRight(
      { input: ArbigentAi.ImageAssertionInput ->
        val assertions = input.assertions
        if (assertions.isEmpty()) {
          return@foldRight ArbigentAi.ImageAssertionOutput(emptyList())
        }
        ArbigentGlobalStatus.onImageAssertion(assertions.assertionPromptSummary()) {
          input.ai.assertImage(input)
        }
      },
      { interceptor, acc ->
        { input ->
          interceptor.intercept(
            imageAssertionInput = input,
            chain = { imageAssertionInput -> acc(imageAssertionInput) }
          )
        }
      }
    )
  private val executeActionsInterceptors: List<ArbigentExecuteActionsInterceptor> = interceptors
    .filterIsInstance<ArbigentExecuteActionsInterceptor>()
  private val executeActionChain: suspend (ExecuteActionsInput) -> ExecuteActionsOutput = { input ->
    var chain: suspend (ExecuteActionsInput) -> ExecuteActionsOutput = { executeActions(input) }
    executeActionsInterceptors.reversed().forEach { interceptor ->
      val previousChain = chain
      chain = { currentInput ->
        interceptor.intercept(currentInput) { previousChain(it) }
      }
    }
    chain(input)
  }
  
  private val coroutineScope =
    CoroutineScope(dispatcher + SupervisorJob())
  private var job: Job? = null
  private val arbigentContextHistoryStateFlow: MutableStateFlow<List<ArbigentContextHolder>> =
    MutableStateFlow(listOf())
  public val latestArbigentContextFlow: Flow<ArbigentContextHolder?> =
    arbigentContextHistoryStateFlow
      .map { it.lastOrNull() }
      .shareIn(coroutineScope, SharingStarted.WhileSubscribed(), 1)

  public fun latestArbigentContext(): ArbigentContextHolder? =
    arbigentContextHistoryStateFlow.value.lastOrNull()

  private val arbigentContextHolderStateFlow: MutableStateFlow<ArbigentContextHolder?> =
    MutableStateFlow(null)
  private val _isRunningStateFlow: MutableStateFlow<Boolean> = MutableStateFlow(false)
  public val isRunningFlow: StateFlow<Boolean> = _isRunningStateFlow.asStateFlow()
  public fun isRunning(): Boolean = _isRunningStateFlow.value
  private val currentGoalStateFlow = MutableStateFlow<String?>(null)

  @OptIn(ExperimentalCoroutinesApi::class)
  public val isGoalAchievedFlow: Flow<Boolean> = arbigentContextHolderStateFlow
    .flatMapLatest {
      it?.stepsFlow ?: flowOf()
    }
    .map { steps: List<ArbigentContextHolder.Step> ->
      steps.any { it.agentAction is GoalAchievedAgentAction }
    }
    .shareIn(coroutineScope, SharingStarted.WhileSubscribed(), 1)

  public fun isGoalAchieved(): Boolean = arbigentContextHolderStateFlow
    .value
    ?.steps()
    ?.any { it.agentAction is GoalAchievedAgentAction }
    ?: false

  public suspend fun execute(
    agentTask: ArbigentAgentTask,
    mcpClient: MCPClient
  ) {
    val baseActionTypes = when (agentTask.deviceFormFactor) {
      ArbigentScenarioDeviceFormFactor.Mobile -> defaultAgentActionTypesForVisualMode()
      ArbigentScenarioDeviceFormFactor.Tv -> defaultAgentActionTypesForTvForVisualMode()
      else -> throw IllegalArgumentException("Unsupported device form factor: ${agentTask.deviceFormFactor}")
    }

    val actionTypes = mergeAdditionalActions(baseActionTypes, agentTask.additionalActions, agentTask.deviceFormFactor)

    execute(
      scenarioId = agentTask.scenarioId,
      goal = agentTask.goal,
      maxStep = agentTask.maxStep,
      mcpClient = mcpClient,
      mcpOptions = agentTask.mcpOptions,
      agentActionTypes = actionTypes
    )
  }

  public suspend fun execute(
    scenarioId: String,
    goal: String,
    maxStep: Int = 10,
    agentActionTypes: List<AgentActionType> = defaultAgentActionTypesForVisualMode(),
    mcpClient: MCPClient,
    mcpOptions: ArbigentMcpOptions? = null
  ) {
    // Always resolve, even with no variables configured: that is also what turns the documented
    // `\{{name}}` escape into the literal `{{name}}` the goal asked for.
    val resolvedGoal = GoalVariableResolver.resolve(goal, appSettings?.variables)
    
    val executeInput = ExecuteInput(
      scenarioId = scenarioId,
      goal = resolvedGoal,
      maxStep = maxStep,
      agentActionTypes = agentActionTypes,
      deviceFormFactor = deviceFormFactor,
      prompt = prompt,
      device = device,
      ai = ai,
      aiOptions = aiOptions,
      attemptMode = attemptMode,
      createContextHolder = { g, m ->
        ArbigentContextHolder(
          g,
          m,
          userPromptTemplate = UserPromptTemplate(prompt.userPromptTemplate)
        )
      },
      addContextHolder = { holder ->
        arbigentContextHolderStateFlow.value = holder
        arbigentContextHistoryStateFlow.value += holder
      },
      updateIsRunning = { value -> _isRunningStateFlow.value = value },
      updateCurrentGoal = { value -> currentGoalStateFlow.value = value },
      initializerChain = initializerChain,
      runInitializers = runInitializers,
      updateInitializerCompleted = { value -> initializerCompleted = value },
      stepChain = stepChain,
      decisionChain = decisionChain,
      imageAssertionChain = imageAssertionChain,
      executeActionChain = executeActionChain,
      mcpClient = mcpClient,
      mcpOptions = mcpOptions,
    )

    when (executeChain(executeInput)) {
      ExecutionResult.Success -> arbigentInfoLog("🟢 ${executeInput.scenarioId}: Execution succeeded.")
      is ExecutionResult.Failed -> arbigentInfoLog("🔴 ${executeInput.scenarioId}: Execution failed.")
      is ExecutionResult.Cancelled -> arbigentInfoLog("🟡 ${executeInput.scenarioId}: Execution cancelled.")
    }
  }

  public data class ExecuteInput(
    val scenarioId: String,
    val goal: String,
    val maxStep: Int,
    val agentActionTypes: List<AgentActionType>,
    val deviceFormFactor: ArbigentScenarioDeviceFormFactor,
    val prompt: ArbigentPrompt,
    val device: ArbigentDevice,
    val ai: ArbigentAi,
    val aiOptions: ArbigentAiOptions?,
    val attemptMode: ArbigentAttemptMode,
    val cacheOptions: ArbigentScenarioCacheOptions = ArbigentScenarioCacheOptions(),
    val createContextHolder: (String, Int) -> ArbigentContextHolder,
    val addContextHolder: (ArbigentContextHolder) -> Unit,
    val updateIsRunning: (Boolean) -> Unit,
    val updateCurrentGoal: (String?) -> Unit,
    val initializerChain: (ArbigentDevice) -> Unit,
    val stepChain: suspend (StepInput) -> StepResult,
    val decisionChain: suspend (ArbigentAi.DecisionInput) -> ArbigentAi.DecisionOutput,
    val imageAssertionChain: (ArbigentAi.ImageAssertionInput) -> ArbigentAi.ImageAssertionOutput,
    val executeActionChain: suspend (ExecuteActionsInput) -> ExecuteActionsOutput,
    val mcpClient: MCPClient? = null,
    val mcpOptions: ArbigentMcpOptions? = null,
    val runInitializers: Boolean = true,
    val updateInitializerCompleted: (Boolean) -> Unit = {},
  )

  public sealed interface ExecutionResult {
    public object Success : ExecutionResult
    public data class Failed(val contextHolder: ArbigentContextHolder?) : ExecutionResult
    public data class Cancelled(val contextHolder: ArbigentContextHolder?) : ExecutionResult
  }

  public data class StepInput(
    val arbigentContextHolder: ArbigentContextHolder,
    val agentActionTypes: List<AgentActionType>,
    val device: ArbigentDevice,
    val deviceFormFactor: ArbigentScenarioDeviceFormFactor,
    val ai: ArbigentAi,
    val decisionChain: suspend (ArbigentAi.DecisionInput) -> ArbigentAi.DecisionOutput,
    val imageAssertionChain: (ArbigentAi.ImageAssertionInput) -> ArbigentAi.ImageAssertionOutput,
    val executeActionChain: suspend (ExecuteActionsInput) -> ExecuteActionsOutput,
    val prompt: ArbigentPrompt,
    val aiOptions: ArbigentAiOptions?,
    val cacheOptions: ArbigentScenarioCacheOptions = ArbigentScenarioCacheOptions(),
    val attemptMode: ArbigentAttemptMode,
    val mcpClient: MCPClient? = null,
    val mcpOptions: ArbigentMcpOptions? = null,
    val screenHistory: ArbigentScreenHistory = ArbigentScreenHistory(),
  )

  public sealed interface StepResult {
    public object GoalAchieved : StepResult
    public object Failed : StepResult
    public object Continue : StepResult
  }

  public data class ExecuteActionsInput(
    val stepId: String,
    val decisionOutput: ArbigentAi.DecisionOutput,
    val arbigentContextHolder: ArbigentContextHolder,
    val screenshotFilePath: String,
    val device: ArbigentDevice,
    val cacheKey: String,
    val elements: ArbigentElementList,
    val mcpClient: MCPClient? = null,
  )

  public class ExecuteActionsOutput


  public fun cancel() {
    job?.cancel()
    _isRunningStateFlow.value = false
  }

  public fun getResult(): ArbigentAgentResult {
    val context = latestArbigentContext()
    return ArbigentAgentResult(
      goal = context?.goal ?: "",
      maxStep = context?.maxStep ?: 10,
      startTimestamp = context?.startTimestamp,
      endTimestamp = context?.steps()?.lastOrNull()?.timestamp,
      deviceName = device.deviceName(),
      deviceFormFactor = deviceFormFactor,
      isGoalAchieved = isGoalAchieved(),
      steps = context?.steps()?.map {
        it.getResult()
      } ?: emptyList(),
    )
  }
  
}

public class AgentConfig(
  internal val interceptors: List<ArbigentInterceptor>,
  internal val aiFactory: () -> ArbigentAi,
  internal val deviceFactory: () -> ArbigentDevice,
  internal val deviceFormFactor: ArbigentScenarioDeviceFormFactor,
  internal val prompt: ArbigentPrompt,
  internal val aiOptions: ArbigentAiOptions?,
  internal val appSettings: ArbigentAppSettings?,
) {
  internal fun resolveGoal(goal: String): String =
    GoalVariableResolver.resolve(goal, appSettings?.variables)

  public class Builder {
    private val interceptors = mutableListOf<ArbigentInterceptor>()
    private var deviceFactory: (() -> ArbigentDevice)? = null
    private var aiFactory: (() -> ArbigentAi)? = null
    private var deviceFormFactor: ArbigentScenarioDeviceFormFactor =
      ArbigentScenarioDeviceFormFactor.Mobile
    private var prompt: ArbigentPrompt = ArbigentPrompt()
    private var aiOptions: ArbigentAiOptions? = null
    private var mcpClient: MCPClient? = null
    private var appSettings: ArbigentAppSettings? = null

    public fun addInterceptor(interceptor: ArbigentInterceptor) {
      interceptors.add(0, interceptor)
    }

    public fun deviceFactory(deviceFactory: () -> ArbigentDevice) {
      this.deviceFactory = deviceFactory
    }

    public fun aiFactory(aiFactory: () -> ArbigentAi) {
      this.aiFactory = aiFactory
    }

    public fun deviceFormFactor(deviceFormFactor: ArbigentScenarioDeviceFormFactor) {
      this.deviceFormFactor = deviceFormFactor
    }

    public fun prompt(prompt: ArbigentPrompt) {
      this.prompt = prompt
    }

    public fun aiOptions(aiOptions: ArbigentAiOptions?) {
      this.aiOptions = aiOptions
    }

    public fun mcpClient(mcpClient: MCPClient?) {
      this.mcpClient = mcpClient
    }

    public fun appSettings(appSettings: ArbigentAppSettings?) {
      this.appSettings = appSettings
    }

    public fun build(): AgentConfig {
      return AgentConfig(
        interceptors = interceptors,
        aiFactory = aiFactory!!,
        deviceFactory = deviceFactory!!,
        deviceFormFactor = deviceFormFactor,
        prompt = prompt,
        aiOptions = aiOptions,
        appSettings = appSettings,
      )
    }
  }

  public fun toBuilder(): Builder {
    val builder = Builder()
    interceptors.forEach {
      builder.addInterceptor(it)
    }
    builder.deviceFactory(deviceFactory)
    builder.aiFactory(aiFactory)
    builder.aiOptions(aiOptions)
    builder.appSettings(appSettings)
    return builder
  }
}

public fun AgentConfig(block: AgentConfig.Builder.() -> Unit = {}): AgentConfig {
  val builder = AgentConfig.Builder()
  builder.block()
  return builder.build()
}

public fun AgentConfigBuilder(block: AgentConfig.Builder.() -> Unit): AgentConfig.Builder {
  val builder = AgentConfig.Builder()
  builder.block()
  return builder
}

public sealed interface ArbigentAiDecisionCache {
  public sealed interface Enabled : ArbigentAiDecisionCache {
    public suspend fun get(key: String): ArbigentAi.DecisionOutput?
    public suspend fun set(key: String, value: ArbigentAi.DecisionOutput)
    public suspend fun remove(key: String)
  }

  // FileCache
  public class Disk private constructor(
    private val cache: JavaFileKache
  ) : Enabled {
    private val json: Json = Json {
      ignoreUnknownKeys = true
      useArrayPolymorphism = true
    }

    public override suspend fun get(key: String): ArbigentAi.DecisionOutput? {
      val file = cache.get(key)
      arbigentInfoLog("AI-decision cache get with key: $key")
      if (file == null) {
        arbigentInfoLog("AI-decision cache miss with key: $key due to cache miss")
        return null
      }
      val text = try {
        // Not checked beforehand: another cache on this directory can delete the file at any time.
        file.readText()
      } catch (e: FileNotFoundException) {
        arbigentInfoLog("AI-decision cache miss with key: $key due to file not found")
        removeEntry(key, file)
        return null
      }
      if (text.isEmpty()) {
        // What an interrupted removeEntry leaves. No decision is stored as an empty file.
        arbigentInfoLog("AI-decision cache miss with key: $key due to empty file")
        cache.remove(key)
        return null
      }
      return json.decodeFromString<ArbigentAi.DecisionOutput>(text)
    }

    public override suspend fun set(key: String, value: ArbigentAi.DecisionOutput) {
      arbigentInfoLog("AI-decision cache put with key: $key")
      cache.put(key, { file ->
        // Kache creates the directory only when it opens, and it can be cleared after that.
        file.parentFile.mkdirs()
        file.writeText(
          json.encodeToString(
            value
          )
        )
        true
      })
    }

    public override suspend fun remove(key: String) {
      arbigentInfoLog("AI-decision cache remove with key: $key")
      removeEntry(key, cache.getIfAvailable(key))
    }

    /**
     * Another process, or someone clearing the directory, can delete a file this cache still
     * indexes. Kache reads the size of the file while removing its entry and throws when there is
     * none, before it records the removal, which makes the next run discard the whole cache. An
     * empty file in its place lets the removal finish.
     */
    private suspend fun removeEntry(key: String, file: File?) {
      if (file != null && !file.exists()) {
        arbigentInfoLog("AI-decision cache file is already gone for key: $key")
        file.parentFile.mkdirs()
        file.createNewFile()
      }
      cache.remove(key)
    }

    public companion object {
      public fun create(
        maxSize: Long = 500 * 1024 * 1024, // 500MB
      ): Disk {
        return runBlocking {
          try {
            ArbigentFiles.cacheDir.mkdirs()
            val cache = JavaFileKache(directory = ArbigentFiles.cacheDir, maxSize = maxSize) {
              strategy = KacheStrategy.LRU
              this.maxSize = maxSize
            }
            Disk(cache)
          } catch (e: Exception) {
            errorHandler.invoke(e)
            arbigentErrorLog("Failed to create AI-decision cache: $e. Recovering...")
            ArbigentFiles.cacheDir.deleteRecursively()
            ArbigentFiles.cacheDir.mkdirs()
            val cache = JavaFileKache(directory = ArbigentFiles.cacheDir, maxSize = maxSize) {
              strategy = KacheStrategy.LRU
              this.maxSize = maxSize
            }
            Disk(cache)
          }
        }
      }
    }
  }

  public class Memory private constructor(
    private val cache: org.mobilenativefoundation.store.cache5.Cache<String, String>
  ) : Enabled {
    private val json: Json = Json {
      ignoreUnknownKeys = true
      useArrayPolymorphism = true
    }
    // This feature is experimental so we are logging the cache operations.

    public override suspend fun get(key: String): ArbigentAi.DecisionOutput? {
      val cache = cache.getIfPresent(key)
      arbigentInfoLog("AI-decision cache get with key: $key")
      if (cache == null) {
        arbigentInfoLog("AI-decision cache miss with key: $key")
        return null
      }
      return json.decodeFromString(cache)
    }

    public override suspend fun set(key: String, value: ArbigentAi.DecisionOutput) {
      arbigentInfoLog("AI-decision cache put with key: $key")
      cache.put(key, json.encodeToString(value))
    }

    public override suspend fun remove(key: String) {
      arbigentInfoLog("AI-decision cache remove with key: $key")
      cache.invalidate(key)
    }

    public companion object {
      public fun create(
        maxSize: Long = 100,
        expireAfterAccess: Duration = 24.hours
      ): Memory {
        val cache = CacheBuilder<String, String>()
          .maximumSize(maxSize)
          .expireAfterAccess(expireAfterAccess)
          .build()

        return Memory(cache)
      }
    }
  }

  public object Disabled : ArbigentAiDecisionCache
}

internal class ArbigentDecisionCacheInterceptor(
  private val aiDecisionCache: ArbigentAiDecisionCache.Enabled,
  private val cacheOptions: ArbigentScenarioCacheOptions,
) : ArbigentDecisionInterceptor, ArbigentExecutionInterceptor {
  override suspend fun intercept(
    decisionInput: ArbigentAi.DecisionInput,
    chain: ArbigentDecisionInterceptor.Chain,
  ): ArbigentAi.DecisionOutput {
    if (!cacheOptions.forceCacheDisabled) {
      val cached = aiDecisionCache.get(decisionInput.cacheKey)
      if (cached != null && !cached.isAllowedBy(decisionInput)) {
        arbigentInfoLog("AI-decision cache miss because this scenario does not allow the cached action")
      } else if (cached != null) {
        arbigentInfoLog("AI-decision cache hit with view tree and prompt")
        return cached.copy(
          step = cached.step.copy(
            timestamp = TimeProvider.get().currentTimeMillis(),
            screenshotFilePath = decisionInput.screenshotFilePath,
          )
        )
      }
      arbigentDebugLog("AI-decision cache miss with view tree and prompt")
      val output = chain.proceed(decisionInput)
      aiDecisionCache.set(
        decisionInput.cacheKey,
        output.copy(
          step = output.step.copy(stepSource = ArbigentStepSource.Cache)
        ),
      )
      return output
    }
    return chain.proceed(decisionInput)
  }

  override suspend fun intercept(
    executeInput: ExecuteInput,
    chain: ArbigentExecutionInterceptor.Chain,
  ): ExecutionResult {
    val output = chain.proceed(executeInput)
    if (executeInput.attemptMode == ArbigentAttemptMode.Normal) {
      when (output) {
        is ExecutionResult.Failed -> purge(output.contextHolder)
        is ExecutionResult.Cancelled -> purge(output.contextHolder)
        ExecutionResult.Success -> Unit
      }
    }
    return output
  }

  /**
   * The key does not tell which actions and MCP tools a scenario allows, and only the answer of the
   * AI is checked against them. So a decision cached by a scenario that allows more is checked here.
   */
  private fun ArbigentAi.DecisionOutput.isAllowedBy(decisionInput: ArbigentAi.DecisionInput): Boolean =
    agentActions.all { action ->
      if (action is ExecuteMcpToolAgentAction) {
        decisionInput.mcpTools.orEmpty().any {
          it.serverName == action.tool.serverName && it.name == action.tool.name
        }
      } else {
        decisionInput.agentActionTypes.any { it.actionName == action.actionName }
      }
    }

  private suspend fun purge(contextHolder: ArbigentContextHolder?) {
    // It stored nothing, so what is there belongs to other scenarios.
    if (cacheOptions.forceCacheDisabled) return
    contextHolder?.steps()?.forEach { step ->
      try {
        aiDecisionCache.remove(step.cacheKey)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        // The attempt already has its result. Throwing here would replace it and end the scenario
        // with its retries unused, which costs more than a leftover entry a retry might read.
        arbigentErrorLog("Failed to purge AI-decision cache with key: ${step.cacheKey}: $e")
      }
    }
  }
}

public fun AgentConfigBuilder(
  prompt: ArbigentPrompt,
  scenarioType: ArbigentScenarioType,
  deviceFormFactor: ArbigentScenarioDeviceFormFactor,
  initializationMethods: List<ArbigentScenarioContent.InitializationMethod>,
  imageAssertions: ArbigentImageAssertions,
  aiDecisionCache: ArbigentAiDecisionCache = ArbigentAiDecisionCache.Disabled,
  cacheOptions: ArbigentScenarioCacheOptions,
  mcpClient: MCPClient? = null,
  fixedScenarios: List<FixedScenario> = emptyList(),
  appSettings: ArbigentAppSettings? = null,
): AgentConfig.Builder = AgentConfigBuilder {
  deviceFormFactor(deviceFormFactor)
  prompt(prompt)
  mcpClient(mcpClient)
  appSettings(appSettings)
  // Add basic decision interceptor
  addInterceptor(object : ArbigentDecisionInterceptor {
    override suspend fun intercept(
      decisionInput: ArbigentAi.DecisionInput,
      chain: ArbigentDecisionInterceptor.Chain
    ): ArbigentAi.DecisionOutput = chain.proceed(decisionInput)
  })
  initializationMethods.reversed().forEach { initializeMethod ->
    when (initializeMethod) {
      is ArbigentScenarioContent.InitializationMethod.Back -> {
        addInterceptor(object : ArbigentInitializerInterceptor {
          override fun intercept(
            device: ArbigentDevice,
            chain: ArbigentInitializerInterceptor.Chain
          ) {
            repeat(initializeMethod.times) {
              try {
                device.executeActions(
                  actions = listOf(
                    MaestroCommand(
                      backPressCommand = BackPressCommand()
                    )
                  ),
                )
              } catch (e: Exception) {
                arbigentDebugLog("Failed to back press: $e")
              }
            }
            chain.proceed(device)
          }
        })
      }

      is ArbigentScenarioContent.InitializationMethod.Wait -> {
        addInterceptor(object : ArbigentInitializerInterceptor {
          override fun intercept(
            device: ArbigentDevice,
            chain: ArbigentInitializerInterceptor.Chain
          ) {
            try {
              Thread.sleep(initializeMethod.durationMs)
            } catch (e: Exception) {
              arbigentDebugLog("Failed to wait: $e")
            }
            chain.proceed(device)
          }
        })
      }

      ArbigentScenarioContent.InitializationMethod.Noop -> {
      }

      is ArbigentScenarioContent.InitializationMethod.LaunchApp -> {
        addInterceptor(object : ArbigentInitializerInterceptor {
          override fun intercept(
            device: ArbigentDevice,
            chain: ArbigentInitializerInterceptor.Chain
          ) {
            val packageName = InitializationVariableResolver.resolve(
              initializeMethod.packageName, appSettings?.variables, "LaunchApp", "packageName"
            )
            device.executeActions(
              listOf(
                MaestroCommand(
                  launchAppCommand = LaunchAppCommand(
                    appId = packageName,
                    launchArguments = initializeMethod.launchArguments.mapValues { (name, value) ->
                      when (value) {
                        is ArbigentScenarioContent.InitializationMethod.LaunchApp.ArgumentValue.StringVal ->
                          InitializationVariableResolver.resolve(
                            value.value, appSettings?.variables, "LaunchApp", "launchArguments.$name"
                          )
                        else -> value.value
                      }
                    }
                  )
                )
              )
            )
            device.waitForAppToSettle(packageName)
            chain.proceed(device)
          }
        })
      }

      is ArbigentScenarioContent.InitializationMethod.CleanupData -> {
        addInterceptor(object : ArbigentInitializerInterceptor {
          override fun intercept(
            device: ArbigentDevice,
            chain: ArbigentInitializerInterceptor.Chain
          ) {
            val packageName = InitializationVariableResolver.resolve(
              initializeMethod.packageName, appSettings?.variables, "CleanupData", "packageName"
            )
            device.executeActions(
              listOf(
                MaestroCommand(
                  clearStateCommand = ClearStateCommand(
                    appId = packageName
                  )
                )
              )
            )
            chain.proceed(device)
          }
        })
      }

      is ArbigentScenarioContent.InitializationMethod.OpenLink -> {
        addInterceptor(object : ArbigentInitializerInterceptor {
          override fun intercept(
            device: ArbigentDevice,
            chain: ArbigentInitializerInterceptor.Chain
          ) {
            val link = InitializationVariableResolver.resolve(
              initializeMethod.link, appSettings?.variables, "OpenLink", "link"
            )
            device.executeActions(
              listOf(
                MaestroCommand(
                  openLinkCommand = OpenLinkCommand(
                    link = link
                  )
                )
              )
            )
            chain.proceed(device)
          }
        })
      }

      is ArbigentScenarioContent.InitializationMethod.MaestroYaml -> {
        addInterceptor(object : ArbigentInitializerInterceptor {
          override fun intercept(
            device: ArbigentDevice,
            chain: ArbigentInitializerInterceptor.Chain
          ) {
            // Prefer inline yamlContent (set when {{inputs.*}} were substituted for a reusable
            // scenario), otherwise look up the YAML content from the fixed scenarios.
            val yamlText = initializeMethod.yamlContent
              ?: fixedScenarios.find { it.id == initializeMethod.scenarioId }?.yamlText
            if (yamlText == null) {
              arbigentErrorLog("Fixed scenario with id ${initializeMethod.scenarioId} not found")
              chain.proceed(device)
              return
            }
            device.executeActions(
              MaestroFlowParser.parseFlow(
                flowPath = Path(ArbigentFiles.parentDir),
                flow = yamlText
              )
            )
            arbigentDebugLog("Executing Maestro YAML for scenario: ${initializeMethod.scenarioId}")
            chain.proceed(device)
          }
        })
      }
    }
  }
  // Add cache control interceptor
  if (aiDecisionCache is ArbigentAiDecisionCache.Enabled) {
    addInterceptor(ArbigentDecisionCacheInterceptor(aiDecisionCache, cacheOptions))
  }
  if (imageAssertions.assertions.isNotEmpty()) {
    addInterceptor(object : ArbigentImageAssertionInterceptor {
      override fun intercept(
        imageAssertionInput: ArbigentAi.ImageAssertionInput,
        chain: ArbigentImageAssertionInterceptor.Chain
      ): ArbigentAi.ImageAssertionOutput {
        val output = chain.proceed(
          imageAssertionInput.copy(
            screenshotFilePaths = assertionScreenshotFilePaths(
              currentScreenshotFilePath = imageAssertionInput.screenshotFilePaths.first(),
              previousScreenshotFilePaths = imageAssertionInput.arbigentContextHolder.steps()
                .reversed()
                .map { it.screenshotFilePath }
                .distinct(),
              historyCount = imageAssertions.historyCount,
              captureAdditionalScreenshot = imageAssertionInput.captureAdditionalScreenshot,
            ),
            assertions = imageAssertionInput.assertions + imageAssertions
          )
        )
        return output
      }
    })
  }

  if (scenarioType.isExecution()) {
    addInterceptor(object : ArbigentDecisionInterceptor {
      override suspend fun intercept(
        decisionInput: ArbigentAi.DecisionInput,
        chain: ArbigentDecisionInterceptor.Chain
      ): ArbigentAi.DecisionOutput {
        return ArbigentAi.DecisionOutput(
          agentActions = listOf(
            GoalAchievedAgentAction()
          ),
          step = ArbigentContextHolder.Step(
            stepId = decisionInput.stepId,
            agentAction = GoalAchievedAgentAction(),
            screenshotFilePath = decisionInput.screenshotFilePath,
            cacheKey = decisionInput.cacheKey
          )
        )
      }
    })
  }
}

public interface ArbigentInterceptor

public interface ArbigentInitializerInterceptor : ArbigentInterceptor {
  public fun intercept(device: ArbigentDevice, chain: Chain)

  public fun interface Chain {
    public fun proceed(device: ArbigentDevice)
  }
}

public interface ArbigentDecisionInterceptor : ArbigentInterceptor {
  public suspend fun intercept(
    decisionInput: ArbigentAi.DecisionInput,
    chain: Chain
  ): ArbigentAi.DecisionOutput

  public fun interface Chain {
    public suspend fun proceed(decisionInput: ArbigentAi.DecisionInput): ArbigentAi.DecisionOutput
  }
}

public interface ArbigentImageAssertionInterceptor : ArbigentInterceptor {
  public fun intercept(
    imageAssertionInput: ArbigentAi.ImageAssertionInput,
    chain: Chain
  ): ArbigentAi.ImageAssertionOutput

  public fun interface Chain {
    public fun proceed(imageAssertionInput: ArbigentAi.ImageAssertionInput): ArbigentAi.ImageAssertionOutput
  }
}

public interface ArbigentExecuteActionsInterceptor : ArbigentInterceptor {
  public suspend fun intercept(
    executeActionsInput: ExecuteActionsInput,
    chain: Chain
  ): ExecuteActionsOutput

  public fun interface Chain {
    public suspend fun proceed(executeActionsInput: ExecuteActionsInput): ExecuteActionsOutput
  }
}

public interface ArbigentExecutionInterceptor : ArbigentInterceptor {
  public suspend fun intercept(
    executeInput: ExecuteInput,
    chain: Chain
  ): ExecutionResult

  public fun interface Chain {
    public suspend fun proceed(executeInput: ExecuteInput): ExecutionResult
  }
}

public interface ArbigentStepInterceptor : ArbigentInterceptor {
  public suspend fun intercept(stepInput: StepInput, chain: Chain): StepResult
  public fun interface Chain {
    public suspend fun proceed(stepInput: StepInput): StepResult
  }
}


private fun takeScreenshot(device: ArbigentDevice, id: String) {
  for (it in 0..2) {
    try {
      device.executeActions(
        actions = listOf(
          MaestroCommand(
            takeScreenshotCommand = TakeScreenshotCommand(id)
          ),
        ),
      )
      break
    } catch (e: StatusRuntimeException) {
      arbigentDebugLog("Failed to take screenshot: $e retry:$it")
      Thread.sleep(1000)
    }
  }
}

private fun convertScreenshot(
  originalScreenshotFilePath: String,
  id: String,
  imageFormat: ImageFormat,
): String {
  if (imageFormat == ImageFormat.PNG) {
    return originalScreenshotFilePath
  }
  val convertedScreenshotFilePath =
    ArbigentFiles.screenshotsDir.absolutePath + File.separator + "$id.webp"
  val originalFile = File(originalScreenshotFilePath)
  val originalImage = ImageIO.read(originalFile)
  ArbigentImageEncoder.saveImage(
    originalImage,
    convertedScreenshotFilePath,
    ImageFormat.WEBP
  )
  originalFile.delete()
  originalImage.flush()
  return convertedScreenshotFilePath
}

/**
 * Takes one more screenshot of the same screen after [ADDITIONAL_SCREENSHOT_WAIT_MILLIS], so an
 * assertion about what changes between images has a second frame to look at. Returns null when the
 * screenshot could not be taken; the assertion then runs on what it already has.
 */
private fun captureAdditionalScreenshot(
  device: ArbigentDevice,
  stepId: String,
  sequence: Int,
  imageFormat: ImageFormat,
): String? {
  val id = "$stepId-history-$sequence"
  Thread.sleep(ADDITIONAL_SCREENSHOT_WAIT_MILLIS)
  takeScreenshot(device, id)
  val originalScreenshotFilePath =
    ArbigentFiles.screenshotsDir.absolutePath + File.separator + "$id.png"
  if (!File(originalScreenshotFilePath).exists()) {
    arbigentErrorLog("Failed to take an additional screenshot for the image assertion history.")
    return null
  }
  return convertScreenshot(originalScreenshotFilePath, id, imageFormat)
}

// Long enough that a playing video or an animation has moved on, short enough to add to every
// assertion that needs it without changing how a run feels.
private const val ADDITIONAL_SCREENSHOT_WAIT_MILLIS = 1000L

/**
 * Screenshots handed to an image assertion, newest first: the one being judged, followed by up to
 * [historyCount] - 1 earlier ones. When there are not that many, frames taken now fill the gap and
 * lead the list, since they are newer than the one being judged.
 *
 * An assertion runs before its own step is recorded, so [previousScreenshotFilePaths] already
 * starts at the immediately preceding screenshot. Skipping that first entry both delayed a
 * two-image assertion until the third step of a task and then compared non-adjacent screenshots.
 * An assertion about what changed between images cannot pass while it is handed only one.
 *
 * A step can be recorded against the screen the assertion is about before the assertion runs — a
 * stuck screen or a failed screenshot both leave one behind — so the screenshot being judged is
 * dropped from the history rather than handed over a second time as its own predecessor.
 */
internal fun assertionScreenshotFilePaths(
  currentScreenshotFilePath: String,
  previousScreenshotFilePaths: List<String>,
  historyCount: Int,
  captureAdditionalScreenshot: (() -> String?)? = null,
): List<String> {
  val paths = (listOf(currentScreenshotFilePath) +
    previousScreenshotFilePaths
      .filterNot { it == currentScreenshotFilePath }
      .take((historyCount - 1).coerceAtLeast(0))).toMutableList()
  // The first steps of a task have no earlier screenshot to offer. Rather than judging an
  // assertion on fewer images than it asked for, which reads as the assertion failing, take the
  // missing frames now.
  val additionalPaths = mutableListOf<String>()
  while (paths.size + additionalPaths.size < historyCount && captureAdditionalScreenshot != null) {
    additionalPaths += captureAdditionalScreenshot() ?: break
  }
  // Nothing labels these images for the model: their order is the only thing that says which one
  // is the newest. A frame taken now is newer than the one being judged, so it goes in front of
  // it, keeping the whole list newest first however it was filled.
  return additionalPaths.reversed() + paths
}

public fun defaultAgentActionTypesForVisualMode(): List<AgentActionType> {
  return listOf(
//    ClickWithIdAgentAction,
//    ClickWithTextAgentAction,
    ClickWithIndex,
    InputTextAgentAction,
    BackPressAgentAction,
    KeyPressAgentAction,
    ScrollAgentAction,
    WaitAgentAction,
    GoalAchievedAgentAction,
    FailedAgentAction,
  )
}

public fun defaultAgentActionTypesForTvForVisualMode(): List<AgentActionType> {
  return listOf(
    DpadAutoFocusWithIndexAgentAction,
//    DpadAutoFocusWithIdAgentAction,
//    DpadAutoFocusWithTextAgentAction,
    DpadUpArrowAgentAction,
    DpadDownArrowAgentAction,
    DpadLeftArrowAgentAction,
    DpadRightArrowAgentAction,
    DpadCenterAgentAction,
    InputTextAgentAction,
    BackPressAgentAction,
    KeyPressAgentAction,
    WaitAgentAction,
    GoalAchievedAgentAction,
    FailedAgentAction,
  )
}

/**
 * Maps action type name strings to their corresponding AgentActionType instances.
 */
private fun getAgentActionTypeByName(actionName: String): AgentActionType? {
  return when (actionName) {
    "ClickWithText" -> ClickWithTextAgentAction
    "ClickAtCoordinates" -> ClickAtCoordinates
    else -> null
  }
}

/**
 * Merges additional action types into the base list of action types.
 * Additional actions are inserted after ClickWithIndex or at the beginning if not found.
 *
 * @param baseActionTypes The base list of action types
 * @param additionalActionNames Optional list of additional action type names to include
 * @param deviceFormFactor The device form factor to validate compatibility
 * @return A new list with additional actions merged in
 */
private fun mergeAdditionalActions(
  baseActionTypes: List<AgentActionType>,
  additionalActionNames: List<String>,
  deviceFormFactor: ArbigentScenarioDeviceFormFactor
): List<AgentActionType> {
  if (additionalActionNames.isEmpty()) {
    return baseActionTypes
  }

  val additionalActions = additionalActionNames.mapNotNull { actionName ->
    val actionType = getAgentActionTypeByName(actionName)

    if (actionType == null) {
      arbigentInfoLog("Warning: Unknown additional action type: $actionName")
      return@mapNotNull null
    }

    // Validate compatibility with device form factor
    val isDpadAction = actionName.startsWith("Dpad")
    if (isDpadAction && deviceFormFactor == ArbigentScenarioDeviceFormFactor.Mobile) {
      arbigentInfoLog("Warning: D-pad action '$actionName' is not compatible with Mobile device form factor")
      return@mapNotNull null
    }

    actionType
  }

  if (additionalActions.isEmpty()) {
    return baseActionTypes
  }

  // Insert additional actions after ClickWithIndex (or at the beginning if not found)
  val clickWithIndexPos = baseActionTypes.indexOfFirst { it == ClickWithIndex }
  val insertPosition = if (clickWithIndexPos >= 0) clickWithIndexPos + 1 else 0

  val result = baseActionTypes.toMutableList()
  result.addAll(insertPosition, additionalActions)

  arbigentDebugLog("Added ${additionalActions.size} additional action(s): ${additionalActions.joinToString { it.actionName }}")

  return result
}

private suspend fun executeActions(
  executeActionsInput: ExecuteActionsInput,
): ExecuteActionsOutput {
  val (stepId, decisionOutput, arbigentContextHolder, screenshotFilePath, device) = executeActionsInput
  decisionOutput.agentActions.forEach { agentAction ->
    try {
      // Handle ExecuteToolAgentAction separately
      if (agentAction is ExecuteMcpToolAgentAction) {
        val mcpClient = executeActionsInput.mcpClient
        if (mcpClient != null) {
          val result = mcpClient.executeTool(agentAction.tool, agentAction.executeToolArgs)
          arbigentContextHolder.addStep(
            ArbigentContextHolder.Step(
              stepId = stepId,
              feedback = "Tool execution result: ${result.content}",
              cacheKey = executeActionsInput.cacheKey,
              screenshotFilePath = screenshotFilePath,
              agentAction = agentAction
            )
          )
        } else {
          arbigentContextHolder.addStep(
            ArbigentContextHolder.Step(
              stepId = stepId,
              feedback = "Failed to execute tool: MCPClient is not available",
              cacheKey = executeActionsInput.cacheKey,
              screenshotFilePath = screenshotFilePath,
              agentAction = agentAction
            )
          )
        }
      } else {
        // Handle device actions as before
        agentAction.runDeviceAction(
          ArbigentAgentAction.RunInput(
            device = device,
            elements = executeActionsInput.elements,
          )
        )
      }
    } catch (e: MaestroException) {
      e.printStackTrace()
      arbigentContextHolder.addStep(
        ArbigentContextHolder.Step(
          stepId = stepId,
          feedback = "Failed to perform action: ${e.message}. Please try other actions.",
          cacheKey = executeActionsInput.cacheKey,
          screenshotFilePath = screenshotFilePath
        )
      )
    } catch (e: StatusRuntimeException) {
      e.printStackTrace()
      arbigentContextHolder.addStep(
        ArbigentContextHolder.Step(
          stepId = stepId,
          feedback = "Failed to perform action: ${e.message}. Please try other actions.",
          cacheKey = executeActionsInput.cacheKey,
          screenshotFilePath = screenshotFilePath
        )
      )
    } catch (e: IllegalStateException) {
      e.printStackTrace()
      arbigentContextHolder.addStep(
        ArbigentContextHolder.Step(
          stepId = stepId,
          feedback = "Failed to perform action: ${e.message}. Please try other actions.",
          cacheKey = executeActionsInput.cacheKey,
          screenshotFilePath = screenshotFilePath
        )
      )
    }
  }
  return ExecuteActionsOutput()
}

private fun ArbigentContextHolder.Step.asPrecedingFeedback(): ArbigentContextHolder.Step {
  val action = agentAction ?: return this
  return ArbigentContextHolder.Step(
    stepId = stepId,
    agentAction = null,
    feedback = "This action was already performed before this attempt, replayed from a recording: ${action.stepLogText()}",
    memo = memo,
    imageDescription = imageDescription,
    cacheKey = cacheKey,
    screenshotFilePath = screenshotFilePath,
    timestamp = timestamp,
    stepSource = stepSource,
  )
}

private suspend fun executeDefault(
  input: ExecuteInput,
  precedingSteps: List<ArbigentContextHolder.Step>,
): ExecutionResult {
  val nullableContextHolder: ArbigentContextHolder? = null
  try {
    input.updateIsRunning(true)
    input.updateCurrentGoal(input.goal)
    val contextHolder = input.createContextHolder(input.goal, input.maxStep)
    input.addContextHolder(contextHolder)

    // A replacement after a replay fallback continues from the screen the replayed actions left,
    // and with an empty context the AI would take that screen for the start of the task and repeat
    // them. The history goes in as feedback: a step without an action is shown to the AI but is not
    // counted against this attempt's action budget and is not written to the trace a second time.
    val seededActionStepIds = mutableSetOf<String>()
    precedingSteps.forEach { step ->
      if (step.agentAction == null || seededActionStepIds.add(step.stepId)) {
        contextHolder.addStep(step.asPrecedingFeedback())
      }
    }

    input.updateInitializerCompleted(false)
    if (input.runInitializers) {
      try {
        ArbigentGlobalStatus.onInitializing {
          arbigentTimed("agent.initializers") { input.initializerChain(input.device) }
        }
      } catch (e: MaestroException.AssertionFailure) {
        arbigentInfoLog { "Initialization failed: ${e.stackTraceToString()}" }
        val stepId = contextHolder.generateStepId()
        contextHolder.addStep(
          ArbigentContextHolder.Step(
            stepId = stepId,
            feedback = "Failed to assert in initialization: ${e.message}",
            cacheKey = "init-failure $stepId",
            screenshotFilePath = ""
          )
        )
        ArbigentGlobalStatus.onFinished()
        return ExecutionResult.Failed(contextHolder)
      }
    }
    input.updateInitializerCompleted(true)

    var stepRemain = input.maxStep
    val screenHistory = ArbigentScreenHistory()
    while (stepRemain-- > 0 && !contextHolder.isGoalAchieved()) {
      val stepInput = StepInput(
        arbigentContextHolder = contextHolder,
        agentActionTypes = input.agentActionTypes,
        device = input.device,
        deviceFormFactor = input.deviceFormFactor,
        ai = input.ai,
        decisionChain = input.decisionChain,
        imageAssertionChain = input.imageAssertionChain,
        executeActionChain = input.executeActionChain,
        prompt = input.prompt,
        aiOptions = input.aiOptions,
        cacheOptions = input.cacheOptions,
        attemptMode = input.attemptMode,
        mcpClient = input.mcpClient,
        mcpOptions = input.mcpOptions,
        screenHistory = screenHistory,
      )
      when (arbigentTimed("agent.step") { input.stepChain(stepInput) }) {
        StepResult.GoalAchieved -> break
        StepResult.Failed -> return ExecutionResult.Failed(contextHolder)
        StepResult.Continue -> {}
      }
      yield()
    }

    ArbigentGlobalStatus.onFinished()
    return if (contextHolder.isGoalAchieved()) {
      ExecutionResult.Success
    } else {
      ExecutionResult.Failed(contextHolder)
    }
  } catch (e: CancellationException) {
    ArbigentGlobalStatus.onCanceled()
    return ExecutionResult.Cancelled(nullableContextHolder)
  } catch (e: Exception) {
    errorHandler(e)
    ArbigentGlobalStatus.onError(e)
    return ExecutionResult.Failed(nullableContextHolder)
  } finally {
    input.updateIsRunning(false)
  }
}

private fun readScreen(device: ArbigentDevice, formFactor: ArbigentScenarioDeviceFormFactor): ArbigentScreen {
  // It is important to get focused tree string for TV form factor
  val includeFocusedTree = formFactor.isTv()
  if (device is ArbigentScreenReader) return device.readScreen(includeFocusedTree)
  return ArbigentScreen(
    elements = device.elements(),
    uiTreeStrings = device.viewTreeString(),
    focusedTreeString = if (includeFocusedTree) device.focusedTreeString() else null,
    focusedElement = try {
      device.focusedElement()
    } catch (exception: Exception) {
      arbigentDebugLog("Could not read the focused element: $exception")
      null
    },
    viewport = device.viewport(),
  )
}

private suspend fun step(
  stepInput: StepInput
): StepResult {
  val contextHolder = stepInput.arbigentContextHolder
  val defaultAiOptions = ArbigentAiOptions(
    temperature = null,
    imageDetail = null,
    imageFormat = null,
    historicalStepLimit = null
  )
  val aiOptions = stepInput.aiOptions ?: defaultAiOptions
  arbigentDebugLog("step start: ${contextHolder.context(aiOptions)}")
  val actionTypes = stepInput.agentActionTypes
  val device = stepInput.device
  val deviceFormFactor = stepInput.deviceFormFactor
  val ai = stepInput.ai
  val decisionChain = stepInput.decisionChain
  val imageAssertionChain = stepInput.imageAssertionChain
  val executeActionChain = stepInput.executeActionChain

  val stepId = contextHolder.generateStepId()
  val screen = arbigentTimed("step.readScreen") { readScreen(device, deviceFormFactor) }
  val elements = screen.elements
  arbigentTimed("step.screenshot") { takeScreenshot(device, stepId) }
  val uiTreeStrings = screen.uiTreeStrings
  val uiTreeHash = uiTreeStrings.optimizedTreeString.hashCode().toString().replace("-", "")
  val contextHash = contextHolder.context(aiOptions).hashCode().toString().replace("-", "")
  val cacheKey = "v${BuildConfig.VERSION_NAME}-uitree-${uiTreeHash}-context-${contextHash}"
  arbigentInfoLog("cacheKey: $cacheKey")
  val originalScreenshotFilePath =
    ArbigentFiles.screenshotsDir.absolutePath + File.separator + "$stepId.png"
  if (File(originalScreenshotFilePath).exists().not()) {
    arbigentErrorLog("Failed to take screenshot. originalScreenshotFilePath:$originalScreenshotFilePath")
    contextHolder.addStep(
      ArbigentContextHolder.Step(
        stepId = stepId,
        feedback = "Failed to take screenshot.",
        cacheKey = cacheKey,
        screenshotFilePath = originalScreenshotFilePath
      )
    )
    return StepResult.Failed
  }
  val imageFormat = stepInput.aiOptions?.imageFormat ?: ImageFormat.PNG
  val screenshotFilePath = arbigentTimed("step.convertScreenshot") { convertScreenshot(originalScreenshotFilePath, stepId, imageFormat) }
  val requestUuid = java.util.UUID.randomUUID().toString()
  val decisionJsonlFilePath = ArbigentFiles.jsonlsDir.absolutePath + File.separator + "$requestUuid.jsonl"
  val lastStepOrNull = contextHolder.steps().lastOrNull()
  val lastScreenshot = lastStepOrNull?.screenshotFilePath
  val newScreenshot = File(screenshotFilePath)
  if (lastStepOrNull?.agentAction !is ExecuteMcpToolAgentAction
    && lastStepOrNull?.feedback == null
    && arbigentTimed("step.detectStuckScreen") { detectStuckScreen(lastScreenshot, newScreenshot) }
  ) {
    arbigentDebugLog("Stuck screen detected.")
    contextHolder.addStep(
      ArbigentContextHolder.Step(
        stepId = stepId,
        feedback = "Failed to produce the intended outcome. The current screen is identical to the previous one. Please try other actions.",
        cacheKey = cacheKey,
        screenshotFilePath = screenshotFilePath
      )
    )
  }

  // Get tools from MCPClient if available, filtered by mcpOptions (overrides) and project defaults
  val allTools = stepInput.mcpClient?.tools(
    jsonSchemaType = when (stepInput.ai.jsonSchemaType()) {
      ArbigentAi.JsonSchemaType.OpenAI -> ClientConnection.JsonSchemaType.OpenAI
      ArbigentAi.JsonSchemaType.GeminiOpenAICompatible -> ClientConnection.JsonSchemaType.GeminiOpenAICompatible
    }
  )
  // Apply filtering: scenario overrides take precedence over project defaults
  val tools = allTools?.filter { tool ->
    // Check if there's a scenario-level override for this server
    val override = stepInput.mcpOptions?.getServerOverride(tool.serverName)
    if (override != null) {
      // Use the override value
      override
    } else {
      // No override, use project default from mcpJson's 'enabled' field
      val projectDefaults = stepInput.mcpClient?.getDefaultEnabledServerNames()
      // If projectDefaults is null, all servers are enabled by default
      projectDefaults == null || tool.serverName in projectDefaults
    }
  }

  val decisionInput = ArbigentAi.DecisionInput(
    stepId = stepId,
    contextHolder = contextHolder,
    formFactor = deviceFormFactor,
    elements = elements,
    uiTreeStrings = uiTreeStrings,
    requestUuid = requestUuid,
    apiCallJsonLFilePath = decisionJsonlFilePath,
    focusedTreeString = screen.focusedTreeString,
    agentActionTypes = actionTypes,
    screenshotFilePath = screenshotFilePath,
    prompt = stepInput.prompt,
    cacheKey = cacheKey,
    aiOptions = stepInput.aiOptions,
    mcpTools = tools,
    viewport = screen.viewport,
  )
  // Read before the decision, not after it: the AI call takes tens of seconds with reasoning on,
  // and by the time it returns a carousel or an auto-hiding overlay has moved focus off the screen
  // the decision was made against.
  val focusedElementAtDecision = screen.focusedElement
  val screenHistory = stepInput.screenHistory
  val anchorsObserved = ArbigentReplayAnchors.select(elements, screenHistory.previousElements)
  screenHistory.recordDecisionScreen(elements)
  val decisionOutput = try {
    val output = arbigentTimed("step.decision") { decisionChain(decisionInput) }
    val action = output.step.agentAction ?: output.agentActions.singleOrNull()
    output.copy(
      step = output.step.copy(
        targetElement = action?.withTargetIdentity(elements),
        // The screen this decision was made against, not the one the action leads to: replay
        // waits for this before it captures the step, the same way it waits for the target.
        focusedElement = focusedElementAtDecision,
        viewport = screen.viewport,
        // A replayed step keeps the anchors it was recorded with. The screen it read may be a frame
        // early and show only some of them, and writing those back would leave the next replay
        // fewer to find before it gives the step up. A step recorded before anchors were captured
        // takes this run's.
        anchors = output.step.anchors ?: anchorsObserved,
      ),
    )
  } catch (exception: ReplayDivergenceException) {
    val reason = "Replay diverged: ${exception.message}"
    arbigentInfoLog(reason)
    contextHolder.addStep(
      ArbigentContextHolder.Step(
        stepId = stepId,
        feedback = reason,
        cacheKey = cacheKey,
        screenshotFilePath = screenshotFilePath,
      )
    )
    return StepResult.Failed
  }
  if (decisionOutput.agentActions.any { it is GoalAchievedAgentAction }) {
    val imageAssertionOutput = arbigentTimed("step.imageAssertion") { imageAssertionChain(
      ArbigentAi.ImageAssertionInput(
        ai = ai,
        arbigentContextHolder = contextHolder,
        screenshotFilePaths = listOf(screenshotFilePath),
        captureAdditionalScreenshot = object : () -> String? {
          private var sequence = 0
          override fun invoke(): String? =
            captureAdditionalScreenshot(device, stepId, ++sequence, imageFormat)
        },
        // Added by interceptors
        assertions = ArbigentImageAssertions()
      )
    ) }
    imageAssertionOutput.results.forEach {
      contextHolder.addStep(
        ArbigentContextHolder.Step(
          stepId = stepId,
          feedback = "Image assertion ${if (it.isPassed) "passed" else "failed"}. \nfulfillmentPercent:${it.fulfillmentPercent} \nprompt:${it.assertionPrompt} \nexplanation:${it.explanation}",
          screenshotFilePath = screenshotFilePath,
          aiRequest = decisionOutput.step.aiRequest,
          cacheKey = cacheKey,
          aiResponse = decisionOutput.step.aiResponse
        )
      )
    }
    if (imageAssertionOutput.results.all {
        it.isPassed
      }) {
      // All assertions are passed
      contextHolder.addStep(decisionOutput.step)
    } else {
      imageAssertionOutput.results.filter { it.isPassed.not() }.forEach {
        val failureReason = "Failed replay image assertion '${it.assertionPrompt}': ${it.explanation}"
        if (stepInput.attemptMode == ArbigentAttemptMode.ReplayWithFallback) {
          arbigentInfoLog(failureReason)
        }
        contextHolder.addStep(
          ArbigentContextHolder.Step(
            stepId = stepId,
            feedback = if (stepInput.attemptMode == ArbigentAttemptMode.ReplayWithFallback) {
              failureReason
            } else {
              "Failed to reach the goal by image assertion. Image assertion prompt:${it.assertionPrompt}. explanation:${it.explanation}"
            },
            screenshotFilePath = screenshotFilePath,
            aiRequest = decisionOutput.step.aiRequest,
            cacheKey = cacheKey,
            aiResponse = decisionOutput.step.aiResponse
          )
        )
      }
      if (stepInput.attemptMode == ArbigentAttemptMode.ReplayWithFallback) {
        return StepResult.Failed
      }
    }
  } else {
    contextHolder.addStep(decisionOutput.step)
  }
  if (contextHolder.steps().last().agentAction is GoalAchievedAgentAction) {
    return StepResult.GoalAchieved
  }
  if (contextHolder.steps().last().agentAction is FailedAgentAction) {
    return StepResult.Failed
  }
  arbigentTimed("step.executeAction") { executeActionChain(
    ExecuteActionsInput(
      stepId = stepId,
      decisionOutput = decisionOutput,
      elements = elements,
      arbigentContextHolder = contextHolder,
      screenshotFilePath = screenshotFilePath,
      device = device,
      cacheKey = cacheKey,
      mcpClient = stepInput.mcpClient,
    )
  ) }
  return StepResult.Continue
}
