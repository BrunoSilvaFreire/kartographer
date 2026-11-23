# Task progress capability

## Verified architecture and use case

`Task` declares capabilities in `core/model/Node.kt`. The scheduler creates an invocation-specific `ExecutionContext`; it routes `ExecutionEvent` through `RunSession.StreamObserver`, protobuf `RunServerMessage`, `RemoteEvents`, and the Mosaic and plain renderers. `RunTracker` holds in-memory snapshots for `QueryRuns` and `karto ps`. No task-level progress exists. In the separate Cityscape database repository, `DbSampleTask` chooses sources from a runtime `source` property, loops through them in `execute`, learns listing counts after selection, and optionally samples correlations. The configured maximum is known before execution; active branches and actual rows are not. Its current loop is serial, while the API must also support independent concurrent siblings.

## Kotlin API and responsibility boundaries

The primary API creates progress states during execution. A task may open several root states and nest children. Prefer suspending scope functions with receiver handles and structured cleanup:

```kotlin
context.withProgress("Sampling", id = "sampling") { root ->
    for (source in selectedSources) {
        root.withChild("${source.key} database", id = source.key, expected = maxListings.toLong()) { bar ->
            bar.update(current = copied.toLong())
            bar.update(total = discoveredRows.toLong())
        }
    }
}
```

An equivalent idiomatic Kotlin shape is acceptable, including `use` if safe with suspending code. The library owns scope exit via `try/finally`: normal return marks the state `DONE`, exception marks `FAILED`, cancellation marks `CANCELLED`, and the original throwable propagates. `DONE` does not invent 100% when current is below total. Explicit completion may exist for manual handles, but scopes are encouraged. Parent exit closes active descendants in child-before-parent order without overwriting earlier child failures. A child cannot outlive its parent. Siblings update independently.

Each state has an invocation-scoped stable ID, label, optional parent ID and unit, immutable declared `expected: Long?`, mutable discovered `total: Long?`, mutable `current: Long?`, optional phase message, and status. The effective denominator is the latest non-null runtime `total`, otherwise `expected`. A non-null reported `total` different from `expected` records a mid-run discovery; preserve both values in UI and query output. Later totals can revise that discovery. Count without denominator is valid; no denominator and no count is indeterminate. Validate unique IDs, nonnegative current, positive expected/total, and bounded control-free text. Parent handles establish relationships, preventing cycles. Clamp bar fill to 100% but preserve raw counts.

`progress { expected = ... }` remains an optional task-level declaration. It describes a single default/root expectation known when configuring the task and can advertise the capability to static inspection. It must not enumerate runtime databases, rows, child IDs, phase messages, current counts, discovered totals, or status transitions. Runtime scopes work without a declaration. If both are present, the declaration seeds a default root only when that root is used; named runtime roots and children specify their own expectations. The sampling task's `maxListings` is a maximum rather than a promised total: use it as each selected source's runtime expected value and report the selected count as discovered total. Omit a task-wide declaration when it would imply a misleading aggregate across databases.

## Event, wire, and query state

Introduce immutable `ProgressStateSnapshot` and a `TaskProgress` event carrying invocation identity, state ID, parent ID, full snapshot, and status. Events are full replacements. The scheduler context owns a per-invocation registry; registration, updates, and terminal transitions are atomic per state and safe under concurrent sibling updates. Sequence numbers order changes within a state. Reject late updates after terminal state and prevent a previous invocation from updating a new one. Do not sum children into an automatic parent percentage because units and denominators may differ.

Add protobuf messages and unused fields for progress events in `RunServerMessage` and repeated latest states in `TaskExecutionInfo`. Preserve presence for nullable expected, total, and current. Older clients ignore new events; newer clients accept absent progress. `RunSession` writes each snapshot to `RunTracker` and streams it. `RunTracker` retains a bounded latest-state map per invocation, including recent completed runs, without history or persistence migration. Bound state count and text length to protect memory. Keep progress out of outputs, caches, and secret values; escape terminal and JSON text.

## UI behavior and load control

Mosaic stores states by invocation and state ID. The detail pane shows indented children and adjacent siblings in creation order, width-bounded bars or spinners, and count-only text when total is unknown. Graph labels stay compact. A collapsed parent must not conceal a child failure. PlainRenderer logs creation, meaningful changes, and terminal state, rate-limiting repeated changes per state and using a parent/child path for clarity. `karto ps` table shows compact active-state summaries and truncation counts; JSON exposes the full hierarchy. Retain last snapshots on task failure or cancellation. Coalesce pending updates per invocation/state or use an equivalent bounded transport policy; never drop create, terminal, or task lifecycle events.

## Failure, compatibility, and alternatives

Scope cleanup runs on normal return, exception, and coroutine cancellation without masking the original failure. Creating a child after parent closure fails. The API distinguishes “keep total” from “clear total” if clearing is supported. No database migration is required. Tests cover dynamic children, independent siblings, nested closure, cancellation, duplicate IDs, unknown-to-known totals, declared expected versus discovered total, overflow, concurrent updates, wire round-trip, query retention, and bounded plain output. A compiled example based on `DbSampleTask` demonstrates sources and correlations without changing that separate repository.

Outputs were rejected as transport because they are durable result data. Parsing process logs was rejected because formats vary. A single bar was rejected because one task may have independent branches. Arbitrary parent IDs were rejected in favor of parent handles. Automatic parent percentage aggregation was rejected because heterogeneous children do not form one meaningful denominator. Exact Kotlin naming and numeric limits are implementation choices if these semantics and tests hold.
