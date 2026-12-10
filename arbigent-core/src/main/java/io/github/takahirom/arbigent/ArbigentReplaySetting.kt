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
