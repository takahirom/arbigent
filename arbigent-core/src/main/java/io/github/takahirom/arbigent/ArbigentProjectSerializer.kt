package io.github.takahirom.arbigent

import com.charleskorn.kaml.PolymorphismStyle
import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import com.charleskorn.kaml.YamlMultiLineStringStyle
import com.charleskorn.kaml.MultiLineStringStyle
import io.github.takahirom.arbigent.ArbigentProjectSettings.Companion.DefaultMcpJson
import io.github.takahirom.arbigent.result.ArbigentProjectExecutionResult
import io.github.takahirom.arbigent.result.ArbigentScenarioDeviceFormFactor
import kotlinx.serialization.Contextual
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic
import kotlinx.serialization.modules.subclass
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import kotlin.time.Duration.Companion.hours
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

public interface FileSystem {
  public fun readText(inputStream: InputStream): String {
    return inputStream.readAllBytes().decodeToString()
  }

  public fun writeText(file: OutputStream, text: String) {
    file.write(text.toByteArray())
  }
}

@Serializable
public class ArbigentProjectFileContent(
  @SerialName("scenarios")
  public val scenarioContents: List<ArbigentScenarioContent>,
  public val reusableScenarios: List<ArbigentScenarioContent> = emptyList(),
  public val fixedScenarios: List<FixedScenario> = emptyList(),
  public val settings: ArbigentProjectSettings = ArbigentProjectSettings(),
)

@Serializable
@OptIn(ExperimentalUuidApi::class)
public data class FixedScenario(
  public val id: String = Uuid.random().toString(),
  public val type: String = "maestro yaml",
  public val title: String,
  public val description: String,
  @YamlMultiLineStringStyle(MultiLineStringStyle.Literal)
  public val yamlText: String
)

@Serializable
public enum class ImageDetailLevel {
  @SerialName("high")
  HIGH,
  @SerialName("low")
  LOW
}

@Serializable
public enum class ImageFormat {
  @SerialName("png")
  PNG,
  @SerialName("webp")
  WEBP,
  @SerialName("lossy_webp")
  LOSSY_WEBP;

  public val fileExtension: String
    get() = when (this) {
      PNG -> "png"
      WEBP, LOSSY_WEBP -> "webp"
    }

  public val mimeType: String
    get() = when (this) {
      PNG -> "image/png"
      WEBP, LOSSY_WEBP -> "image/webp"
    }
}

/**
 * Serializer that converts between YAML maps and JsonObject.
 * This allows extraBody to be written as YAML maps in project files
 * while being used as JsonObject in the code.
 */
internal object YamlCompatibleJsonObjectSerializer : KSerializer<JsonObject> {
  override val descriptor: SerialDescriptor = kotlinx.serialization.descriptors.buildClassSerialDescriptor("JsonObject")

  override fun deserialize(decoder: Decoder): JsonObject {
    // For kaml, directly process the YamlNode
    if (decoder is com.charleskorn.kaml.YamlInput) {
      val node = decoder.node
      if (node is com.charleskorn.kaml.YamlMap) {
        return yamlMapToJsonObject(node)
      }
    }
    // Fallback for JSON decoder
    return decoder.decodeSerializableValue(JsonObject.serializer())
  }

  override fun serialize(encoder: Encoder, value: JsonObject) {
    // Always use Map serialization for compatibility with YAML
    val map = jsonObjectToMap(value)
    encoder.encodeSerializableValue(
      MapSerializer(String.serializer(), AnyValueSerializer),
      map
    )
  }

  private fun yamlMapToJsonObject(yamlMap: com.charleskorn.kaml.YamlMap): JsonObject {
    val result = mutableMapOf<String, JsonElement>()
    for ((key, value) in yamlMap.entries) {
      result[key.content] = yamlNodeToJsonElement(value)
    }
    return JsonObject(result)
  }

  private fun yamlNodeToJsonElement(node: com.charleskorn.kaml.YamlNode): JsonElement = when (node) {
    is com.charleskorn.kaml.YamlScalar -> {
      val content = node.content
      // Try to parse as appropriate type
      content.toLongOrNull()?.let { JsonPrimitive(it) }
        ?: content.toDoubleOrNull()?.let { JsonPrimitive(it) }
        ?: content.toBooleanStrictOrNull()?.let { JsonPrimitive(it) }
        ?: JsonPrimitive(content)
    }
    is com.charleskorn.kaml.YamlMap -> yamlMapToJsonObject(node)
    is com.charleskorn.kaml.YamlList -> JsonArray(node.items.map { yamlNodeToJsonElement(it) })
    is com.charleskorn.kaml.YamlNull -> JsonNull
    is com.charleskorn.kaml.YamlTaggedNode -> yamlNodeToJsonElement(node.innerNode)
  }

  private fun jsonObjectToMap(jsonObject: JsonObject): Map<String, Any?> {
    return jsonObject.mapValues { (_, v) -> jsonElementToAny(v) }
  }

  private fun jsonElementToAny(element: JsonElement): Any? = when (element) {
    is JsonNull -> null
    is JsonPrimitive -> when {
      element.isString -> element.content
      element.content == "true" -> true
      element.content == "false" -> false
      element.content.contains('.') -> element.content.toDoubleOrNull() ?: element.content
      else -> element.content.toLongOrNull() ?: element.content
    }
    is JsonObject -> jsonObjectToMap(element)
    is JsonArray -> element.map { jsonElementToAny(it) }
  }
}

internal object AnyValueSerializer : KSerializer<Any?> {
  override val descriptor: SerialDescriptor = kotlinx.serialization.descriptors.buildClassSerialDescriptor("Any")

  override fun deserialize(decoder: Decoder): Any? {
    // For kaml, we need to check the input type first
    if (decoder is com.charleskorn.kaml.YamlInput) {
      return deserializeYamlNode(decoder.node)
    }
    // This serializer is designed for YAML only
    throw IllegalStateException("AnyValueSerializer only supports YamlInput decoder, got: ${decoder::class.simpleName}")
  }

  private fun deserializeYamlNode(node: com.charleskorn.kaml.YamlNode): Any? {
    return when (node) {
      is com.charleskorn.kaml.YamlScalar -> {
        val content = node.content
        content.toLongOrNull() ?: content.toDoubleOrNull() ?: content.toBooleanStrictOrNull() ?: content
      }
      is com.charleskorn.kaml.YamlMap -> {
        val result = mutableMapOf<String, Any?>()
        for ((key, value) in node.entries) {
          result[key.content] = deserializeYamlNode(value)
        }
        result.toMap()
      }
      is com.charleskorn.kaml.YamlList -> {
        node.items.map { deserializeYamlNode(it) }
      }
      is com.charleskorn.kaml.YamlNull -> null
      is com.charleskorn.kaml.YamlTaggedNode -> deserializeYamlNode(node.innerNode)
    }
  }

  override fun serialize(encoder: Encoder, value: Any?) {
    when (value) {
      null -> encoder.encodeNull()
      is String -> encoder.encodeString(value)
      is Int -> encoder.encodeInt(value)
      is Long -> encoder.encodeLong(value)
      is Double -> encoder.encodeDouble(value)
      is Boolean -> encoder.encodeBoolean(value)
      is Map<*, *> -> {
        @Suppress("UNCHECKED_CAST")
        encoder.encodeSerializableValue(
          MapSerializer(String.serializer(), this),
          value as Map<String, Any?>
        )
      }
      is List<*> -> {
        encoder.encodeSerializableValue(
          kotlinx.serialization.builtins.ListSerializer(this),
          value
        )
      }
      else -> encoder.encodeString(value.toString())
    }
  }
}

@Serializable
public data class ArbigentAiOptions(
  public val temperature: Double? = null,
  public val imageDetail: ImageDetailLevel? = null,
  public val imageFormat: ImageFormat? = null,
  public val historicalStepLimit: Int? = null,
  @Serializable(with = YamlCompatibleJsonObjectSerializer::class)
  public val extraBody: JsonObject? = null,
  public val useResponsesApi: Boolean? = null
) {
  public fun mergeWith(other: ArbigentAiOptions?): ArbigentAiOptions {
    if (other == null) return this
    return ArbigentAiOptions(
      temperature = other.temperature ?: temperature,
      imageDetail = other.imageDetail ?: imageDetail,
      imageFormat = other.imageFormat ?: imageFormat,
      historicalStepLimit = other.historicalStepLimit ?: historicalStepLimit,
      extraBody = mergeJsonObjects(extraBody, other.extraBody),
      useResponsesApi = other.useResponsesApi ?: useResponsesApi
    )
  }

  private fun mergeJsonObjects(base: JsonObject?, overlay: JsonObject?): JsonObject? {
    if (base == null) return overlay
    if (overlay == null) return base
    val merged = base.toMutableMap()
    overlay.forEach { (key, value) -> merged[key] = value }
    return JsonObject(merged)
  }
}

@Serializable
public data class ArbigentProjectSettings(
  public val prompt: ArbigentPrompt = ArbigentPrompt(),
  public val cacheStrategy: CacheStrategy = CacheStrategy(),
  public val aiOptions: ArbigentAiOptions? = null,
  @YamlMultiLineStringStyle(MultiLineStringStyle.Literal)
  public val mcpJson: String = DefaultMcpJson,
  public val deviceFormFactor: ArbigentScenarioDeviceFormFactor = ArbigentScenarioDeviceFormFactor.Unspecified,
  public val additionalActions: List<String>? = null,
  // Retry count for scenarios that do not declare their own. Absent means DefaultMaxRetry.
  public val maxRetry: Int? = null,
  /**
   * Whether saving writes a `# tree: root > ... > id | children: ...` comment above each
   * scenario (see [ArbigentScenarioSorter]). Derived from `dependency` on every save; `false`
   * removes them.
   */
  public val positionComments: Boolean = true,
  /**
   * Project-level defaults for `{{name}}` variables, resolved at runtime in goals and in the
   * `packageName` / `link` of `LaunchApp`, `CleanupData` and `OpenLink` initialization methods.
   * App-level variables (`arbigent run --variables`, `.arbigent/settings.yml`) override these
   * per key, so a project can ship `appId: com.example.app` and a CI job can pass
   * `--variables=appId=com.example.app.debug`.
   */
  public val variables: Map<String, String>? = null,
) {
  public companion object {
    public const val DefaultMcpJson: String = "{}"
    public const val DefaultMaxRetry: Int = 3
  }
}

@Serializable
public data class ArbigentPrompt(
  public val systemPrompts: List<String> = listOf(ArbigentPrompts.systemPrompt),
  public val systemPromptsForTv: List<String> = listOf(ArbigentPrompts.systemPromptForTv),
  @YamlMultiLineStringStyle(MultiLineStringStyle.Literal)
  public val additionalSystemPrompts: List<String> = listOf(),
  @YamlMultiLineStringStyle(MultiLineStringStyle.Literal)
  public val userPromptTemplate: String = UserPromptTemplate.DEFAULT_TEMPLATE,
  @YamlMultiLineStringStyle(MultiLineStringStyle.Literal)
  public val appUiStructure: String = "",
  @YamlMultiLineStringStyle(MultiLineStringStyle.Literal)
  public val scenarioGenerationCustomInstruction: String = ""
)

@Serializable
public data class CacheStrategy(
  public val aiDecisionCacheStrategy: AiDecisionCacheStrategy = AiDecisionCacheStrategy.Disabled,
  /**
   * Replay the actions a scenario recorded on its last successful run instead of asking the AI at
   * each step. This is the project-wide default: a leaf scenario overrides it for its own task with
   * `replay` ([ArbigentReplaySetting]), and the tasks from the first one that is not replayed run
   * under the AI. A scenario with no image assertions is run normally, since they are what
   * verifies a replayed run.
   */
  public val replayWithFallback: Boolean = false,
)

@Serializable
public sealed interface AiDecisionCacheStrategy {
  @Serializable
  @SerialName("Disabled")
  public data object Disabled : AiDecisionCacheStrategy

  @Serializable
  @SerialName("InMemory")
  public data class InMemory(
    val maxCacheSize: Long = 100,
    val expireAfterWriteMs: Long = 24.hours.inWholeMilliseconds
  ) : AiDecisionCacheStrategy

  @Serializable
  @SerialName("Disk")
  public data class Disk(
    val maxCacheSize: Long = 500 * 1024 * 1024, // 500MB
  ) : AiDecisionCacheStrategy

}

/**
 * The initializers that actually run: the plural `initializationMethods`, falling back to the
 * deprecated singular `initializeMethods`. Validation and execution must agree on this list.
 */
@Suppress("DEPRECATION")
internal fun ArbigentScenarioContent.effectiveInitializationMethods(): List<ArbigentScenarioContent.InitializationMethod> =
  initializationMethods.ifEmpty { listOf(initializeMethods) }

/**
 * The Maestro YAML the initializer actually runs: the inline [MaestroYaml.yamlContent] when set,
 * otherwise the referenced fixed scenario's text. Validation and input resolution must look at the
 * same source as [ArbigentAgent], which prefers the inline content.
 */
internal fun ArbigentScenarioContent.InitializationMethod.MaestroYaml.effectiveYamlText(
  fixedScenarios: List<FixedScenario>
): String? = yamlContent ?: fixedScenarios.firstOrNull { it.id == scenarioId }?.yamlText

/**
 * Records the `{{name}}` references a task's goal and initialization methods make that the run's
 * variables do not define. Maestro YAML is not scanned: the initializer runs it as written, so a
 * `{{name}}` in it is Maestro's business and not a project variable.
 */
private fun unresolvedVariables(
  scenarioId: String,
  goal: String,
  initializationMethods: List<ArbigentScenarioContent.InitializationMethod>,
  variables: Map<String, String>?,
): List<ArbigentUnresolvedVariable> {
  val found = mutableListOf<ArbigentUnresolvedVariable>()
  fun scan(value: String, field: String) {
    UnresolvedVariableFinder.missingNames(value, variables).forEach { name ->
      found += ArbigentUnresolvedVariable(name, "$field of scenario \"$scenarioId\"")
    }
  }
  scan(goal, "the goal")
  initializationMethods.forEach { method ->
    when (method) {
      is ArbigentScenarioContent.InitializationMethod.LaunchApp -> {
        scan(method.packageName, "LaunchApp packageName")
        method.launchArguments.forEach { (name, value) ->
          if (value is ArbigentScenarioContent.InitializationMethod.LaunchApp.ArgumentValue.StringVal) {
            scan(value.value, "LaunchApp launchArguments.$name")
          }
        }
      }

      is ArbigentScenarioContent.InitializationMethod.CleanupData ->
        scan(method.packageName, "CleanupData packageName")

      is ArbigentScenarioContent.InitializationMethod.OpenLink ->
        scan(method.link, "OpenLink link")

      // No text a project variable could appear in.
      is ArbigentScenarioContent.InitializationMethod.MaestroYaml,
      is ArbigentScenarioContent.InitializationMethod.Back,
      is ArbigentScenarioContent.InitializationMethod.Wait,
      ArbigentScenarioContent.InitializationMethod.Noop -> Unit
    }
  }
  return found.distinct()
}

/**
 * Resolves {{inputs.*}} inside a reusable leaf's initialization methods: the `packageName` /
 * `link` (and string launch arguments) of LaunchApp, CleanupData and OpenLink, and Maestro YAML referenced by MaestroYaml
 * (the initializer prefers yamlContent when present). Bare {{name}} project variables are left
 * for the runtime (see [ArbigentAppSettings.variables]).
 */
private fun resolveInitializationInputs(
  methods: List<ArbigentScenarioContent.InitializationMethod>,
  inputBindings: Map<String, String>?,
  fixedScenarios: List<FixedScenario>
): List<ArbigentScenarioContent.InitializationMethod> {
  if (inputBindings == null) return methods
  fun String.resolveInputs() = ReusableInputsResolver.resolve(this, inputBindings)
  return methods.map { method ->
    when (method) {
      is ArbigentScenarioContent.InitializationMethod.LaunchApp ->
        method.copy(
          packageName = method.packageName.resolveInputs(),
          launchArguments = method.launchArguments.mapValues { (_, value) ->
            when (value) {
              is ArbigentScenarioContent.InitializationMethod.LaunchApp.ArgumentValue.StringVal ->
                value.copy(value = value.value.resolveInputs())
              else -> value
            }
          },
        )
      is ArbigentScenarioContent.InitializationMethod.CleanupData ->
        method.copy(packageName = method.packageName.resolveInputs())
      is ArbigentScenarioContent.InitializationMethod.OpenLink ->
        method.copy(link = method.link.resolveInputs())
      is ArbigentScenarioContent.InitializationMethod.MaestroYaml -> {
        val yamlText = method.effectiveYamlText(fixedScenarios)
        if (yamlText != null && ReusableInputsResolver.containsInputPlaceholder(yamlText)) {
          method.copy(yamlContent = yamlText.resolveInputs())
        } else {
          method
        }
      }
      else -> method
    }
  }
}

/**
 * Wraps the app-level settings so that [variables] is the project's `settings.variables`
 * overridden per key by the app-level ones (CLI `--variables`, `.arbigent/settings.yml`, UI).
 * Everything else delegates unchanged.
 */
internal class ProjectVariablesAppSettings(
  private val delegate: ArbigentAppSettings,
  projectVariables: Map<String, String>,
) : ArbigentAppSettings {
  override val workingDirectory: String? get() = delegate.workingDirectory
  override val path: String? get() = delegate.path
  override val variables: Map<String, String> = projectVariables + delegate.variables.orEmpty()
  override val mcpEnvironmentVariables: Map<String, String>? get() = delegate.mcpEnvironmentVariables
}

internal fun ArbigentAppSettings.withProjectVariables(projectVariables: Map<String, String>?): ArbigentAppSettings =
  if (projectVariables.isNullOrEmpty()) this else ProjectVariablesAppSettings(this, projectVariables)

public fun List<ArbigentScenarioContent>.createArbigentScenario(
  projectSettings: ArbigentProjectSettings,
  scenario: ArbigentScenarioContent,
  aiFactory: () -> ArbigentAi,
  deviceFactory: () -> ArbigentDevice,
  aiDecisionCache: ArbigentAiDecisionCache,
  appSettings: ArbigentAppSettings = DefaultArbigentAppSettings,
  fixedScenarios: List<FixedScenario> = emptyList(),
  reusableScenarios: List<ArbigentScenarioContent> = emptyList()
): ArbigentScenario {
  val effectiveAppSettings = appSettings.withProjectVariables(projectSettings.variables)
  fun agentTask(
    taskScenarioId: String,
    nodeScenario: ArbigentScenarioContent,
    inputBindings: Map<String, String>?,
    callBreadcrumb: String?,
    callSiteAssertions: List<ArbigentImageAssertion> = emptyList(),
    replay: ArbigentTaskReplay,
  ): ArbigentAgentTask {
    // Determine which device form factor to use
    val effectiveDeviceFormFactor = if (nodeScenario.deviceFormFactor is ArbigentScenarioDeviceFormFactor.Unspecified) {
      if (projectSettings.deviceFormFactor is ArbigentScenarioDeviceFormFactor.Unspecified) {
        ArbigentScenarioDeviceFormFactor.Mobile
      } else {
        // If the scenario is from the YAML file and doesn't specify a device form factor,
        // use Mobile as the default (for backward compatibility)
        if (nodeScenario.id == "default-not-using-project") {
          ArbigentScenarioDeviceFormFactor.Mobile
        } else {
          projectSettings.deviceFormFactor
        }
      }
    } else {
      nodeScenario.deviceFormFactor
    }

    // Merge additionalActions from project and scenario
    val mergedAdditionalActions = (projectSettings.additionalActions.orEmpty() + nodeScenario.additionalActions.orEmpty()).distinct()

    val goal = if (inputBindings != null) {
      ReusableInputsResolver.resolve(nodeScenario.goal, inputBindings)
    } else {
      nodeScenario.goal
    }
    val initializationMethods = resolveInitializationInputs(
      methods = nodeScenario.effectiveInitializationMethods(),
      inputBindings = inputBindings,
      fixedScenarios = fixedScenarios
    )
    // Collected rather than thrown: building a project builds every scenario, so throwing here
    // would stop unrelated scenarios from loading. The executor rejects the run instead.
    val unresolvedVariables = unresolvedVariables(
      scenarioId = nodeScenario.id,
      goal = goal,
      initializationMethods = initializationMethods,
      variables = effectiveAppSettings.variables,
    )

    return ArbigentAgentTask(
      scenarioId = taskScenarioId,
      goal = goal,
      unresolvedVariables = unresolvedVariables,
      maxStep = nodeScenario.maxStep,
      deviceFormFactor = effectiveDeviceFormFactor,
      additionalActions = mergedAdditionalActions,
      mcpOptions = nodeScenario.mcpOptions,
      callBreadcrumb = callBreadcrumb,
      replay = replay,
      agentConfig = AgentConfigBuilder(
        prompt = projectSettings.prompt,
        scenarioType = nodeScenario.type,
        deviceFormFactor = effectiveDeviceFormFactor,
        initializationMethods = initializationMethods,
        // Call-site assertions run after the leaf's own: the leaf verifies what it promised,
        // then the call site verifies what this particular call was for. Only the leaf's own
        // prompts are {{inputs.*}}-resolved — the call site declares no inputs.
        imageAssertions = ArbigentImageAssertions(
          nodeScenario.imageAssertions.map { assertion ->
            if (inputBindings != null) {
              assertion.copy(
                assertionPrompt = ReusableInputsResolver.resolve(assertion.assertionPrompt, inputBindings)
              )
            } else {
              assertion
            }
          } + callSiteAssertions,
          nodeScenario.imageAssertionHistoryCount
        ),
        aiDecisionCache = aiDecisionCache,
        cacheOptions = nodeScenario.cacheOptions ?: ArbigentScenarioCacheOptions(),
        mcpClient = if (projectSettings.mcpJson.isNotBlank() && projectSettings.mcpJson != DefaultMcpJson) {
          MCPClient(projectSettings.mcpJson, effectiveAppSettings)
        } else {
          null
        },
        fixedScenarios = fixedScenarios,
        appSettings = effectiveAppSettings
      ).apply {
        aiOptions(projectSettings.aiOptions?.mergeWith(nodeScenario.aiOptions) ?: nodeScenario.aiOptions)
        aiFactory(aiFactory)
        deviceFactory(deviceFactory)
      }.build(),
    )
  }

  val resolution = ArbigentScenarioResolver.resolveChain(
    target = scenario,
    // Both lookups resolve a duplicate id to the first declaration, as the runtime's
    // `first { it.id == ... }` / `firstOrNull { it.id == step.uses }` always did.
    scenarioLookup = { id -> firstOrNull { it.id == id } },
    reusableLookup = { id -> reusableScenarios.firstOrNull { it.id == id } },
  )
  // Loading a project file already rejects every one of these, so reaching this point means the
  // content was built in memory. Fail the same way rather than running a half-resolved chain.
  resolution.diagnostics.firstOrNull()?.let {
    throw ArbigentProjectValidationException(it.message)
  }
  val projectReplays = projectSettings.cacheStrategy.replayWithFallback
  // Non-null because the loop above throws for the only two diagnostics that produce a
  // content-less leaf (UnresolvedReusable / CyclicReusable).
  val leafContents = resolution.leaves.map { leaf ->
    requireNotNull(leaf.content) {
      "Unresolved leaf '${leaf.uses}' reached task creation without a diagnostic"
    }
  }
  val result = resolution.leaves.zip(leafContents) { leaf, content ->
    agentTask(
      taskScenarioId = leaf.rootScenarioId,
      nodeScenario = content,
      inputBindings = leaf.bindings,
      callBreadcrumb = leaf.callPath.takeIf { it.isNotEmpty() }?.joinToString(" › "),
      callSiteAssertions = leaf.callSiteAssertions,
      replay = content.replay.resolve(projectReplays),
    )
  }
  arbigentDebugLog("Built scenario ${scenario.id} with ${result.size} tasks: ${result.map { it.scenarioId }}")
  // Determine which device form factor to use for the scenario
  val effectiveScenarioDeviceFormFactor = if (scenario.deviceFormFactor is ArbigentScenarioDeviceFormFactor.Unspecified) {
    if (projectSettings.deviceFormFactor is ArbigentScenarioDeviceFormFactor.Unspecified) {
      ArbigentScenarioDeviceFormFactor.Mobile
    } else {
      // If the scenario is from the YAML file and doesn't specify a device form factor,
      // use Mobile as the default (for backward compatibility)
      if (scenario.id == "default-not-using-project") {
        ArbigentScenarioDeviceFormFactor.Mobile
      } else {
        projectSettings.deviceFormFactor
      }
    }
  } else {
    scenario.deviceFormFactor
  }

  // Replay is verified by the image assertions and by nothing else. Looking at the scenario's own
  // imageAssertions is not enough: a call-form scenario carries none of its own, and what verifies
  // it lives on the last leaf of the expansion — that leaf's assertions plus any declared at the
  // call site. A project-wide default that does not apply to a scenario is ordinary, so this
  // reports rather than rejects.
  val verifyingAssertions = resolution.leaves.lastOrNull()
    ?.let { leaf -> leaf.content?.imageAssertions.orEmpty() + leaf.callSiteAssertions }
    .orEmpty()
  // Only the tasks before the first one that is not replayed replay; see [ArbigentScenario.replayedTaskCount].
  val firstAiDrivenIndex = result.indexOfFirst { it.replay == ArbigentTaskReplay.AiDriven }
    .let { if (it < 0) result.size else it }
  leafContents.forEachIndexed { index, content ->
    if (index >= firstAiDrivenIndex && content.replay == ArbigentReplaySetting.Enabled) {
      arbigentInfoLog(
        "replay: enabled on '${content.id}' (task ${index + 1} of scenario '${scenario.id}') has no " +
          "effect: task ${firstAiDrivenIndex + 1} before it is not replayed, and every task from " +
          "there on runs under the AI",
      )
    }
  }
  // A project that replays records even when its first task is disabled, so that removing the
  // `disabled` replays on the next run. A project that does not replay records only when some task
  // is actually replayed: otherwise every scenario in every such project would write traces.
  val replayTraces = if (!projectReplays && firstAiDrivenIndex == 0) {
    ArbigentReplayTraces.NotRecorded
  } else if (verifyingAssertions.isEmpty()) {
    arbigentInfoLog(
      "Not replaying scenario '${scenario.id}': it has no imageAssertions to verify a replayed run",
    )
    ArbigentReplayTraces.NotRecorded
  } else {
    ArbigentReplayTraces.Recorded
  }

  return ArbigentScenario(
    id = scenario.id,
    agentTasks = result,
    maxRetry = scenario.maxRetry ?: projectSettings.maxRetry ?: ArbigentProjectSettings.DefaultMaxRetry,
    replayTraces = replayTraces,
    maxStepCount = scenario.maxStep,
    tags = scenario.tags,
    deviceFormFactor = effectiveScenarioDeviceFormFactor,
    isLeaf = this.none { it.dependencyId == scenario.id },
    cacheOptions = scenario.cacheOptions,
    mcpOptions = scenario.mcpOptions
  )
}

@Serializable
public sealed interface ArbigentScenarioType {
  @Serializable
  @SerialName("Scenario")
  public data object Scenario : ArbigentScenarioType

  @Serializable
  @SerialName("Execution")
  public data object Execution : ArbigentScenarioType

  public fun isScenario(): Boolean = this is Scenario
  public fun isExecution(): Boolean = this is Execution
}

@Serializable
public class ArbigentScenarioContent @OptIn(ExperimentalUuidApi::class) constructor(
  public val id: String = Uuid.random().toString(),
  @YamlMultiLineStringStyle(MultiLineStringStyle.Literal)
  public val goal: String = "",
  public val type: ArbigentScenarioType = ArbigentScenarioType.Scenario,
  @SerialName("dependency")
  public val dependencyId: String? = null,
  // Call form: reference a reusable scenario by id ("uses" is sugar for a single-entry "steps").
  public val uses: String? = null,
  @SerialName("with")
  public val withValues: Map<String, String> = emptyMap(),
  public val steps: List<ReusableStep> = emptyList(),
  // Input declarations. Only allowed on reusableScenarios entries.
  public val inputs: Map<String, ReusableInput> = emptyMap(),
  public val initializationMethods: List<InitializationMethod> = listOf(),
  @Deprecated("use initializationMethods")
  public val initializeMethods: InitializationMethod = InitializationMethod.Noop,
  @YamlMultiLineStringStyle(MultiLineStringStyle.Literal)
  public val noteForHumans: String = "",
  // Absent means the project setting, and DefaultMaxRetry when that is absent too.
  public val maxRetry: Int? = null,
  public val maxStep: Int = 10,
  public val tags: ArbigentContentTags = setOf(),
  public val deviceFormFactor: ArbigentScenarioDeviceFormFactor = ArbigentScenarioDeviceFormFactor.Unspecified,
  // This is no longer used and will be removed in the future.
  public val cleanupData: CleanupData = CleanupData.Noop,
  public val imageAssertionHistoryCount: Int = 1,
  public val imageAssertions: List<ArbigentImageAssertion> = emptyList(),
  public val userPromptTemplate: String = UserPromptTemplate.DEFAULT_TEMPLATE,
  public val aiOptions: ArbigentAiOptions? = null,
  public val cacheOptions: ArbigentScenarioCacheOptions? = null,
  public val additionalActions: List<String>? = null,
  public val mcpOptions: ArbigentMcpOptions? = null,
  // Whether this leaf's task is replayed; see [ArbigentReplaySetting]. Not allowed on a call-form
  // scenario, like the other per-task execution options.
  public val replay: ArbigentReplaySetting = ArbigentReplaySetting.Default,
) {
  /** True when this scenario is a call to reusable scenarios instead of a goal-based leaf. */
  public fun isCallForm(): Boolean = uses != null || steps.isNotEmpty()

  /** Normalized call steps: `uses` is sugar for a single-entry `steps` list. */
  public fun callSteps(): List<ReusableStep> =
    if (uses != null) listOf(ReusableStep(uses = uses, withValues = withValues)) + steps
    else steps

  @Serializable
  public data class ReusableStep(
    public val uses: String,
    @SerialName("with")
    public val withValues: Map<String, String> = emptyMap(),
  )

  @Serializable
  public data class ReusableInput(
    public val required: Boolean = false,
    public val default: String? = null,
  )

  @Serializable
  public sealed interface CleanupData {
    @Serializable
    @SerialName("Noop")
    public data object Noop : CleanupData

    @Serializable
    @SerialName("Cleanup")
    public data class Cleanup(val packageName: String) : CleanupData
  }

  @Serializable
  public sealed interface InitializationMethod {
    @Serializable
    @SerialName("Back")
    public data class Back(
      val times: Int = 3
    ) : InitializationMethod

    @Serializable
    @SerialName("Wait")
    public data class Wait(
      val durationMs: Long
    ) : InitializationMethod

    @Serializable
    @SerialName("Noop")
    public data object Noop : InitializationMethod

    @Serializable
    @SerialName("LaunchApp")
    public data class LaunchApp(
      val packageName: String,
      val launchArguments: Map<String, @Contextual ArgumentValue> = emptyMap()
    ) : InitializationMethod {
      @Serializable
      public sealed interface ArgumentValue {
        public val value: Any

        @Serializable
        @SerialName("String")
        public data class StringVal(override val value: String) : ArgumentValue

        @Serializable
        @SerialName("Int")
        public data class IntVal(override val value: Int) : ArgumentValue

        @Serializable
        @SerialName("Boolean")
        public data class BooleanVal(override val value: Boolean) : ArgumentValue
      }
    }


    @Serializable
    @SerialName("CleanupData")
    public data class CleanupData(val packageName: String) : InitializationMethod

    @Serializable
    @SerialName("OpenLink")
    public data class OpenLink(val link: String) : InitializationMethod

    @Serializable
    @SerialName("MaestroYaml")
    public data class MaestroYaml(
        val scenarioId: String,
        val yamlContent: String? = null
    ) : InitializationMethod
  }
}


public class ArbigentProjectSerializer(
  private val fileSystem: FileSystem = object : FileSystem {}
) {
  private val yaml = Yaml(
    configuration = YamlConfiguration(
      strictMode = false,
      encodeDefaults = false,
      polymorphismStyle = PolymorphismStyle.Property
    ),
    serializersModule = SerializersModule {
      polymorphic(Any::class) {
        subclass(String::class)
        subclass(Int::class)
        subclass(Boolean::class)
      }
    }
  )

  /** Builds the whole text before opening [file], so a failure while encoding leaves the file as it was. */
  public fun save(projectFileContent: ArbigentProjectFileContent, file: File) {
    val text = encodeToFileText(projectFileContent)
    file.outputStream().use { fileSystem.writeText(it, text) }
  }

  /**
   * The text [save] writes: the encoded project plus the position comments `arbigent sort` would
   * add, so a file saved here is already in the form `arbigent sort --diff` accepts. The encoder
   * already writes scenarios in dependency order (callers pass them sorted), so this only adds
   * the comments; [encodeToString] stays the comment-free form used for change tracking.
   */
  @OptIn(ArbigentInternalApi::class)
  public fun encodeToFileText(projectFileContent: ArbigentProjectFileContent): String {
    val encoded = encodeToString(projectFileContent)
    return ArbigentScenarioSorter.sort(
      yamlText = encoded,
      content = projectFileContent,
      positionComments = projectFileContent.settings.positionComments,
    ).yaml
  }

  public fun load(file: File): ArbigentProjectFileContent {
    val result = load(file.inputStream())
    return result
  }

  internal fun load(yamlString: String): ArbigentProjectFileContent {
    return yaml.decodeFromString(ArbigentProjectFileContent.serializer(), yamlString)
      .also { it.validateProject() }
  }

  private fun load(inputStream: InputStream): ArbigentProjectFileContent {
    val jsonString = fileSystem.readText(inputStream)
    val projectFileContent =
      yaml.decodeFromString(ArbigentProjectFileContent.serializer(), jsonString)
    projectFileContent.validateProject()
    return projectFileContent
  }

  public fun encodeToString(projectFileContent: ArbigentProjectFileContent): String {
    return yaml.encodeToString(ArbigentProjectFileContent.serializer(), projectFileContent)
  }

  public fun save(projectResult: ArbigentProjectExecutionResult, file: File) {
    val outputStream = file.outputStream()
    val jsonString =
      ArbigentProjectExecutionResult.yaml.encodeToString(
        ArbigentProjectExecutionResult.serializer(),
        projectResult
      )
    fileSystem.writeText(outputStream, jsonString)
  }
}
