package io.github.takahirom.arbigent.sample.test

import io.github.takahirom.arbigent.*
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
      scenarioYaml("second", maxRetry = 1, forceCacheDisabled = true),
    )
    assertFailsWith<FailedToArchiveException> { project.execute(project.scenarios[0]) }
    assertEquals(0, ai.decisionCount, "the first scenario should have run from the cache")

    assertFailsWith<FailedToArchiveException> { project.execute(project.scenarios[1]) }

    assertEquals(2, ai.decisionCount, "the second scenario should have used its retry")
  }

  @Test
  fun `a purge that fails does not stop the retry`() = runTest {
    cacheSharedStep()
    val ai = ScriptedAi { FailedAgentAction() }
    val project = project(
      ai,
      scenarioYaml("only", maxRetry = 1, forceCacheDisabled = true),
    )
    // With a file where the directory was, the cache can neither read the entry nor replace it.
    assertTrue(cachedFiles.deleteRecursively())
    assertTrue(cachedFiles.createNewFile())

    assertFailsWith<FailedToArchiveException> { project.execute(project.scenarios.single()) }

    assertEquals(2, ai.decisionCount)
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
  fun `the cache keeps working after its directory was cleared`() = runTest {
    val cache = ArbigentAiDecisionCache.Disk.create()
    cache.set("entry", decision("entry"))
    assertTrue(cachedFiles.deleteRecursively())

    assertNull(cache.get("entry"))

    cache.set("entry", decision("entry"))
    assertNotNull(cache.get("entry"))
  }

  /** Leaves a failing first step of [scenarioYaml] in the cache directory, as an earlier run would. */
  private suspend fun TestScope.cacheSharedStep() {
    val ai = ScriptedAi { GoalAchievedAgentAction() }
    val project = project(ai, scenarioYaml("earlier-run", forceCacheDisabled = true))
    project.execute(project.scenarios.single())
    val key = ai.lastCacheKey!!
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

  private fun TestScope.project(ai: ArbigentAi, vararg scenarios: String): ArbigentProject {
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
      deviceFactory = { FakeDevice() },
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
    private val nextAction: () -> ArbigentAgentAction,
  ) : ArbigentAi by FakeAi() {
    var decisionCount = 0
      private set
    var lastCacheKey: String? = null
      private set

    override fun decideAgentActions(decisionInput: ArbigentAi.DecisionInput): ArbigentAi.DecisionOutput {
      decisionCount++
      lastCacheKey = decisionInput.cacheKey
      return decision(decisionInput.cacheKey, nextAction())
    }
  }
}
