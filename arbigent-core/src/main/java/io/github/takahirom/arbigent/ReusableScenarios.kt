package io.github.takahirom.arbigent

/**
 * Thrown when a project file violates the scenario or reusable-scenario rules.
 * All violations are detected at load time so that a part is never silently skipped at runtime.
 *
 * [violations] keeps the individual lines so a caller that knows more about the source than the
 * core does — the CLI knows which file was loaded — can re-render the report with that context
 * via [arbigentValidationReport].
 */
public class ArbigentProjectValidationException(
  message: String,
  public val violations: List<String> = emptyList(),
) : RuntimeException(message)

/**
 * Renders validation [violations] as one report. [source] names where the content came from
 * (a file path) and is left out when the caller has nothing to name — the core never knows it.
 */
public fun arbigentValidationReport(violations: List<String>, source: String? = null): String =
  "Invalid project configuration" + (source?.let { " in $it" } ?: "") + ":\n" +
    violations.joinToString("\n") { "- $it" }

/**
 * Resolves `{{inputs.name}}` placeholders with values bound at the call site (`with:` + declared defaults).
 * Bare `{{name}}` placeholders are project variables and stay untouched here — they are resolved
 * at runtime by [GoalVariableResolver].
 */
public object ReusableInputsResolver {
  // (?<!\\) keeps escaped placeholders (\{{inputs.x}}) for GoalVariableResolver's escape handling.
  private val INPUT_PATTERN = """(?<!\\)\{\{\s*inputs\.([^}]+)\}\}""".toRegex()

  public fun resolve(text: String, bindings: Map<String, String>): String {
    return INPUT_PATTERN.replace(text) { matchResult ->
      val name = matchResult.groupValues[1].trim()
      bindings[name] ?: matchResult.value
    }
  }

  public fun containsInputPlaceholder(text: String): Boolean = INPUT_PATTERN.containsMatchIn(text)

  /** Input names referenced as {{inputs.name}} in the given text. */
  public fun referencedInputNames(text: String): Set<String> =
    INPUT_PATTERN.findAll(text).map { it.groupValues[1].trim() }.toSet()

  /** Breadcrumb label like `login (user=paid)` used in reports and the UI tree. */
  public fun breadcrumbLabel(reusableId: String, withValues: Map<String, String>): String =
    if (withValues.isEmpty()) reusableId
    else "$reusableId (${withValues.entries.joinToString(", ") { "${it.key}=${it.value}" }})"
}

/**
 * Load-time validation of a project file. Throws [ArbigentProjectValidationException] with all
 * violations joined, so the user can fix everything in one pass. Covers the reusable-scenario
 * rules and the `dependency` graph (duplicate scenario ids, dangling and cyclic references).
 */
public fun ArbigentProjectFileContent.validateProject() {
  val errors = ArbigentScenarioResolver.diagnoseDependencies(scenarioContents).map { it.message } +
    reusableScenarioErrors()
  if (errors.isNotEmpty()) {
    throw ArbigentProjectValidationException(arbigentValidationReport(errors), errors)
  }
}

private fun ArbigentProjectFileContent.reusableScenarioErrors(): List<String> {
  val errors = mutableListOf<String>()
  val reusableById = reusableScenarios.associateBy { it.id }

  fun validateNode(content: ArbigentScenarioContent, isReusable: Boolean) {
    val where = (if (isReusable) "reusableScenarios" else "scenarios") + " '" + content.id + "'"
    val isCall = content.isCallForm()

    if (isCall) {
      if (content.goal.isNotEmpty()) {
        errors += "$where: a call-form scenario (uses/steps) must not have a goal"
      }
      if (content.uses != null && content.steps.isNotEmpty()) {
        errors += "$where: use either 'uses' or 'steps', not both"
      }
      if (content.initializationMethods.isNotEmpty()) {
        errors += "$where: initializationMethods are not allowed on a call-form scenario; move them into the reusable leaf"
      }
      // A call-form scenario may carry imageAssertions: they are this call site's own
      // verification and run after the whole call. Reusable composites stay pure delegation —
      // verification belongs either to the scenario that owns the journey (the call site) or to
      // the leaf that promises a state, not to the wiring in between.
      if (content.imageAssertions.isNotEmpty() && isReusable) {
        errors += "$where: imageAssertions are not allowed on a reusable call-form scenario; put them on the calling scenario or the reusable leaf"
      }
      if (content.type.isExecution()) {
        errors += "$where: type Execution is not allowed on a call-form scenario; set it on the reusable leaf"
      }
      if (content.aiOptions != null || content.mcpOptions != null || content.cacheOptions != null || content.additionalActions != null) {
        errors += "$where: execution options (aiOptions/mcpOptions/cacheOptions/additionalActions) are not allowed on a call-form scenario; set them on the reusable leaf"
      }
      // Whether a task is replayed depends on what its goal checks, which the leaf decides and the
      // call site does not change.
      if (content.replay != ArbigentReplaySetting.Default) {
        errors += "$where: replay is not allowed on a call-form scenario; set it on the reusable leaf"
      }
      // Fields with non-null defaults can only be checked against their default values;
      // an explicitly-written default is indistinguishable after decoding and is accepted.
      if (content.maxStep != 10) {
        errors += "$where: maxStep is not allowed on a call-form scenario; set it on the reusable leaf"
      }
      if (content.imageAssertionHistoryCount != 1) {
        errors += "$where: imageAssertionHistoryCount is not allowed on a call-form scenario; set it on the reusable leaf"
      }
      if (content.userPromptTemplate != UserPromptTemplate.DEFAULT_TEMPLATE) {
        errors += "$where: userPromptTemplate is not allowed on a call-form scenario; set it on the reusable leaf"
      }
      @Suppress("DEPRECATION")
      if (content.initializeMethods != ArbigentScenarioContent.InitializationMethod.Noop) {
        errors += "$where: initializeMethods are not allowed on a call-form scenario; move them into the reusable leaf"
      }
    } else {
      // Empty-goal leaves are only rejected in reusableScenarios (a new namespace with no
      // legacy files); ordinary scenarios could always be saved with an empty goal (WIP).
      if (content.goal.isEmpty() && isReusable) {
        errors += "$where: a reusable scenario must have a goal, uses, or steps"
      }
      if (content.withValues.isNotEmpty()) {
        errors += "$where: 'with' requires 'uses'"
      }
    }

    if (isReusable) {
      if (content.dependencyId != null) {
        errors += "$where: 'dependency' is not allowed on a reusable scenario; express prerequisites at the call site"
      }
      if (content.tags.isNotEmpty()) {
        errors += "$where: 'tags' are not allowed on a reusable scenario"
      }
      if (RESERVED_ID_CHARS.any { content.id.contains(it) }) {
        errors += "$where: reusable scenario ids must not contain '/', '#', or '@' (reserved for future cross-file references)"
      }
    } else {
      if (content.inputs.isNotEmpty()) {
        errors += "$where: 'inputs' can only be declared on reusableScenarios entries"
      }
    }

    // {{inputs.*}} may only appear in reusable definitions and only for declared inputs.
    val referencedInputs = ReusableInputsResolver.referencedInputNames(content.goal) +
      content.imageAssertions.flatMap { ReusableInputsResolver.referencedInputNames(it.assertionPrompt) } +
      content.effectiveInitializationMethods().flatMap { method ->
        // Keep in sync with resolveInitializationInputs in ArbigentProjectSerializer.kt.
        when (method) {
          is ArbigentScenarioContent.InitializationMethod.LaunchApp ->
            listOf(method.packageName) + method.launchArguments.values.mapNotNull {
              (it as? ArbigentScenarioContent.InitializationMethod.LaunchApp.ArgumentValue.StringVal)?.value
            }
          is ArbigentScenarioContent.InitializationMethod.CleanupData -> listOf(method.packageName)
          is ArbigentScenarioContent.InitializationMethod.OpenLink -> listOf(method.link)
          is ArbigentScenarioContent.InitializationMethod.MaestroYaml ->
            listOfNotNull(method.effectiveYamlText(fixedScenarios))
          else -> emptyList()
        }
      }.flatMap { ReusableInputsResolver.referencedInputNames(it) }
    if (isReusable) {
      (referencedInputs - content.inputs.keys).forEach {
        errors += "$where: '{{inputs.$it}}' is not declared in inputs"
      }
    } else if (referencedInputs.isNotEmpty()) {
      errors += "$where: '{{inputs.*}}' can only be used inside reusable scenario definitions"
    }

    // Call sites: references must resolve, with-keys must be declared, required inputs must be bound.
    content.callSteps().forEach { step ->
      if (RESERVED_ID_CHARS.any { step.uses.contains(it) }) {
        errors += "$where: uses '${step.uses}' must not contain '/', '#', or '@' (reserved for future cross-file references)"
        return@forEach
      }
      val target = reusableById[step.uses]
      if (target == null) {
        errors += "$where: uses '${step.uses}' is not defined in reusableScenarios"
        return@forEach
      }
      (step.withValues.keys - target.inputs.keys).forEach {
        errors += "$where: with key '$it' is not declared in inputs of '${step.uses}'"
      }
      target.inputs.forEach { (name, input) ->
        if (input.required && input.default == null && !step.withValues.containsKey(name)) {
          errors += "$where: required input '$name' of '${step.uses}' is not provided via 'with'"
        }
      }
      // {{inputs.*}} inside with-values is explicit propagation; only valid when the caller declares them.
      step.withValues.values.flatMap { ReusableInputsResolver.referencedInputNames(it) }.toSet()
        .minus(content.inputs.keys)
        .forEach {
          errors += "$where: with value references '{{inputs.$it}}' which is not declared in this scenario's inputs"
        }
    }
  }

  reusableScenarios.groupBy { it.id }.filterValues { it.size > 1 }.forEach { (id, declarations) ->
    errors += "reusableScenarios '$id': duplicate id (declared ${declarations.size} times)"
  }

  scenarioContents.forEach { validateNode(it, isReusable = false) }
  reusableScenarios.forEach { validateNode(it, isReusable = true) }

  // Cycle detection over composite references.
  val visitState = mutableMapOf<String, Int>() // 0 = visiting, 1 = done
  fun visit(id: String, path: List<String>) {
    when (visitState[id]) {
      0 -> {
        // Same shape as ArbigentScenarioDiagnostic.CyclicReusable: attributed to the cycle's start.
        val cycle = (path + id).dropWhile { it != id }
        errors += "reusableScenarios '$id': cyclic reusable reference: " +
          cycle.joinToString(" -> ")
        return
      }
      1 -> return
    }
    visitState[id] = 0
    reusableById[id]?.callSteps()?.forEach { step ->
      if (reusableById.containsKey(step.uses)) {
        visit(step.uses, path + id)
      }
    }
    visitState[id] = 1
  }
  reusableScenarios.forEach { visit(it.id, emptyList()) }

  return errors
}

private val RESERVED_ID_CHARS = listOf("/", "#", "@")
