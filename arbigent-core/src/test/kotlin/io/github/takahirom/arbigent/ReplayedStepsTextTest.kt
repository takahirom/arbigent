package io.github.takahirom.arbigent

import io.github.takahirom.arbigent.result.ArbigentStepSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class ReplayedStepsTextTest {
  private fun step(id: String, source: ArbigentStepSource, memo: String? = null, feedback: String? = null) =
    ArbigentContextHolder.Step(
      stepId = id,
      feedback = feedback,
      memo = memo,
      cacheKey = id,
      screenshotFilePath = "$id.png",
      stepSource = source,
    )

  private val replayedA = step("a", ArbigentStepSource.Replay, memo = "program=A", feedback = "replayed a")
  private val unchanged = step("u", ArbigentStepSource.Ai, feedback = "The current screen is identical to the previous one.")
  private val replayedB = step("b", ArbigentStepSource.Replay, memo = "menu opened", feedback = "replayed b")
  private val diverged = step("d", ArbigentStepSource.Ai, feedback = "Replay diverged: the target is absent")

  private fun holder() = ArbigentContextHolder("goal", 10).apply {
    listOf(replayedA, unchanged, replayedB, diverged).forEach(::addStep)
  }

  @Test
  fun `only replayed steps are marked and the mark is explained once`() {
    assertEquals(
      REPLAYED_EXPLANATION + "\n\n" +
        "Step 1. [replayed]\nmemo: program=A\nfeedback: replayed a\n\n" +
        "Step 2. \nfeedback: The current screen is identical to the previous one.\n\n" +
        "Step 3. [replayed]\nmemo: menu opened\nfeedback: replayed b\n\n" +
        "Step 4. \nfeedback: Replay diverged: the target is absent\n",
      holder().getStepsText(ArbigentAiOptions()),
    )
  }

  @Test
  fun `no explanation when the history limit drops every replayed step`() {
    val text = holder().getStepsText(ArbigentAiOptions(historicalStepLimit = 1))
    assertEquals("Step 4. \nfeedback: Replay diverged: the target is absent\n", text)
    assertFalse(text.contains(REPLAYED_MARK))
  }

  @Test
  fun `a run that replayed nothing keeps its prompt`() {
    val holder = ArbigentContextHolder("goal", 10).apply { addStep(unchanged) }
    assertEquals(
      "Step 1. \nfeedback: The current screen is identical to the previous one.\n",
      holder.getStepsText(ArbigentAiOptions()),
    )
  }
}
