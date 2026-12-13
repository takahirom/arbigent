package io.github.takahirom.arbigent.sample.test

import io.github.takahirom.arbigent.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** How a leaf's `replay` key resolves, together with the project's `replayWithFallback`, per task. */
class LeafReplaySettingTest {
  private val serializer = ArbigentProjectSerializer()

  private fun load(yaml: String): ArbigentProjectFileContent = serializer.load(yaml.trimIndent())

  private fun ArbigentProjectFileContent.scenarioOf(scenarioId: String) =
    scenarioContents.createArbigentScenario(
      projectSettings = settings,
      scenario = scenarioContents.first { it.id == scenarioId },
      aiFactory = { FakeAi() },
      deviceFactory = { FakeDevice() },
      aiDecisionCache = ArbigentAiDecisionCache.Disabled,
      fixedScenarios = fixedScenarios,
      reusableScenarios = reusableScenarios,
    )

  /** Three chained leaves, the last one asserting, with [replays] as their `replay` keys ("" for unset). */
  private fun chain(projectReplays: Boolean, vararg replays: String): ArbigentProjectFileContent {
    fun replayLine(value: String) = if (value.isEmpty()) "" else "\n  replay: \"$value\""
    return load(
      """
settings:
  cacheStrategy:
    replayWithFallback: $projectReplays
scenarios:
- id: "first"
  goal: "First"${replayLine(replays[0])}
- id: "second"
  dependency: "first"
  goal: "Second"${replayLine(replays[1])}
- id: "third"
  dependency: "second"
  goal: "Third"${replayLine(replays[2])}
  imageAssertions:
  - assertionPrompt: "The third screen is shown"
      """,
    )
  }

  // ----- Serialization -----

  @Test
  fun eachValueLoads() {
    val project = load(
      """
      scenarios:
      - id: "unset"
        goal: "Unset"
      - id: "default"
        goal: "Default"
        replay: "default"
      - id: "disabled"
        goal: "Disabled"
        replay: "disabled"
      - id: "enabled"
        goal: "Enabled"
        replay: "enabled"
      """,
    )
    assertEquals(
      listOf(
        ArbigentReplaySetting.Default,
        ArbigentReplaySetting.Default,
        ArbigentReplaySetting.Disabled,
        ArbigentReplaySetting.Enabled,
      ),
      project.scenarioContents.map { it.replay },
    )
  }

  @Test
  fun theDefaultIsNotWrittenAndOtherValuesSurviveSaving() {
    val project = load(
      """
      scenarios:
      - id: "unset"
        goal: "Unset"
      - id: "disabled"
        goal: "Disabled"
        replay: "disabled"
      """,
    )
    val text = serializer.encodeToString(project)
    assertEquals(1, Regex("""\breplay:""").findAll(text).count(), text)
    assertTrue(text.contains("replay: \"disabled\""), text)
    assertEquals(
      listOf(ArbigentReplaySetting.Default, ArbigentReplaySetting.Disabled),
      serializer.load(text).scenarioContents.map { it.replay },
    )
  }

  @Test
  fun anUnknownValueFailsTheLoad() {
    assertFailsWith<Exception> {
      load(
        """
        scenarios:
        - id: "typo"
          goal: "Typo"
          replay: "off"
        """,
      )
    }
  }

  // ----- Resolution -----

  @Test
  fun withEveryLeafUnsetTheProjectDecides() {
    val on = chain(projectReplays = true, "", "", "").scenarioOf("third")
    assertEquals(ArbigentReplayTraces.Recorded, on.replayTraces)
    assertEquals(3, on.replayedTaskCount)

    val off = chain(projectReplays = false, "", "", "").scenarioOf("third")
    assertEquals(ArbigentReplayTraces.NotRecorded, off.replayTraces)
    assertEquals(0, off.replayedTaskCount)
  }

  @Test
  fun aDisabledLeafReplaysOnlyTheTasksBeforeIt() {
    val scenario = chain(projectReplays = true, "", "disabled", "").scenarioOf("third")
    assertEquals(ArbigentReplayTraces.Recorded, scenario.replayTraces)
    assertEquals(1, scenario.replayedTaskCount)
    assertEquals(
      listOf(ArbigentTaskReplay.Replayed, ArbigentTaskReplay.AiDriven, ArbigentTaskReplay.Replayed),
      scenario.agentTasks.map { it.replay },
    )
  }

  /** Recorded all the same, so that removing the `disabled` replays on the next run. */
  @Test
  fun aDisabledFirstLeafReplaysNothingButStillRecords() {
    val scenario = chain(projectReplays = true, "disabled", "", "").scenarioOf("third")
    assertEquals(ArbigentReplayTraces.Recorded, scenario.replayTraces)
    assertEquals(0, scenario.replayedTaskCount)
  }

  @Test
  fun enabledLeavesOverrideAProjectThatDoesNotReplay() {
    val scenario = chain(projectReplays = false, "enabled", "enabled", "").scenarioOf("third")
    assertEquals(ArbigentReplayTraces.Recorded, scenario.replayTraces)
    assertEquals(2, scenario.replayedTaskCount)
  }

  /**
   * The unset first leaf follows the project, which does not replay, so nothing replays and the
   * later `enabled` cannot take effect. Nothing is recorded either: recording only because of an
   * ineffective key would write traces that are never read.
   */
  @Test
  fun anEnabledLeafAfterOneThatIsNotReplayedHasNoEffect() {
    val logs = mutableListOf<String>()
    val originalPrintLogger = printLogger
    printLogger = { logs += it }
    val scenario = try {
      chain(projectReplays = false, "", "enabled", "").scenarioOf("third")
    } finally {
      printLogger = originalPrintLogger
    }
    assertEquals(ArbigentReplayTraces.NotRecorded, scenario.replayTraces)
    assertEquals(0, scenario.replayedTaskCount)
    assertTrue(
      logs.any { it.contains("replay: enabled on 'second'") && it.contains("has no effect") },
      logs.joinToString("\n"),
    )
  }

  /** The image assertions are what verifies a replayed run, whatever the leaves say. */
  @Test
  fun enabledDoesNotReplayAScenarioWithoutImageAssertions() {
    val project = load(
      """
      scenarios:
      - id: "unverified"
        goal: "Do something"
        replay: "enabled"
      """,
    )
    val scenario = project.scenarioOf("unverified")
    assertEquals(ArbigentReplayTraces.NotRecorded, scenario.replayTraces)
    assertEquals(0, scenario.replayedTaskCount)
  }

  // ----- Reusable scenarios -----

  /** The setting belongs to the leaf, so every scenario that calls it gets it. */
  @Test
  fun aReusableLeafCarriesItsSettingIntoEveryCaller() {
    val project = load(
      """
      settings:
        cacheStrategy:
          replayWithFallback: true
      scenarios:
      - id: "caller-a"
        steps:
        - uses: "open"
        - uses: "compare"
        imageAssertions:
        - assertionPrompt: "A is shown"
      - id: "caller-b"
        steps:
        - uses: "open"
        - uses: "compare"
        - uses: "open"
        imageAssertions:
        - assertionPrompt: "B is shown"
      reusableScenarios:
      - id: "open"
        goal: "Open the screen"
      - id: "compare"
        goal: "Compare what is shown with the memo"
        replay: "disabled"
      """,
    )
    assertEquals(1, project.scenarioOf("caller-a").replayedTaskCount)
    assertEquals(1, project.scenarioOf("caller-b").replayedTaskCount)
  }

  @Test
  fun replayOnACallFormScenarioFailsTheLoad() {
    val error = assertFailsWith<ArbigentProjectValidationException> {
      load(
        """
        scenarios:
        - id: "caller"
          uses: "part"
          replay: "disabled"
        reusableScenarios:
        - id: "part"
          goal: "Do something"
        """,
      )
    }
    assertTrue(
      error.message!!.contains("replay is not allowed on a call-form scenario"),
      error.message,
    )
  }

  @Test
  fun replayOnAReusableLeafIsAllowed() {
    val project = load(
      """
      scenarios:
      - id: "caller"
        uses: "part"
      reusableScenarios:
      - id: "part"
        goal: "Do something"
        replay: "disabled"
      """,
    )
    assertFalse(project.reusableScenarios.single().isCallForm())
    assertEquals(ArbigentReplaySetting.Disabled, project.reusableScenarios.single().replay)
  }
}
