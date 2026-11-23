# Task Progress in Kartographer

Kartographer provides first-class support for tasks to report hierarchical, scoped progress during execution. Progress states are streamed live to UI renderers (the Mosaic TUI and plain console logger) and retained in daemon memory for query inspection via `karto ps`.

---

## 1. Core Concepts

### Progress States & Hierarchy
A task execution can open one or more root progress states and nest children under any active state:
- **Root handles**: Created via `context.withProgress(label, id = "...", expected = ...)`.
- **Child handles**: Created via `parent.withChild(label, id = "...", expected = ...)`.
- **Siblings**: Multiple child or root states can run and update concurrently and independently.

### Progress Denominators: Expected vs. Discovered Total
- **`expected` (Declared Baseline)**: Known or estimated beforehand (e.g., maximum batch cap).
- **`total` (Discovered Total)**: Discovered dynamically at runtime (e.g., count returned from database query).
- **`effectiveDenominator`**: Uses `total` if discovered; otherwise falls back to `expected`.
Both values are preserved across events, UI rendering, and JSON output, recording mid-run discovery.

### Progress Modes
1. **Determinate**: When `effectiveDenominator` is known. Clamped to 100% in progress bars while preserving raw count values.
2. **Count-Only**: When `current` count is known, but no expected baseline or total exists.
3. **Indeterminate**: When neither count nor total is known; displayed with an active spinner or status icon.

### Structured Lifecycle & Scopes
Scope functions (`withProgress`, `withChild`) manage state transitions automatically via `try / finally`:
- Normal scope return transitions the state to `DONE`.
- An unhandled exception transitions the state to `FAILED` and propagates the error.
- Coroutine cancellation transitions the state to `CANCELLED`.
- Active child states are closed in child-before-parent order without overwriting earlier child failures.
- Terminal states reject late updates (`IllegalStateException`).

---

## 2. Cityscape Sampling Use Case Example

The example below demonstrates how a task like Cityscape's `DbSampleTask` uses progress tracking:
1. `maxListings` acts as the declared `expected` baseline for each source database.
2. When querying each source, the actual row count is reported as the discovered `total`.
3. Copied rows update `current`.
4. An optional child task samples correlations with its own independent denominator.

```kotlin
import io.kartographer.core.model.*
import kotlinx.coroutines.delay

class DbSampleTask(name: String) : Task<NoInputs, NoOutputs>(name) {

    // Optional task-level capability declaration for static inspection
    init {
        progress {
            unit = "rows"
        }
    }

    override suspend fun buildInputs(context: ExecutionContext) = NoInputs()
    override fun buildOutputs() = NoOutputs()

    override suspend fun execute(context: ExecutionContext, inputSet: NoInputs): ExecutionResult<NoOutputs> {
        val selectedSources = listOf("imovelwebapi", "vivarealapi", "chavesnamaoapi")
        val maxListingsPerSource = 500L

        // Open root progress scope for the sampling pipeline
        context.withProgress("Database Sampling", id = "sampling-root") { root ->
            for (sourceKey in selectedSources) {
                // Each source is a child progress bar with expected baseline = maxListings
                root.withChild(
                    label = "$sourceKey database",
                    id = sourceKey,
                    expected = maxListingsPerSource,
                    unit = "rows"
                ) { sourceBar ->
                    sourceBar.update(phase = "querying count")

                    // Simulate database discovery: actual rows found in table
                    val discoveredRows = if (sourceKey == "vivarealapi") 350L else 500L
                    sourceBar.update(total = discoveredRows, phase = "copying listings")

                    for (copied in 1..discoveredRows) {
                        if (copied % 50 == 0L || copied == discoveredRows) {
                            sourceBar.update(current = copied)
                        }
                    }
                }
            }

            // Optional correlations sampling child
            root.withChild("correlations", id = "correlations", expected = 200L, unit = "pairs") { corrBar ->
                corrBar.update(total = 120L, phase = "matching candidates")
                for (matched in 1..120L) {
                    if (matched % 20 == 0L || matched == 120L) {
                        corrBar.update(current = matched)
                    }
                }
            }
        }

        return success()
    }
}
```

---

## 3. Querying Progress via CLI

### Table View: `karto ps`
`karto ps` (or `karto ps -a` for completed runs) presents a compact summary with parent relationships and truncation counts:
```
RUN ID   TARGET   STATUS      TASKS & OUTPUTS
--------------------------------------------------------------------------------
run-1    sample   RUNNING     db:sample (TASK_RUNNING) {^sampling-root/imovelwebapi: 500/500 rows (100%); ^sampling-root/vivarealapi: 200/350 rows (expected 500, 57%); +2 more}
```

### Structured JSON: `karto ps --json`
`karto ps --json` exposes the full hierarchy, including all roots, child parent IDs, declared expected baselines, and runtime discovered totals:
```json
[
  {
    "runId": "run-1",
    "projectDir": "/home/user/project",
    "target": "sample",
    "state": "RUNNING",
    "startedAt": 1793301000000,
    "completedAt": 0,
    "tasks": [
      {
        "task": "db:sample",
        "state": "TASK_RUNNING",
        "startedAt": 1793301000100,
        "completedAt": 0,
        "outputs": {},
        "progress": [
          {
            "id": "sampling-root",
            "label": "Database Sampling",
            "parentId": null,
            "expected": null,
            "total": null,
            "current": null,
            "unit": null,
            "phase": null,
            "status": "RUNNING",
            "sequence": 1
          },
          {
            "id": "vivarealapi",
            "label": "vivarealapi database",
            "parentId": "sampling-root",
            "expected": 500,
            "total": 350,
            "current": 200,
            "unit": "rows",
            "phase": "copying listings",
            "status": "RUNNING",
            "sequence": 4
          }
        ]
      }
    ]
  }
]
```
For runs from previous versions or tasks without progress, `"progress": null` is returned.
