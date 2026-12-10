package io.github.takahirom.arbigent

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A leaf scenario's `replay` key: whether its task is replayed from the recording of its last
 * successful run, overriding the project's `settings.cacheStrategy.replayWithFallback`. Leaving the
 * key out is [Default].
 *
 * Only the tasks before the first one that resolves to not replayed are replayed: every task from
 * there on runs under the AI, since the screen an AI-driven task ends on need not be the one the
 * recording of the next task starts from.
 */
@Serializable
public enum class ArbigentReplaySetting {
  /** Follows the project's `replayWithFallback`. */
  @SerialName("default")
  Default,

  /** Not replayed even when the project replays; this task and every one after it run under the AI. */
  @SerialName("disabled")
  Disabled,

  /** Replayed even when the project does not replay, as long as every task before it is replayed too. */
  @SerialName("enabled")
  Enabled;

  internal fun resolve(projectReplays: Boolean): ArbigentTaskReplay = when (this) {
    Default -> if (projectReplays) ArbigentTaskReplay.Replayed else ArbigentTaskReplay.AiDriven
    Disabled -> ArbigentTaskReplay.AiDriven
    Enabled -> ArbigentTaskReplay.Replayed
  }
}

/** A task's [ArbigentReplaySetting] resolved against the project's setting. */
public enum class ArbigentTaskReplay {
  /** Replayed when it and every task before it have a recording. */
  Replayed,

  /** Run under the AI, and so is every task after it. */
  AiDriven,
}

/**
 * When a scenario records replay traces. Decided once when the scenario is built, from inputs that
 * do not change when only some of its tasks run (the project's setting and the last leaf's
 * `imageAssertions`; the UI's Debug runs keep the last task). Whether a given task list records
 * is [ArbigentScenario.replayTraces], derived from this and the tasks that actually run, so a run
 * of part of the chain never inherits a decision made for the whole chain.
 */
public enum class ArbigentReplayRecording {
  /** The last leaf has no `imageAssertions`, the only thing that verifies a replayed run. */
  Never,

  /**
   * The project replays: record even when the first task is not replayed, so that removing a
   * `disabled` lets the next run replay.
   */
  Always,

  /**
   * The project does not replay: record only when the first task that runs is replayed, since
   * otherwise every scenario of every such project would write traces.
   */
  WhenFirstTaskReplays,
}

/** Whether a scenario's runs read, write and delete replay traces at all. */
public enum class ArbigentReplayTraces {
  /** Nothing is recorded or replayed: every task runs under the AI. */
  NotRecorded,

  /**
   * A successful run records a trace for every task, including those that run under the AI, so
   * that changing a task back to replayed can replay it on the next run. The tasks before the first
   * [ArbigentTaskReplay.AiDriven] one are replayed from those traces.
   */
  Recorded,
}
