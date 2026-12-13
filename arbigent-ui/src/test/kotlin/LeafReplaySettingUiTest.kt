package io.github.takahirom.arbigent.ui

import io.github.takahirom.arbigent.ArbigentProjectSerializer
import io.github.takahirom.arbigent.ArbigentReplaySetting
import io.github.takahirom.arbigent.ArbigentScenarioContent
import io.github.takahirom.arbigent.ArbigentTagManager
import kotlinx.coroutines.Dispatchers
import org.junit.Before
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The UI rebuilds a scenario field by field when it saves, so a leaf's `replay` key survives a UI
 * save only if every one of those paths carries it.
 */
class LeafReplaySettingUiTest {

  @Before
  fun setup() {
    globalKeyStoreFactory = TestKeyStoreFactory()
  }

  private val errors = mutableListOf<Throwable>()

  private fun app() = ArbigentAppStateHolder(
    aiFactory = { FakeAi() },
    dispatcher = Dispatchers.Unconfined,
    onRecoverableError = { errors += it },
  )

  @Test
  fun `a project loaded and saved by the UI keeps every leaf's replay setting`() {
    val file = File.createTempFile("arbigent-leaf-replay", ".yml")
    file.writeText(
      """
      scenarios:
      - id: "first"
        goal: "First"
        replay: "enabled"
      - id: "second"
        dependency: "first"
        goal: "Second"
        replay: "disabled"
      - id: "third"
        dependency: "second"
        goal: "Third"
      - id: "caller"
        uses: "part"
      reusableScenarios:
      - id: "part"
        goal: "Part"
        replay: "disabled"
      """.trimIndent(),
    )
    val app = app()

    app.loadProjectContents(file)
    app.saveProjectContents(file)

    assertEquals(emptyList(), errors)
    val saved = ArbigentProjectSerializer().load(file)
    assertEquals(
      mapOf(
        "first" to ArbigentReplaySetting.Enabled,
        "second" to ArbigentReplaySetting.Disabled,
        "third" to ArbigentReplaySetting.Default,
        "caller" to ArbigentReplaySetting.Default,
      ),
      saved.scenarioContents.associate { it.id to it.replay },
      file.readText(),
    )
    assertEquals(ArbigentReplaySetting.Disabled, saved.reusableScenarios.single().replay)
    file.delete()
  }

  /** The reusable-scenario editor saves through the same state holder. */
  @Test
  fun `the scenario state holder carries the replay setting through load and save`() {
    val holder = ArbigentScenarioStateHolder(
      id = "leaf",
      tagManager = ArbigentTagManager(),
      dispatcher = Dispatchers.Unconfined,
    )
    holder.load(ArbigentScenarioContent(id = "leaf", goal = "Goal", replay = ArbigentReplaySetting.Disabled))

    assertEquals(ArbigentReplaySetting.Disabled, holder.createArbigentScenarioContent().replay)
  }

  /** The setting belongs to the leaf, and a call-form scenario may not carry one. */
  @Test
  fun `making a scenario reusable moves its replay setting to the new leaf`() {
    val app = app()
    val holder = ArbigentScenarioStateHolder(
      id = "leaf",
      tagManager = ArbigentTagManager(),
      dispatcher = Dispatchers.Unconfined,
    )
    holder.load(ArbigentScenarioContent(id = "leaf", goal = "Goal", replay = ArbigentReplaySetting.Disabled))
    app.addScenarioStateHolder(holder)

    app.makeScenarioReusable(holder, "leaf-part")

    assertEquals(ArbigentReplaySetting.Disabled, app.getReusableScenarioById("leaf-part")!!.replay)
    val converted = holder.createArbigentScenarioContent()
    assertTrue(converted.isCallForm())
    assertEquals(ArbigentReplaySetting.Default, converted.replay)
  }
}
