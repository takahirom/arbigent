package io.github.takahirom.arbigent.sample.test

import io.github.takahirom.arbigent.*
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import maestro.orchestra.MaestroCommand
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The disk cache keeps its index in memory, so it is only right about which files exist while it is
 * the one deleting them. These cover who shares it, and what happens when a file is gone anyway.
 */
class DiskDecisionCacheTest {
  private val originalCacheDir = ArbigentFiles.cacheDir
  private val temporaryCacheDir = Files.createTempDirectory("arbigent-decision-cache").toFile()
  private val cachedFiles get() = File(ArbigentFiles.cacheDir, "files")

  @BeforeTest
  fun useTemporaryCacheDir() {
    ArbigentFiles.cacheDir = temporaryCacheDir
  }

  @AfterTest
  fun restoreCacheDir() {
    ArbigentFiles.cacheDir = originalCacheDir
    temporaryCacheDir.deleteRecursively()
  }

  @Test
  fun `scenarios of one project share one cache`() = runTest {
    val ai = ScriptedAi { GoalAchievedAgentAction() }
    val project = project(ai, scenarioYaml("first"), scenarioYaml("second"))

    project.scenarios.forEach { project.execute(it) }

    assertEquals(1, ai.decisionCount, "the second scenario should reuse what the first one cached")
  }

  @Test
  fun `a scenario still retries after an earlier one purged a step they share`() = runTest {
    cacheSharedStep()
    val ai = ScriptedAi { FailedAgentAction() }
    val project = project(
      ai,
      scenarioYaml("first"),
      scenarioYaml("second", maxRetry = 1),
    )
    assertFailsWith<FailedToArchiveException> { project.execute(project.scenarios[0]) }
    assertEquals(0, ai.decisionCount, "the first scenario should have run from the cache")

    assertFailsWith<FailedToArchiveException> { project.execute(project.scenarios[1]) }

    assertEquals(2, ai.decisionCount, "the second scenario should have used its retry")
  }

  @Test
  fun `a purge that fails does not stop the retry`() = runTest {
    var screenshotCount = 0
    var screenshotCountOfFirstAttempt = 0
    val device = object : ArbigentDevice by FakeDevice() {
      private val delegate = FakeDevice()
      override fun executeActions(actions: List<MaestroCommand>) {
        screenshotCount += actions.count { it.takeScreenshotCommand != null }
        delegate.executeActions(actions)
      }
    }
    val ai = ScriptedAi { decisionCount ->
      if (decisionCount == 1) {
        BackPressAgentAction()
      } else {
        if (decisionCount == 2) {
          replaceCachedFileWithUndeletableOne()
          screenshotCountOfFirstAttempt = screenshotCount
        }
        FailedAgentAction()
      }
    }
    val project = project(ai, scenarioYaml("only", maxRetry = 1), device = device)

    assertFailsWith<FailedToArchiveException> { project.execute(project.scenarios.single()) }

    // Not the number of decisions: what the broken file does to later lookups is up to kache.
    assertTrue(screenshotCount > screenshotCountOfFirstAttempt, "the retry should have read the screen again")
  }

  @Test
  fun `a failed scenario that opted out of the cache leaves the entries of others`() = runTest {
    val ai = ScriptedAi { decisionCount ->
      if (decisionCount == 1) GoalAchievedAgentAction() else FailedAgentAction()
    }
    val project = project(
      ai,
      scenarioYaml("first"),
      scenarioYaml("opted-out", forceCacheDisabled = true),
      scenarioYaml("last"),
    )

    project.execute(project.scenarios[0])
    assertFailsWith<FailedToArchiveException> { project.execute(project.scenarios[1]) }
    project.execute(project.scenarios[2])

    assertEquals(2, ai.decisionCount, "the last scenario should reuse what the first one cached")
  }

  @Test
  fun `a cached MCP action is only used by a scenario that enables its tool`() = runTest {
    val input = decisionInput()
    val tool = MCPTool(Tool(name = "tool"), serverName = "server")
    val toolAction = ExecuteMcpToolAgentAction(tool, ExecuteToolArgs(JsonObject(emptyMap())))
    suspend fun decideWith(tools: List<MCPTool>?) = decideWithCached(toolAction, input.copy(mcpTools = tools))

    assertEquals(toolAction, decideWith(listOf(tool)))
    assertIs<FailedAgentAction>(decideWith(listOf(tool.copy(serverName = "other"))))
    assertIs<FailedAgentAction>(decideWith(listOf(tool.copy(tool = Tool(name = "other")))))
    assertIs<FailedAgentAction>(decideWith(emptyList()))
    assertIs<FailedAgentAction>(decideWith(null))
  }

  @Test
  fun `a cached action is only used by a scenario that allows its type`() = runTest {
    val input = decisionInput()
    val tap = ClickAtCoordinates(x = 1, y = 2)

    assertEquals(
      tap,
      decideWithCached(tap, input.copy(agentActionTypes = input.agentActionTypes + ClickAtCoordinates))
    )
    assertIs<FailedAgentAction>(decideWithCached(tap, input))
  }

  @Test
  fun `an entry whose file is gone can be removed and leaves the others usable`() = runTest {
    val cache = ArbigentAiDecisionCache.Disk.create()
    cache.set("gone", decision("gone"))
    val goneFile = cachedFiles.listFiles()!!.single()
    cache.set("kept", decision("kept"))
    assertTrue(goneFile.delete())

    cache.remove("gone")

    assertNull(cache.get("gone"))
    // Opened again as the next run would: an index still naming the missing file gets everything wiped.
    assertNotNull(ArbigentAiDecisionCache.Disk.create().get("kept"))
  }

  @Test
  fun `an entry whose file is gone is a cache miss`() = runTest {
    val cache = ArbigentAiDecisionCache.Disk.create()
    cache.set("gone", decision("gone"))
    assertTrue(cachedFiles.listFiles()!!.single().delete())

    assertNull(cache.get("gone"))
  }

  @Test
  fun `an empty file is a cache miss`() = runTest {
    val cache = ArbigentAiDecisionCache.Disk.create()
    cache.set("empty", decision("empty"))
    cachedFiles.listFiles()!!.single().writeText("")

    assertNull(cache.get("empty"))
  }

  @Test
  fun `the cache keeps working after its directory was cleared`() = runTest {
    val cache = ArbigentAiDecisionCache.Disk.create()
    cache.set("entry", decision("entry"))
    assertTrue(cachedFiles.deleteRecursively())

    cache.set("new", decision("new"))

    assertNotNull(cache.get("new"))
    assertNull(cache.get("entry"))
  }

  /** What a scenario with the default settings asks the AI. */
  private suspend fun TestScope.decisionInput(): ArbigentAi.DecisionInput {
    val ai = ScriptedAi { GoalAchievedAgentAction() }
    val project = project(ai, scenarioYaml("any", forceCacheDisabled = true))
    project.execute(project.scenarios.single())
    return ai.lastInput!!
  }

  /** Decides [input] with [cachedAction] in the cache and an AI that answers [FailedAgentAction]. */
  private suspend fun decideWithCached(
    cachedAction: ArbigentAgentAction,
    input: ArbigentAi.DecisionInput,
  ): ArbigentAgentAction {
    val cache = ArbigentAiDecisionCache.Disk.create()
    cache.set(input.cacheKey, decision(input.cacheKey, cachedAction))
    return ArbigentDecisionCacheInterceptor(cache, ArbigentScenarioCacheOptions())
      .intercept(input) { decision(it.cacheKey, FailedAgentAction()) }
      .agentActions.single()
  }

  private fun replaceCachedFileWithUndeletableOne() {
    val cachedFile = cachedFiles.listFiles()!!.first { it.isFile && it.length() > 0 }
    assertTrue(cachedFile.delete())
    // A directory with something in it cannot be deleted as a file.
    assertTrue(File(cachedFile, "child").mkdirs())
  }

  /** Leaves a failing first step of [scenarioYaml] in the cache directory, as an earlier run would. */
  private suspend fun TestScope.cacheSharedStep() {
    val ai = ScriptedAi { GoalAchievedAgentAction() }
    val project = project(ai, scenarioYaml("earlier-run", forceCacheDisabled = true))
    project.execute(project.scenarios.single())
    val key = ai.lastInput!!.cacheKey
    ArbigentAiDecisionCache.Disk.create().set(key, decision(key, FailedAgentAction()))
  }

  private fun scenarioYaml(
    id: String,
    maxRetry: Int = 0,
    forceCacheDisabled: Boolean = false,
  ) = """
    |- id: "$id"
    |  goal: "Open the menu"
    |  maxRetry: $maxRetry
    |  cacheOptions:
    |    forceCacheDisabled: $forceCacheDisabled
  """.trimMargin()

  private fun TestScope.project(
    ai: ArbigentAi,
    vararg scenarios: String,
    device: ArbigentDevice = FakeDevice(),
  ): ArbigentProject {
    val file = File(ArbigentFiles.cacheDir, "project.yml")
    file.writeText(
      """
      |settings:
      |  cacheStrategy:
      |    aiDecisionCacheStrategy:
      |      type: "Disk"
      |scenarios:
      |""".trimMargin() + scenarios.joinToString("\n") + "\n"
    )
    return ArbigentProject(
      file = file,
      aiFactory = { ai },
      deviceFactory = { device },
      appSettings = DefaultArbigentAppSettings,
      dispatcher = coroutineContext[CoroutineDispatcher]!!,
    )
  }

  private fun decision(cacheKey: String, action: ArbigentAgentAction = GoalAchievedAgentAction()) =
    ArbigentAi.DecisionOutput(
      listOf(action),
      ArbigentContextHolder.Step(
        stepId = "stepId",
        agentAction = action,
        cacheKey = cacheKey,
        screenshotFilePath = "screenshot.png",
      ),
    )

  private inner class ScriptedAi(
    private val nextAction: (decisionCount: Int) -> ArbigentAgentAction,
  ) : ArbigentAi by FakeAi() {
    var decisionCount = 0
      private set
    var lastInput: ArbigentAi.DecisionInput? = null
      private set

    override fun decideAgentActions(decisionInput: ArbigentAi.DecisionInput): ArbigentAi.DecisionOutput {
      decisionCount++
      lastInput = decisionInput
      return decision(decisionInput.cacheKey, nextAction(decisionCount))
    }
  }
}
