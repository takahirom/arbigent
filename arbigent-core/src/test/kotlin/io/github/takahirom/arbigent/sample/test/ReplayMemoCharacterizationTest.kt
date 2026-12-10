package io.github.takahirom.arbigent.sample.test

import io.github.takahirom.arbigent.*
import io.github.takahirom.arbigent.result.ArbigentStepSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Characterizes (pins the CURRENT behavior of) how memo flows through replayWithFallback, for a
 * goal like "write the title into memo before selecting it, then check the player shows the same
 * title". The title on screen changes between runs: "program=A" when the trace was recorded,
 * "program=B" now. Each AI decision writes the title it currently sees into memo.
 *
 * ① still describes the current behavior. ② describes the fix: the AI that takes over is told
 * that the replayed memo comes from the recorded run.
 */
class ReplayMemoCharacterizationTest {
  private val originalTraceDir = ArbigentFiles.traceDir

  @AfterTest
  fun restoreTraceDir() {
    ArbigentFiles.traceDir = originalTraceDir
  }

  private var titleOnScreen = "A"
  private var aiDecisions = 0
  private var failNextAssertion = false
  private val firstPromptsSeenByAi = mutableListOf<String>()

  private fun config() = AgentConfig {
    deviceFactory { FakeDevice() }
    aiFactory { FakeAi() }
    addInterceptor(object : ArbigentDecisionInterceptor {
      override suspend fun intercept(
        decisionInput: ArbigentAi.DecisionInput,
        chain: ArbigentDecisionInterceptor.Chain,
      ): ArbigentAi.DecisionOutput {
        aiDecisions++
        if (decisionInput.contextHolder.countMeaningfulActions() == 0) {
          firstPromptsSeenByAi += decisionInput.contextHolder.prompt("", "", ArbigentAiOptions())
        }
        val output = chain.proceed(decisionInput)
        return output.copy(
          step = output.step.copy(stepId = decisionInput.stepId, memo = "program=$titleOnScreen"),
        )
      }
    })
    addInterceptor(object : ArbigentImageAssertionInterceptor {
      override fun intercept(
        imageAssertionInput: ArbigentAi.ImageAssertionInput,
        chain: ArbigentImageAssertionInterceptor.Chain,
      ): ArbigentAi.ImageAssertionOutput {
        if (!failNextAssertion) return chain.proceed(imageAssertionInput)
        failNextAssertion = false
        return ArbigentAi.ImageAssertionOutput(
          listOf(ArbigentAi.ImageAssertionResult("prompt", isPassed = false, fulfillmentPercent = 0, explanation = "x")),
        )
      }
    })
  }

  private fun scenario() = ArbigentScenario(
    id = "scenario",
    // Room for 2 replayed + 3 AI-decided actions, so the trace written after a fallback is kept.
    agentTasks = listOf(ArbigentAgentTask("task-1", "goal", config(), maxStep = 5)),
    maxStepCount = 5,
    tags = setOf(),
    isLeaf = true,
    replayRecording = ArbigentReplayRecording.Always,
  )

  // ① A clean replay asks the AI nothing, so nothing in this run records or compares the title.
  // The replayed steps still show the title the RECORDING run saw, as if it were observed now.
  @Test
  fun `a clean replay never asks the AI and replays the recorded memo as this run's`() = runTest {
    ArbigentFiles.traceDir = Files.createTempDirectory("arbigent-replay-memo-1").toFile()
    val dispatcher = coroutineContext[CoroutineDispatcher]!!
    ArbigentScenarioExecutor(dispatcher).execute(scenario(), MCPClient())
    advanceUntilIdle()

    titleOnScreen = "B"
    aiDecisions = 0
    val executor = ArbigentScenarioExecutor(dispatcher)
    executor.execute(scenario(), MCPClient())
    advanceUntilIdle()

    assertTrue(executor.isGoalAchieved(), "the replayed scenario passes")
    assertEquals(0, aiDecisions, "no AI decision ran, so the goal's memo check never ran")
    val steps = executor.taskAssignments().single().agent.latestArbigentContext()!!.steps()
    val replayed = steps.filter { it.stepSource == ArbigentStepSource.Replay && it.agentAction != null }
    assertEquals(3, replayed.size)
    assertEquals(listOf("program=A"), replayed.map { it.memo }.distinct(),
      "replayed steps carry the memo recorded in the previous run, not anything seen now")
    assertTrue(replayed.first().getResult().summary.contains("memo: program=A"),
      "the report shows the stale memo for this run")
  }

  // ② A task-level fallback seeds the AI with the replayed steps, memo included. The memo is the
  // recorded run's, so each replayed step is marked and the prompt says once what the mark means.
  @Test
  fun `a task-level fallback tells the AI the replayed memo comes from the recorded run`() = runTest {
    ArbigentFiles.traceDir = Files.createTempDirectory("arbigent-replay-memo-2").toFile()
    val dispatcher = coroutineContext[CoroutineDispatcher]!!
    ArbigentScenarioExecutor(dispatcher).execute(scenario(), MCPClient())
    advanceUntilIdle()

    titleOnScreen = "B"
    failNextAssertion = true
    firstPromptsSeenByAi.clear()
    val executor = ArbigentScenarioExecutor(dispatcher)
    executor.execute(scenario(), MCPClient())
    advanceUntilIdle()

    assertTrue(executor.isGoalAchieved())
    val replacementFirstPrompt = firstPromptsSeenByAi.single()
    val replayedBlocks = replacementFirstPrompt.split(Regex("(?=Step \\d+\\. )"))
      .filter { it.contains("memo: program=A") }
    assertEquals(2, replayedBlocks.size, replacementFirstPrompt)
    assertTrue(replayedBlocks.all { it.startsWith("Step ") && it.lineSequence().first().endsWith("[replayed]") },
      "every step carrying the recorded memo is marked:\n$replacementFirstPrompt")
    assertEquals(1, replacementFirstPrompt.split("Steps marked [replayed] were replayed").size - 1,
      "the meaning of the mark is said once:\n$replacementFirstPrompt")
    assertFalse(replacementFirstPrompt.contains("program=B"),
      "the title on screen now was never observed before the replacement's first decision")

    // The stale memo is also written back into the trace through the replayed prefix.
    val trace = Json { useArrayPolymorphism = true }.decodeFromString<ArbigentReplayTrace>(
      ArbigentFiles.traceDir.listFiles().orEmpty().single().readText(),
    )
    assertEquals(
      listOf("program=A", "program=A", "program=B", "program=B", "program=B"),
      trace.steps.map { it.decisionOutput.step.memo },
    )
  }
}
