# Kartographer

Kartographer is a topology-aware Directed Acyclic Graph (DAG) task orchestrator. It allows you to define pipelines using a clean, type-safe Kotlin DSL, validate dependencies, and execute tasks locally while targeting specific hardware, operating system, or environment requirements.

## Why Kartographer?

Most task runners are very good at "run these commands, in this order". Kartographer is for the
point where a pipeline stops being a list of commands: a graph of typed tasks spread across
languages, toolchains and machines, where incremental correctness, bounded parallelism and
observability start to matter.

| | **Kartographer** | **Makefile** | **Taskfile** | **Python / Bash scripts** |
|---|---|---|---|---|
| **Dependency model** | DAG of named tasks and groups; depend on a task, a specific output, or only its completion. Cycles are rejected before execution. | File-target graph, with phony targets for everything else. | YAML tasks with `deps`; a DAG of task names, no output-level wiring. | Hand-rolled ordering, usually sequential. |
| **Configuration** | Typed Kotlin DSL: `Task<I, O>`, `InputSet`/`OutputSet`, properties, providers and validation, checked when the pipeline loads. | Strings, variables and shell fragments. | YAML with templating; values stay strings until the task runs. | Full language power, but no shared model between scripts. |
| **Incremental runs** | Per-invocation state over content-hashed inputs and outputs; changing a property reruns exactly the affected subtree. | Timestamp comparison between file prerequisites and targets. | `sources`/`generates` with timestamp or checksum method, plus `status`. | Manual, if it exists at all. |
| **Parallelism** | Scheduler runs independent branches at once, with semaphores and per-task caps (for example, a fixed number of container builds) and long-lived service tasks. | `-j`, with no semantic limit beyond job count. | `deps` can run in parallel; no built-in resource limits. | `asyncio`/`xargs`/background jobs, orchestrated by hand. |
| **Polyglot task library** | First-class tasks for Gradle, Go, npm, Python, Proto, Flutter/Dart, containers, Kubernetes, Pulumi, Ansible, apt, GitHub and GCP. | Shell out to every tool. | Shell out to every tool. | Import or shell out, one bespoke wrapper per tool. |
| **Placement** | Topology requirements (`localOnly`, capabilities, labels, regions) matched against workers, including remote workers over gRPC. | Local machine only. | Local machine only. | Local machine only, unless you build the transport. |
| **Observability** | Hierarchical live progress, task logs, and `karto ps` history with per-task outputs and progress snapshots. | Interleaved stdout; failures are often a truncated shell log. | Good task-level output, no run history. | Whatever logging each script invents. |
| **Extensibility** | Plugin API: publish custom `Task` types in Kotlin/Java, or add a local plugin project that Kartographer compiles and reloads. | Include files and shell functions. | Include files and shell commands. | Python modules or sourced shell. |
| **Setup cost** | JDK 21. The typed pipeline is the price of admission. | Already installed almost everywhere. | One binary and a YAML file. | Already installed almost everywhere. |
| **Best fit** | Large, heterogeneous graphs that must be correct, parallel and visible. | File-to-file builds in one language, on one machine. | A tidy list of commands with a little dependency structure. | Glue scripts and one-off automation. |

**Choose Kartographer when** your pipeline crosses toolchains, needs real incremental behaviour,
must cap expensive resources, or should run the same graph locally and on remote workers.
**Stay with Make or Taskfile when** the pipeline is a short list of shell commands over files:
they are smaller, ubiquitous, and perfectly adequate. Kartographer earns its JVM when the graph,
not the command, is the hard part.

## Installation

The `.deb`, `.rpm` and `.msi` packages are self-contained (they bundle a trimmed Java runtime).
The `.zip`/`.tar.gz` archives require **Java 21** on the system — no Gradle or Kotlin needed.

### Debian / Ubuntu

```bash
sudo apt install ./kartographer_0.2.0_amd64.deb
kartographer --help
```

### Fedora / RHEL

```bash
sudo dnf install ./kartographer-0.2.0-1.x86_64.rpm
kartographer --help
```

### Windows (MSI)

Download `kartographer-0.2.0.msi` from the release and run it, or from PowerShell:

```powershell
msiexec /i kartographer-0.2.0.msi
kartographer.bat --help
```

### Linux / macOS (archive)

```bash
unzip kartographer-0.2.0.zip
export PATH="$PWD/kartographer-0.2.0/bin:$PATH"
kartographer --help
```

### Windows (archive)

```powershell
Expand-Archive kartographer-0.2.0.zip -DestinationPath .
$env:PATH += ";$PWD\kartographer-0.2.0\bin"
kartographer.bat --help
```

Every archive contains both launchers in `bin/`: `kartographer` (CLI) and
`kartographer-daemon` (the long-lived process the CLI starts on demand). Keep them in the same
`bin/` directory, next to `lib/`.

### Container image (GitHub Container Registry)

Each release also publishes a runtime image containing both launchers:

```bash
docker run --rm ghcr.io/brunosilvafreire/kartographer:latest --help
docker run --rm -v "$PWD:/workspace" ghcr.io/brunosilvafreire/kartographer:latest tasks
```

The image starts as the non-root `kartographer` user, with `/workspace` as the working directory
and the daemon socket under `/tmp/kartographer`. Mount your project over `/workspace`; mount
`XDG_RUNTIME_DIR` or set `KARTOGRAPHER_DAEMON_SOCKET` if you need the socket elsewhere. Pulls are
anonymous while the GHCR package is public; otherwise run `docker login ghcr.io` first.

Build the image locally from the staged bundle:

```bash
./gradlew :dist:stageBundle
./gradlew :dist:containerBuild          # tags ghcr.io/brunosilvafreire/kartographer:<version>
```

### From source

```bash
./gradlew :dist:distZip          # default version 0.1.0-SNAPSHOT
./gradlew :dist:distZip -Pversion=0.2.0
./gradlew :dist:packageDeb       # Linux, needs jpackage + dpkg
./gradlew :dist:packageRpm       # Fedora/RHEL, needs jpackage + rpmbuild
./gradlew :dist:packageMsi       # Windows, needs jpackage + WiX
```

`./bootstrap.sh` remains the developer path: it builds `installDist` and symlinks `kartographer`
and `kartographer-daemon` into `~/.local/bin`.

## Testing and coverage

Local entry points, from the repository root:

```bash
./gradlew test                        # unit tests, every module
./gradlew :integration-tests:test     # Gherkin end-to-end suite
./gradlew :core:unitCoverageReport    # fast per-module coverage (unit only)
./gradlew coverage                    # unit + e2e + merged report + 80% gate
```

The same targets are available through Kartographer itself:

```bash
karto run test        # unit tests
karto run gherkin     # Gherkin suite
karto run verify      # unit + Gherkin, no coverage gate
karto run coverage    # everything CI enforces
```

Coverage is enforced **per module**: line coverage must stay at or above 80% of each module's
hand-written main classes, measured across its unit tests and the Gherkin suite. Generated protobuf
classes are excluded. The merged HTML report is written to
`build/reports/jacoco/coverageReport/html/index.html`; each module also has its own report under
`<module>/build/reports/jacoco/`.

CI runs unit tests on Linux and Windows, and the Gherkin suite, coverage gate, native installers
and container-image smoke test on Linux.

## Memory

The daemon defaults to a 1 GiB heap and 384 MiB metaspace; the CLI defaults to a 256 MiB heap and
Serial GC. Override the daemon at startup with `KARTOGRAPHER_DAEMON_OPTS` (for example,
`KARTOGRAPHER_DAEMON_OPTS=-Xmx4g`) or the CLI with `KARTOGRAPHER_OPTS=-Xmx512m`. These settings
apply when each process starts; restart the daemon to change its heap. An idle daemon returns free
heap periodically and exits after 60 minutes by default; set `KARTOGRAPHER_DAEMON_IDLE_MINUTES` to
change that timeout (`0` disables it).

Gradle builds launched by Kartographer keep a Gradle daemon for 10 idle minutes by default. Set
`KARTOGRAPHER_GRADLE_DAEMON=throwaway` to use a one-shot build, or set it to a positive number of
minutes to change the timeout. A `GradleTask` can override the environment per task with
`gradleDaemon = GradleDaemonPolicy.Throwaway` or `GradleDaemonPolicy.KeepAlive(30)`.

### Agent skills

The [`docs/skills/`](docs/skills) directory holds the Kartographer skill guides used by coding
agents working in this repository — concepts, repository guide, task best practices,
daemon/execution, testing/CI, and release/packaging. Each skill is a `SKILL.md` in its own
directory; start with
[`docs/skills/kartographer-repo-guide/SKILL.md`](docs/skills/kartographer-repo-guide/SKILL.md) to get
oriented.



## Why Topology-Aware DAG Orchestration?

Modern build and workflow orchestrators often treat target executors as uniform or rely entirely on container isolation. However, in heterogeneous hybrid or edge environments, certain tasks require specific placement:
- Building an ARM64 binary requires an ARM64 runner or emulator.
- Compiling code on bare metal for speed.
- Execution bound to a specific region or security zone.

Kartographer models these constraints as first-class concepts via **Topology Requirements** (e.g. `localOnly`, `requiresCapability("docker")`, `prefers("region", "us-east")`), allowing the scheduler to place tasks onto matching workers.

---

## Core Concepts

- **DAG Dependency Graph**: Tasks specify direct dependencies, forming an acyclic dependency graph that the scheduler validates (detecting missing dependencies and cycles) and executes in topological order.
- **Typed Tasks**: Tasks are defined as typed Kotlin objects subclassing `Task`, promoting configuration safety and IDE autocompletion.
- **Topology-Aware Placement**: Tasks declare placement constraints that are matched against worker capabilities before execution.
- **Local Process Execution**: Tasks can run shell commands natively, capturing stderr/stdout, custom working directories, and custom environment variables.

## Google Cloud Tasks

The `tasks:gcp` module provides `gcloud`-backed preflight, resource ensure, and IAM binding tasks. They require the daemon's `gcloud` capability and use read/compare/create behavior: matching resources are reused, mismatches fail with a conflict, and `--dry-run` reports planned changes without applying them. Install and authenticate the Google Cloud CLI on the worker that runs these tasks.

---

## MVP CLI Usage

Kartographer CLI runs compiled Kotlin pipelines (default: `io.kartographer.example.BasicPipeline`).

### 1. List Registered Tasks
Lists all tasks declared in the pipeline along with their class types.
```bash
./gradlew run --args="tasks"
```

### 2. View the Dependency Graph
Validates and prints the dependency structure of the pipeline.
```bash
./gradlew run --args="graph"
```

### 3. Run a Task
Resolves dependencies, sorts them topologically, checks worker compatibility, and runs the target task and its upstream dependencies sequentially.
```bash
./gradlew run --args="run \"build tileserver-go\""
```

### Specifying a Custom Pipeline Class
You can load another compiled pipeline class on the classpath via the `--pipeline` option:
```bash
./gradlew run --args="-p io.kartographer.example.BasicPipeline run \"build tileserver-go\""
```

---

## Example Pipeline Definition

```kotlin
package io.kartographer.example

import io.kartographer.core.ExecTask
import io.kartographer.dsl.task

class ProtoGen(name: String) : ExecTask(name)
class GoCompile(name: String) : ExecTask(name)

class BasicPipeline {
    init {
        val codeGenTask = task<ProtoGen>("generate proto go files") {
            outputs.dir("build/generated")
            local {
                exec("mkdir -p build/generated && echo 'hello proto' > build/generated/hello.txt")
            }
        }

        task<GoCompile>("build tileserver-go") {
            dependsOn(codeGenTask)
            inputs.dir("src")
            local {
                exec("echo 'building tileserver-go' && cat build/generated/hello.txt")
            }
        }
    }
}
```

---

## MVP Limitations

1. **Sequential Execution**: Execution is currently sequential (single-threaded).
2. **Compiled DSL**: Pipelines must be compiled Kotlin classes on the classpath rather than dynamic `.kts` scripts compiled at runtime.
3. **Local Process Only**: Execution only supports running processes on the host machine without containerization.

---

## Task Logs

Every local `karto run` captures each task's stdout, stderr, exit status and duration to
`<projectDir>/.kartographer/logs/runs/` (the same `.kartographer/` directory the up-to-date
state uses). One file per run, named with a sortable UTC timestamp and the run id:

```
.kartographer/logs/runs/20260929T101530Z-3f2a...c1.log.gz
```

When the host supports it, the same records are also forwarded to the systemd journal (Linux) or
the Windows Event Log, with structured fields. The message text is identical on every backend.
Each line looks like:

```
2026-09-29T10:15:30.123Z run=<runId> task=<taskName> inv=<invocationId> stream=<out|err|meta> <text>
```

`stream=meta` carries `start` and, at the end of a task, `end status=<SUCCESS|UP_TO_DATE|FAILED>
exit=<code|-> duration_ms=<n>`.

### Configuration

Set these environment variables in the shell that launches `karto` (they are read per run, so the
daemon inherits the client's values):

| Variable | Default | Meaning |
|---|---|---|
| `KARTO_LOG_BACKEND` | `auto` | `auto` (file + native if available), `file`, `journald`, `eventlog`, or `off` |
| `KARTO_LOG_MAX_RUNS` | `50` | keep at most N run logs |
| `KARTO_LOG_MAX_AGE_DAYS` | `14` | delete run logs older than this |
| `KARTO_LOG_MAX_TOTAL_MB` | `500` | delete the oldest runs until the total is under this size |
| `KARTO_LOG_COMPRESS` | `true` | gzip a run's log when the run finishes |

The file store is written for every backend except `off`, because `karto logs` reads it. If an
explicit `journald` or `eventlog` backend is not available on the host, one warning is logged and
the run continues with file logs only. Rotation runs when a run starts: by age, then by count,
then by total size, oldest first; the current run is never pruned.

### Inspecting past runs

```bash
karto logs                      # the latest run
karto logs <runId-prefix>       # a specific run, by run id or timestamp prefix
karto logs --task <name>        # only that task's lines
karto logs --list               # stored runs with their sizes
```

Native backends are queried with the host's own tools. Structured fields let you filter without
grep:

```bash
# Linux
journalctl -t karto KARTO_RUN_ID=<id>
journalctl -t karto KARTO_TASK=<name> -o verbose
journalctl -t karto -n 20 -o verbose

# Windows PowerShell
Get-WinEvent -FilterHashtable @{LogName='Application'; ProviderName='Kartographer'}
```

When the daemon runs inside your login session (rather than as a system service), records land in
the per-user journal, so add `--user` (or point `--file` at the user journal file):

```bash
journalctl --user -t karto KARTO_RUN_ID=<id> -o verbose
```

> The Windows Event Log source is not registered (no message DLL), so Windows shows a
> "description not found" preamble; the message text is still present.

---

## Roadmap

1. **Parallel Local Execution**: Use coroutines to execute independent DAG branches concurrently.
2. **Dynamic Kotlin `.kts` Script Loading**: Integrate the Kotlin Scripting compiler host to compile and execute `.kts` files at runtime. See [docs/scripting_roadmap.md](file:///home/brunorbsf/MiscProjects/kartographer/docs/scripting_roadmap.md) for the detailed design.
3. **Containerized Execution**: Implement a Docker/Podman executor to run tasks inside specified containers.
4. **Remote Worker Protocol**: Establish a worker agent daemon communicating via gRPC/WebSockets to execute tasks on remote servers.
5. **Distributed Scheduler**: Distribute task scheduling and placement decisions across multiple remote workers based on capability matching.
6. **Content-Addressed Caching**: Implement input/output hashing for task caching and reproducible build execution.
7. **Artifact Storage**: Store and share intermediate outputs between tasks and workers.
8. **Kubernetes Integration**: Provision worker pods dynamically inside Kubernetes clusters.
