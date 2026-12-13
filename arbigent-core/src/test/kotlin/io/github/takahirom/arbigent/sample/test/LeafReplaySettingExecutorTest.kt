package io.github.takahirom.arbigent.sample.test

import io.github.takahirom.arbigent.*
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A task that is not replayed ([ArbigentTaskReplay.AiDriven]) cuts the scenario in two: the tasks
 * before it replay, and it and every task after it run under the AI. The screen an AI-driven task
 * ends on need not be the one the next task's recording starts from, so replaying after it would
 * lean on a divergence fallback every run.
 */
class LeafReplaySettingExecutorTest {
  private val originalTraceDir = ArbigentFiles.traceDir

  @AfterTest
  fun restoreTraceDir() {
    ArbigentFiles.traceDir = originalTraceDir
  }

  /** One task's agent, counting what it asks the AI and how often it runs. */
  private class TaskProbe {
    var executions = 0
    var decisions = 0

    // The execution (1-based, counted by [executions]) whose decisions never reach the goal.
    var failingExecution = 0
    var failNextAssertion = false

    val config = AgentConfig {
      deviceFactory { FakeDevice() }
      aiFactory { FakeAi() }
      addInterceptor(object : ArbigentExecutionInterceptor {
        override suspend fun intercept(
          executeInput: ArbigentAgent.ExecuteInput,
          chain: ArbigentExecutionInterceptor.Chain,
        ): ArbigentAgent.ExecutionResult {
          executions++
          return chain.proceed(executeInput)
        }
      })
      addInterceptor(object : ArbigentDecisionInterceptor {
        override suspend fun intercept(
          decisionInput: ArbigentAi.DecisionInput,
          chain: ArbigentDecisionInterceptor.Chain,
        ): ArbigentAi.DecisionOutput {
          decisions++
          val output = chain.proceed(decisionInput).withStepIdOf(decisionInput)
          if (executions != failingExecution) return output
          val click = ClickWithTextAgentAction("text")
          return output.copy(agentActions = listOf(click), step = output.step.copy(agentAction = click))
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
            listOf(
              ArbigentAi.ImageAssertionResult(
                assertionPrompt = "prompt",
                isPassed = false,
                fulfillmentPercent = 0,
                explanation = "explanation",
              ),
            ),
          )
        }
      })
    }

    fun reset() {
      executions = 0
      decisions = 0
    }
  }

  private fun scenario(
    probes: List<TaskProbe>,
    replays: List<ArbigentTaskReplay>,
    maxRetry: Int = 3,
  ) = ArbigentScenario(
    id = "scenario",
    agentTasks = probes.zip(replays).mapIndexed { index, (probe, replay) ->
      // The Fake AI decides two actions and then the goal.
      ArbigentAgentTask("task-${index + 1}", "goal${index + 1}", probe.config, maxStep = 5, replay = replay)
    },
    maxStepCount = 10,
    maxRetry = maxRetry,
    tags = setOf(),
    isLeaf = true,
    replayRecording = ArbigentReplayRecording.Always,
  )

  private suspend fun TestScope.run(scenario: ArbigentScenario): ArbigentScenarioExecutor {
    val executor = ArbigentScenarioExecutor(coroutineContext[CoroutineDispatcher]!!)
    executor.execute(scenario, MCPClient())
    advanceUntilIdle()
    return executor
  }

  private fun traceFiles(): List<File> = ArbigentFiles.traceDir.listFiles().orEmpty().toList()

  private fun traceFileOfTask(taskIndex: Int): File =
    traceFiles().single { """"taskIndex"\s*:\s*$taskIndex\b""".toRegex().containsMatchIn(it.readText()) }

  @Test
  fun `a first task that is not replayed runs every task under the AI, and every trace is still recorded`() =
    runTest {
      ArbigentFiles.traceDir = Files.createTempDirectory("arbigent-leaf-replay-first").toFile()
      val probes = List(3) { TaskProbe() }
      val replays = listOf(ArbigentTaskReplay.AiDriven, ArbigentTaskReplay.Replayed, ArbigentTaskReplay.Replayed)

      run(scenario(probes, replays))
      assertEquals(
        3,
        traceFiles().size,
        "every task's trace should be recorded, so that removing the setting replays at once",
      )

      probes.forEach { it.reset() }
      run(scenario(probes, replays))

      probes.forEachIndexed { index, probe ->
        assertTrue(probe.decisions > 0, "task ${index + 1} should have run under the AI")
      }
    }

  @Test
  fun `tasks before the first one that is not replayed replay, and every task from it on runs under the AI`() =
    runTest {
      ArbigentFiles.traceDir = Files.createTempDirectory("arbigent-leaf-replay-middle").toFile()
      val probes = List(3) { TaskProbe() }
      val replays = listOf(ArbigentTaskReplay.Replayed, ArbigentTaskReplay.AiDriven, ArbigentTaskReplay.Replayed)

      run(scenario(probes, replays))
      assertEquals(3, traceFiles().size)

      probes.forEach { it.reset() }
      run(scenario(probes, replays))

      assertEquals(0, probes[0].decisions, "the task before the cut should have replayed")
      assertTrue(probes[1].decisions > 0, "the task that is not replayed should have run under the AI")
      assertTrue(
        probes[2].decisions > 0,
        "the task after it should have run under the AI even though it would replay on its own",
      )
    }

  @Test
  fun `replay starts when only the replayed tasks have a trace`() = runTest {
    ArbigentFiles.traceDir = Files.createTempDirectory("arbigent-leaf-replay-prefix-traces").toFile()
    val probes = List(3) { TaskProbe() }
    val replays = listOf(ArbigentTaskReplay.Replayed, ArbigentTaskReplay.AiDriven, ArbigentTaskReplay.Replayed)

    run(scenario(probes, replays))
    traceFileOfTask(1).delete()
    traceFileOfTask(2).delete()
    assertEquals(1, traceFiles().size)

    probes.forEach { it.reset() }
    run(scenario(probes, replays))

    assertEquals(0, probes[0].decisions, "the first task should have replayed from its own trace")
  }

  @Test
  fun `a replayed task before the cut still falls back on its own`() = runTest {
    ArbigentFiles.traceDir = Files.createTempDirectory("arbigent-leaf-replay-prefix-fallback").toFile()
    val probes = List(3) { TaskProbe() }
    val replays = listOf(ArbigentTaskReplay.Replayed, ArbigentTaskReplay.Replayed, ArbigentTaskReplay.AiDriven)

    run(scenario(probes, replays))

    probes.forEach { it.reset() }
    probes[1].failNextAssertion = true
    val executor = run(scenario(probes, replays, maxRetry = 0))

    assertTrue(executor.isGoalAchieved())
    assertEquals(1, probes[0].executions, "the scenario should not have restarted")
    assertEquals(0, probes[0].decisions, "the first task should have kept what it replayed")
    assertEquals(
      2,
      probes[1].executions,
      "the second task should have replayed, then been re-run alone under the AI",
    )
    assertTrue(probes[2].decisions > 0)
  }

  /**
   * A task after the cut ran under the AI from the start, so there is no replay to fall back from.
   * Its failure restarts the whole scenario under the AI, as a replayed task's failed fallback
   * does, without spending a retry: the replayed tasks before it may be what left it stuck.
   */
  @Test
  fun `a failure after the cut restarts the whole scenario under the AI without spending a retry`() =
    runTest {
      ArbigentFiles.traceDir = Files.createTempDirectory("arbigent-leaf-replay-after-cut-failure").toFile()
      val probes = List(2) { TaskProbe() }
      val replays = listOf(ArbigentTaskReplay.Replayed, ArbigentTaskReplay.AiDriven)

      run(scenario(probes, replays))

      probes.forEach { it.reset() }
      probes[1].failingExecution = 1
      val executor = run(scenario(probes, replays, maxRetry = 0))

      assertTrue(executor.isGoalAchieved(), "the restart should not have needed a retry")
      assertEquals(
        2,
        probes[0].executions,
        "the first task should have run again: a task-level fallback would have kept it replayed",
      )
      assertTrue(probes[0].decisions > 0, "the restart should have run under the AI")
      assertEquals(2, probes[1].executions)
      assertEquals(
        2,
        executor.taskAssignmentsHistory().size,
        "one replay attempt and one AI restart, with no replacement agent in between",
      )
    }

  /** The `replay` key in a project file reaches the executor through scenario creation. */
  @Test
  fun `a disabled leaf in a project file runs it and the tasks after it under the AI`() = runTest {
    ArbigentFiles.traceDir = Files.createTempDirectory("arbigent-leaf-replay-yaml").toFile()
    val project = ArbigentProjectSerializer().load(
      """
      settings:
        cacheStrategy:
          replayWithFallback: true
      scenarios:
      - id: "first"
        goal: "First"
      - id: "second"
        dependency: "first"
        goal: "Second"
        replay: "disabled"
      - id: "third"
        dependency: "second"
        goal: "Third"
        imageAssertions:
        - assertionPrompt: "The third screen is shown"
      """.trimIndent(),
    )
    val decisionsByGoal = mutableMapOf<String, Int>()
    fun scenario() = project.scenarioContents.createArbigentScenario(
      projectSettings = project.settings,
      scenario = project.scenarioContents.first { it.id == "third" },
      aiFactory = {
        val fake = FakeAi()
        object : ArbigentAi by fake {
          override fun decideAgentActions(decisionInput: ArbigentAi.DecisionInput): ArbigentAi.DecisionOutput {
            val goal = decisionInput.contextHolder.goal
            decisionsByGoal[goal] = (decisionsByGoal[goal] ?: 0) + 1
            return fake.decideAgentActions(decisionInput).withStepIdOf(decisionInput)
          }
        }
      },
      deviceFactory = { FakeDevice() },
      aiDecisionCache = ArbigentAiDecisionCache.Disabled,
    )

    run(scenario())
    assertEquals(3, traceFiles().size)

    decisionsByGoal.clear()
    run(scenario())

    assertEquals(null, decisionsByGoal["First"], "the first task should have replayed")
    assertTrue((decisionsByGoal["Second"] ?: 0) > 0, "the disabled task should have run under the AI")
    assertTrue((decisionsByGoal["Third"] ?: 0) > 0, "the task after it should have run under the AI")
  }

  /** Builds [targetId] from [yaml] with an AI that counts its decisions per goal into [decisionsByGoal]. */
  private fun scenarioFromYaml(
    yaml: String,
    targetId: String,
    decisionsByGoal: MutableMap<String, Int>,
  ): ArbigentScenario {
    val project = ArbigentProjectSerializer().load(yaml.trimIndent())
    return project.scenarioContents.createArbigentScenario(
      projectSettings = project.settings,
      scenario = project.scenarioContents.first { it.id == targetId },
      aiFactory = {
        val fake = FakeAi()
        object : ArbigentAi by fake {
          override fun decideAgentActions(decisionInput: ArbigentAi.DecisionInput): ArbigentAi.DecisionOutput {
            val goal = decisionInput.contextHolder.goal
            decisionsByGoal[goal] = (decisionsByGoal[goal] ?: 0) + 1
            return fake.decideAgentActions(decisionInput).withStepIdOf(decisionInput)
          }
        }
      },
      deviceFactory = { FakeDevice() },
      aiDecisionCache = ArbigentAiDecisionCache.Disabled,
    )
  }

  /** What the UI's Debug button runs: the scenario cut down to its last task. */
  private fun ArbigentScenario.lastTaskOnly() = copy(agentTasks = listOf(agentTasks.last()))

  /**
   * The whole chain records nothing, because its first task is not replayed under a project that
   * does not replay. A Debug run of only the enabled last task starts with a replayed task, so it
   * records and then replays like any scenario whose first task is enabled.
   */
  @Test
  fun `a debug run of an enabled last task records and replays even when the whole chain would not`() =
    runTest {
      ArbigentFiles.traceDir = Files.createTempDirectory("arbigent-leaf-replay-debug-enabled").toFile()
      val decisionsByGoal = mutableMapOf<String, Int>()
      fun scenario() = scenarioFromYaml(
        """
        scenarios:
        - id: "first"
          goal: "First"
        - id: "second"
          dependency: "first"
          goal: "Second"
          replay: "enabled"
          imageAssertions:
          - assertionPrompt: "The second screen is shown"
        """,
        targetId = "second",
        decisionsByGoal = decisionsByGoal,
      )
      assertEquals(ArbigentReplayTraces.NotRecorded, scenario().replayTraces)

      run(scenario().lastTaskOnly())
      assertEquals(1, traceFiles().size, "the debug run should have recorded its task")

      decisionsByGoal.clear()
      run(scenario().lastTaskOnly())
      assertEquals(null, decisionsByGoal["Second"], "the enabled task should have replayed")
    }

  /**
   * The whole chain records, because its enabled first task is replayed. A Debug run of only the
   * default last task, under a project that does not replay, has nothing replayed and so must not
   * write traces, the same as any scenario of that project with nothing enabled.
   */
  @Test
  fun `a debug run of a default last task records nothing when the project does not replay`() =
    runTest {
      ArbigentFiles.traceDir = Files.createTempDirectory("arbigent-leaf-replay-debug-default").toFile()
      val decisionsByGoal = mutableMapOf<String, Int>()
      fun scenario() = scenarioFromYaml(
        """
        scenarios:
        - id: "first"
          goal: "First"
          replay: "enabled"
        - id: "second"
          dependency: "first"
          goal: "Second"
          imageAssertions:
          - assertionPrompt: "The second screen is shown"
        """,
        targetId = "second",
        decisionsByGoal = decisionsByGoal,
      )
      assertEquals(ArbigentReplayTraces.Recorded, scenario().replayTraces)

      run(scenario().lastTaskOnly())
      run(scenario().lastTaskOnly())

      assertEquals(emptyList(), traceFiles(), "the debug run should not have recorded anything")
      assertTrue((decisionsByGoal["Second"] ?: 0) > 0, "the default task should have run under the AI")
    }

  /** What the Debug button did before leaves had a setting: a replaying project records it. */
  @Test
  fun `a debug run of a last task records and replays when the project replays`() = runTest {
    ArbigentFiles.traceDir = Files.createTempDirectory("arbigent-leaf-replay-debug-project").toFile()
    val decisionsByGoal = mutableMapOf<String, Int>()
    fun scenario() = scenarioFromYaml(
      """
      settings:
        cacheStrategy:
          replayWithFallback: true
      scenarios:
      - id: "first"
        goal: "First"
        replay: "disabled"
      - id: "second"
        dependency: "first"
        goal: "Second"
        imageAssertions:
        - assertionPrompt: "The second screen is shown"
      """,
      targetId = "second",
      decisionsByGoal = decisionsByGoal,
    )

    run(scenario().lastTaskOnly())
    assertEquals(1, traceFiles().size)

    decisionsByGoal.clear()
    run(scenario().lastTaskOnly())
    assertEquals(null, decisionsByGoal["Second"], "the last task should have replayed")
  }

  @Test
  fun `a run of only the last task keeps that task's own setting`() {
    val probes = List(2) { TaskProbe() }
    val full = scenario(probes, listOf(ArbigentTaskReplay.Replayed, ArbigentTaskReplay.AiDriven))
    assertEquals(1, full.replayedTaskCount)

    // As the UI's Debug run does.
    val lastTaskOnly = full.copy(agentTasks = listOf(full.agentTasks.last()))
    assertEquals(0, lastTaskOnly.replayedTaskCount)
  }
}

/**
 * [FakeAi] labels every step it decides with the same id, and a trace keeps one step per id, so
 * without this a recorded run collapses to its first step and is rejected as never reaching the
 * goal. A real AI carries the id it was given.
 */
private fun ArbigentAi.DecisionOutput.withStepIdOf(
  decisionInput: ArbigentAi.DecisionInput,
): ArbigentAi.DecisionOutput = copy(step = step.copy(stepId = decisionInput.stepId))
