# Arbigent project YAML reference

This is a complete reference for the fields in an arbigent **project file** (the YAML
passed to commands via `--project-file`, or resolved from a `.arbigent/settings.yml`
/ `.arbigent/settings.local.yml` file — `.yaml` variants are also accepted).

> [!WARNING]
> The YAML format is still under development and may change in the future.

For a task-oriented introduction (how to write scenarios, variables, reusable
scenarios), see `arbigent guide writing-yaml`. Real examples live in
`sample-test/src/main/resources/projects/` (e.g. `e2e-test-android.yaml`,
`nowinandroidsample.yaml`).

## How to read this reference

- The serializer is **not strict**: unknown keys are silently ignored, so a typo in an
  optional field name does not fail the load — it just does nothing. Running
  `arbigent scenarios --project-file=<file>` confirms the file loads and lists the
  resulting scenario ids, but it cannot detect an ignored optional-key typo.
- Defaults are **not written** when a file is saved (`encodeDefaults = false`), so a
  real file usually shows only a subset of these keys. An optional field left out takes
  its default; a required field left out fails decoding.
- Sealed types (`type`, `initializationMethods`, `deviceFormFactor`,
  `cacheStrategy.aiDecisionCacheStrategy`, `cleanupData`, launch argument values) are
  tagged with a `type:` field that selects the variant.

## Top level: project file

| Key | Type | Default | Description |
|---|---|---|---|
| `scenarios` | list of [Scenario](#scenario) | **required** | Scenarios to run. |
| `reusableScenarios` | list of [Scenario](#scenario) | `[]` | Parameterized scenarios that other scenarios call via `uses`/`steps`. |
| `fixedScenarios` | list of [FixedScenario](#fixedscenario) | `[]` | Named Maestro YAML snippets used by the `MaestroYaml` initialization method. |
| `settings` | [Settings](#settings) | `{}` | Project-wide settings (prompts, cache, AI options). |

## Scenario

Used both in `scenarios` and `reusableScenarios`.

| Key | Type | Default | Description |
|---|---|---|---|
| `id` | String | random UUID | Stable identifier used by `--scenario-ids` and `dependency`. Avoid `/`, `#`, `@`. |
| `goal` | String (multiline) | `""` | Natural-language goal the AI agent tries to achieve. |
| `type` | [ScenarioType](#scenariotype) | `Scenario` | Scenario kind (a `type:`-tagged object, not a scalar). |
| `dependency` | String? | `null` | `id` of a scenario that must run first. |
| `uses` | String? | `null` | `id` of a reusable scenario to invoke (single call). |
| `with` | Map<String,String> | `{}` | Bindings for the reusable scenario's `inputs`. |
| `steps` | list of [ReusableStep](#reusablestep) | `[]` | Multiple reusable-scenario calls in order. |
| `inputs` | Map<String,[ReusableInput](#reusableinput)> | `{}` | Declared inputs (only meaningful on a `reusableScenarios` entry). |
| `initializationMethods` | list of [InitializationMethod](#initializationmethod) | `[]` | Setup actions run before the goal. |
| `initializeMethods` | [InitializationMethod](#initializationmethod) | `Noop` | **Deprecated**; use `initializationMethods`. |
| `noteForHumans` | String (multiline) | `""` | Free-form note; not sent to the AI. |
| `maxRetry` | Int? | `null` | Retries on failure. Unset falls back to `settings.maxRetry`, then to `3`. |
| `maxStep` | Int | `10` | Max AI steps per attempt. |
| `tags` | Set of [Tag](#tag) | `[]` | Tags for `run --tags` (serialized as a sequence). |
| `deviceFormFactor` | [DeviceFormFactor](#deviceformfactor) | `Unspecified` | Target form factor. |
| `cleanupData` | [CleanupData](#cleanupdata) | `Noop` | **Legacy / no longer used** (kept for backward compatibility). |
| `imageAssertionHistoryCount` | Int | `1` | Number of recent screenshots the image assertion looks at. |
| `imageAssertions` | list of [ImageAssertion](#imageassertion) | `[]` | AI checks against the final screenshot(s). |
| `userPromptTemplate` | String | built-in default | Overrides the per-step user prompt template. |
| `aiOptions` | [AiOptions](#aioptions)? | `null` | Per-scenario AI options. |
| `cacheOptions` | [CacheOptions](#cacheoptions)? | `null` | Per-scenario cache overrides. |
| `additionalActions` | `List<String>?` | `null` | Extra actions available to the agent. |
| `mcpOptions` | [McpOptions](#mcpoptions)? | `null` | Per-scenario MCP server enable/disable. |
| `replay` | [ReplaySetting](#replaysetting) | `default` | Whether this leaf's task is replayed from its recorded trace. Leaf scenarios only. |

> A calling scenario (one that sets `uses`/`steps`) is validated at load time: `uses`
> and `steps` are mutually exclusive, and it must NOT set `goal`, `maxStep`,
> `initializationMethods`, `userPromptTemplate`, `type: Execution`,
> a non-default `imageAssertionHistoryCount`, the legacy `initializeMethods`, or the
> per-task execution options `aiOptions` / `cacheOptions` / `additionalActions` /
> `mcpOptions` / `replay` — those belong to the reusable definition. A calling scenario may set
> `imageAssertions` (unless it is itself reusable): they check what this call was for and run
> after the last leaf's own. Scenario-run level keys such as
> `maxRetry` is allowed, since the executor reads it for the run as a whole. Reusable definitions must NOT have `dependency` or `tags`.

### ReplaySetting

A scalar that decides, per leaf, whether its task is replayed from the trace recorded on the
last successful run (see `settings.cacheStrategy.replayWithFallback`):

| Value | Meaning |
|---|---|
| `default` | Follow the project's `replayWithFallback`. Left out of a saved file. |
| `disabled` | Run this task under the AI. Every task after it in the scenario also runs under the AI. |
| `enabled` | Replay this task even when the project's `replayWithFallback` is `false`. |

A scenario replays its tasks only up to the first one that is not replayed: that task and
every task after it run under the AI, so an `enabled` leaf after a task that is not
replayed has no effect and a line is logged at load time. When the last leaf or the scenario
calling it has `imageAssertions`, traces are recorded for every task when the project's `replayWithFallback` is `true`, or when it is `false` and the first task
is set to replay (it is recorded on its first run even though it has no trace to replay
yet). A task whose run is not a valid trace, such as one that took more than `maxStep`
steps through a fallback, is not stored and runs under the AI next time; a scenario that would replay nothing under a project that does not
replay records nothing. A task run under the AI after the replayed ones that fails restarts
the whole scenario in normal AI-driven mode, without spending `maxRetry`.

- `disabled` on a reusable leaf applies wherever it is called: in every scenario that uses
  it, that leaf and everything after it run under the AI.
- Replay does not re-run checks that the goal asks the AI to make (for example, comparing a
  value with one noted earlier); `imageAssertions` are the only verification of a replayed
  run. Set `replay: disabled` on a task that enters or compares a value observed in this run.
- Only the assertions on the last leaf decide whether a scenario can replay: the last leaf's
  own `imageAssertions` plus those of the scenario that calls it. Each leaf's
  own `imageAssertions` still run when that leaf reaches its goal, replayed or not, so an
  earlier replayed leaf with assertions is checked before a later task with
  `replay: disabled` starts.
- A scenario with no `imageAssertions` on its last leaf or call site is neither replayed nor
  recorded, whatever its leaves say.

### ScenarioType

The `type` field is itself a `type:`-tagged object (property polymorphism), not a
scalar. Variants: `Scenario` (default) and `Execution`, neither with extra fields:

```yaml
type:
  type: "Execution"
```

### CleanupData

Legacy scenario-level field, tagged by `type:`. Distinct from the `CleanupData`
[initialization method](#initializationmethod).

| `type` | Fields |
|---|---|
| `Noop` | (none) |
| `Cleanup` | `packageName: String` |

## Settings

| Key | Type | Default | Description |
|---|---|---|---|
| `prompt` | [Prompt](#prompt) | `{}` | System/user prompt configuration. |
| `cacheStrategy` | [CacheStrategy](#cachestrategy) | `{}` | AI-decision caching. |
| `aiOptions` | [AiOptions](#aioptions)? | `null` | Project-wide AI options. |
| `mcpJson` | String (multiline) | `"{}"` | MCP server configuration as a JSON string. |
| `deviceFormFactor` | [DeviceFormFactor](#deviceformfactor) | `Unspecified` | Default form factor for all scenarios. |
| `additionalActions` | `List<String>?` | `null` | Project-wide extra actions. |
| `maxRetry` | Int? | `null` | Default retry count for scenarios that do not set their own. Unset means `3`. |
| `variables` | `Map<String,String>?` | `null` | Project-level defaults for `{{name}}` placeholders in goals and in `LaunchApp` / `CleanupData` `packageName` and `OpenLink` `link`. `arbigent run --variables` (or `variables:` in `.arbigent/settings.yml`) overrides them per key, e.g. `appId: com.example.app` here and `--variables=appId=com.example.app.debug` in a debug-build job. |
| `positionComments` | Boolean | `true` | Whether saving (UI) and `arbigent sort` write a `# tree: root > ... > id \| children: ...` comment above each scenario. The comment is derived from `dependency` and regenerated on every write; `false` removes it. See [Scenario order and position comments](#scenario-order-and-position-comments). |

### Prompt

| Key | Type | Default | Description |
|---|---|---|---|
| `systemPrompts` | list of String | built-in | System prompts for mobile/web. |
| `systemPromptsForTv` | list of String | built-in | System prompts for TV form factor. |
| `additionalSystemPrompts` | list of String | `[]` | Extra system prompts appended to the defaults. |
| `userPromptTemplate` | String | built-in default | Per-step user prompt template. |
| `appUiStructure` | String (multiline) | `""` | Description of the app's screens/navigation given to the AI. |
| `scenarioGenerationCustomInstruction` | String (multiline) | `""` | Custom instruction used when generating scenarios. |

### CacheStrategy

| Key | Type | Default | Description |
|---|---|---|---|
| `aiDecisionCacheStrategy` | [AiDecisionCacheStrategy](#aidecisioncachestrategy) | `Disabled` | Backend for the AI-decision cache. |
| `replayWithFallback` | Boolean | `false` | Replay the actions a scenario recorded on its last successful run instead of asking the AI for each step, reproducing the recorded pacing so the app is driven as it was when it passed. This is the project-wide default; a leaf scenario overrides it with [`replay`](#replaysetting), and the tasks from a `disabled` one onward run under the AI. A scenario with no `imageAssertions` is run normally, since they are what verifies a replayed run. If a recorded target element is gone, none of the elements that appeared with a recorded step is on screen, a tap at raw coordinates was recorded on a screen of another size, or an assertion fails, only that task is re-run in normal AI-driven mode and the tasks after it go back to replaying; the tasks before it keep what they replayed. If that task fails again, the whole scenario restarts in normal AI-driven mode. |

#### AiDecisionCacheStrategy

Tagged by `type:`.

| `type` | Fields |
|---|---|
| `Disabled` | (none) |
| `InMemory` | `maxCacheSize: Long = 100`, `expireAfterWriteMs: Long` (default 24h in ms) |
| `Disk` | `maxCacheSize: Long` (default `524288000`, i.e. 500 MiB) |

## AiOptions

Available on a scenario and on `settings`.

| Key | Type | Default | Description |
|---|---|---|---|
| `temperature` | Double? | `null` | Sampling temperature. |
| `imageDetail` | `high` \| `low` | `null` | Image detail hint sent to the model. |
| `imageFormat` | `png` \| `webp` \| `lossy_webp` | `null` | Screenshot encoding sent to the model. |
| `historicalStepLimit` | Int? | `null` | How many prior steps to include in the prompt. |
| `extraBody` | `JsonObject?` (YAML map) | `null` | Extra fields merged into the request body. |
| `useResponsesApi` | Boolean? | `null` | Use the OpenAI Responses API. |

## InitializationMethod

Each entry is tagged by `type:`.

| `type` | Fields | Description |
|---|---|---|
| `LaunchApp` | `packageName: String` (required), `launchArguments: Map<String,`[ArgumentValue](#argumentvalue)`> = {}` | Launch an app. `packageName` and string launch arguments accept `{{name}}` / `{{inputs.name}}`. |
| `CleanupData` | `packageName: String` (required) | Clear app data. `packageName` accepts `{{name}}` / `{{inputs.name}}`. |
| `Back` | `times: Int = 3` | Press back N times. |
| `Wait` | `durationMs: Long` (required) | Wait a fixed duration. |
| `OpenLink` | `link: String` (required) | Open a URL/deeplink. `link` accepts `{{name}}` / `{{inputs.name}}`. |
| `MaestroYaml` | `scenarioId: String` (required), `yamlContent: String? = null` | Run a `fixedScenarios` entry (or inline Maestro YAML). The YAML text accepts `{{inputs.name}}`. |
| `Noop` | (none) | Do nothing. |

`{{name}}` placeholders are project variables: defaults come from `settings.variables` and
`arbigent run --variables` overrides them. Before a scenario runs, every `{{name}}` in its goals
and in its initialization methods must resolve; if any does not, the scenario fails with one error
listing all of them and nothing is sent to the device. Loading or building a project never fails
for this, so one scenario with a typo does not stop the others. Only names the resolver can
substitute count as placeholders (letters, digits, `_`, `.`, `-`, spaces), so text such as
`{{user:id}}` is left alone; values are substituted once, so a `{{...}}` inside a value stays
literal. Maestro YAML text is run as written and is not scanned.
`{{inputs.name}}` placeholders are reusable-scenario inputs bound at the call site; see
[ReusableInput](#reusableinput). Escape a literal with `\{{name}}`.

### ArgumentValue

Values in `launchArguments`, tagged by `type:`.

| `type` | Fields |
|---|---|
| `String` | `value: String` |
| `Int` | `value: Int` |
| `Boolean` | `value: Boolean` |

## ImageAssertion

| Key | Type | Default | Description |
|---|---|---|---|
| `assertionPrompt` | String | **required** | Statement the AI verifies against the screenshot. |
| `requiredFulfillmentPercent` | Int | `80` | Minimum confidence for the assertion to pass. |

## CacheOptions

| Key | Type | Default | Description |
|---|---|---|---|
| `forceCacheDisabled` | Boolean | `false` | Disable AI-decision caching for this scenario. |

## McpOptions

| Key | Type | Default | Description |
|---|---|---|---|
| `mcpServerOptions` | `List<`[McpServerOption](#mcpserveroption)`>?` | `null` | Per-server enable/disable. |

### McpServerOption

| Key | Type | Description |
|---|---|---|
| `name` | String | Server name (must match a key in `settings.mcpJson`). |
| `enabled` | Boolean | Whether the server is enabled for this scenario. |

## FixedScenario

| Key | Type | Default | Description |
|---|---|---|---|
| `id` | String | random UUID | Identifier. |
| `type` | String | `"maestro yaml"` | Snippet type. |
| `title` | String | **required** | Human-readable title. |
| `description` | String | **required** | Human-readable description. |
| `yamlText` | String (multiline) | **required** | The Maestro YAML body. |

## ReusableStep

| Key | Type | Default | Description |
|---|---|---|---|
| `uses` | String | **required** | `id` of the reusable scenario to invoke. |
| `with` | Map<String,String> | `{}` | Input bindings for that scenario. |

## ReusableInput

| Key | Type | Default | Description |
|---|---|---|---|
| `required` | Boolean | `false` | Whether the input must be supplied. |
| `default` | String? | `null` | Value used when not supplied. |

## Tag

| Key | Type | Description |
|---|---|---|
| `name` | String | Tag name; matched by `run --tags`. |

## DeviceFormFactor

Tagged by `type:`: `Mobile`, `Tv`, or `Unspecified` (default). No other fields.

## Scenario order and position comments

The order of `scenarios` is the order `arbigent run` runs them in and the order `--shard`
splits them by. The UI saves scenarios in dependency order (depth-first): a scenario comes after the
scenario it depends on, and its whole subtree comes before the next sibling. Roots and
siblings keep their declared order. `arbigent sort`
brings a hand-edited file back to that order and `arbigent sort --diff` fails in CI when
a file has drifted.

Both also write a *position comment* above each scenario. It is not a field: it is a
YAML comment derived from `dependency`, rewritten on every save or sort, and safe to
delete (set `settings.positionComments: false` to stop writing it). It exists so that a
reader of one scenario can see its ancestors and its direct dependents without
searching the file. One header line directly under `scenarios:` says that these lines are
generated and how to refresh them:

```yaml
scenarios:
# The "# tree:" lines below are generated from `dependency` by `arbigent sort` (and on UI save); do not edit them, rerun `arbigent sort`.
# tree: launch-app | children: open-search
- id: "launch-app"
  goal: "Launch the app"
# tree: launch-app > open-search | children: type-keyword
- id: "open-search"
  goal: "Open the search screen"
  dependency: "launch-app"
# tree: launch-app > open-search > type-keyword
- id: "type-keyword"
  goal: "Type a keyword into the search box"
  dependency: "open-search"
```

`arbigent sort` moves whole `- id:` blocks and leaves every other line as it is, so quoting,
blank lines and your own comments survive. The one reserved form is a comment starting with
`# tree:` inside the `scenarios:` list (above a scenario, even with blank lines in between, or after
the last one): the sorter treats it as its own and rewrites or removes it.
Before writing it re-reads the result and refuses
to change the file if the project would decode differently, which needs every scenario to have
an explicit `id`.

Saving from the UI is different: it regenerates the whole YAML from the loaded project, so
hand-written comments, unknown keys and custom formatting do not survive a UI save; only the
`# tree:` lines and the header are recreated. Put notes that must survive in `noteForHumans`.

## Minimal example

```yaml
scenarios:
- id: "launch-settings"
  goal: "Open the Settings app and confirm the top screen is shown"
  initializationMethods:
  - type: "CleanupData"
    packageName: "com.android.settings"
  - type: "LaunchApp"
    packageName: "com.android.settings"
  tags:
  - name: "Settings"
- id: "open-about-page"
  goal: "Scroll down and open the 'About emulated device' page. Be careful not to open other pages"
  dependency: "launch-settings"
  maxStep: 15
  imageAssertions:
  - assertionPrompt: "The About page is displayed"
    requiredFulfillmentPercent: 80
settings:
  prompt:
    appUiStructure: |-
      The Settings app opens on a scrollable list of top-level entries...
```
