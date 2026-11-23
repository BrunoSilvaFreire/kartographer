# Getting started with Kartographer

Kartographer runs a typed, topology-aware DAG of tasks. You describe the graph in a `karto.kts`
script, and the `karto` CLI compiles it in a local daemon and executes the tasks you ask for.

This page takes you from "nothing installed" to a first pipeline, and explains what to do when a
dependency is missing. If a failure is not covered here, [`karto doctor`](#check-your-machine-with-karto-doctor)
and the [issue templates](#suggest-an-improvement) exist to make reporting it quick.

- [Prerequisites](#prerequisites)
- [Install Kartographer](#install-kartographer)
- [Check your machine with `karto doctor`](#check-your-machine-with-karto-doctor)
- [Install the agent skills](#install-the-agent-skills)
- [Your first `karto.kts`](#your-first-kartokts)
- [Troubleshooting](#troubleshooting)
- [Suggest an improvement](#suggest-an-improvement)

---

## Prerequisites

Kartographer needs very little, but it needs it in the right shape. `karto doctor` checks exactly
this list; the table is the short version.

| Dependency | Required? | Why | Where to get it |
|---|---|---|---|
| Java 21+ | **Yes** | The CLI and daemon are JVM applications. `.deb`, `.rpm` and `.msi` bundles ship their own runtime; archives, containers and source builds use yours. | [Adoptium](https://adoptium.net/), `openjdk-21-jdk` (Debian/Ubuntu), `openjdk-21-openjdk` (Fedora), `brew install openjdk@21` |
| A POSIX shell (`bash` or `sh`) | **Yes** | Task commands are executed through a shell. On Windows, Git Bash provides `bash`. | Your OS, or [Git for Windows](https://git-scm.com/download/win) |
| `./gradlew` | **Yes for Gradle projects** | The bundled `GradleTask` uses the project's wrapper by default. | `gradle wrapper` in the project |
| Git | Optional | Version control and some tasks. | [git-scm.com](https://git-scm.com/downloads) |
| Docker or nerdctl | Optional | Container tasks. | [Docker](https://docs.docker.com/get-docker/) / [nerdctl](https://github.com/containerd/nerdctl) |
| Gradle on `PATH` | Optional | Only when a `GradleTask` sets `useWrapper = false`. | [gradle.org](https://gradle.org/install/) |
| Maven (`mvn`) | Optional | Maven task support is tracked separately; no `MavenTask` ships today. | [maven.apache.org](https://maven.apache.org/install.html) |

> **Windows:** run the CLI from PowerShell or `cmd` as normal, but install Git for Windows (or
> WSL) so task commands have `bash`. Gradle projects are detected through `gradlew.bat`.

---

## Install Kartographer

Pick one path. All of them give you two launchers: `kartographer` (the CLI) and
`kartographer-daemon` (started on demand by the CLI). Keep them in the same `bin/` directory,
next to `lib/`.

### Linux packages

```bash
sudo apt install ./kartographer_0.2.0_amd64.deb     # Debian / Ubuntu
sudo dnf install ./kartographer-0.2.0-1.x86_64.rpm  # Fedora / RHEL
```

### Windows installer

```powershell
msiexec /i kartographer-0.2.0.msi
kartographer.bat --help
```

### Archive (Linux, macOS, Windows)

```bash
unzip kartographer-0.2.0.zip
export PATH="$PWD/kartographer-0.2.0/bin:$PATH"   # PowerShell: $env:PATH += ";$PWD\kartographer-0.2.0\bin"
kartographer --help
```

Archives require **Java 21+** on the machine; the installers bundle a trimmed runtime.

### Container image

```bash
docker run --rm ghcr.io/brunosilvafreire/kartographer:latest --help
docker run --rm -v "$PWD:/workspace" ghcr.io/brunosilvafreire/kartographer:latest tasks
```

### From source

```bash
git clone https://github.com/BrunoSilvaFreire/kartographer.git
cd kartographer
./bootstrap.sh            # builds installDist, links karto/kartographer into ~/.local/bin
```

`bootstrap.sh` refuses to start with a clear message when Java 21+, a POSIX shell or the Gradle
wrapper is missing. After it finishes, `karto` and `kartographer` are on `~/.local/bin`.

---

## Check your machine with `karto doctor`

`karto doctor` runs entirely in the CLI process: no daemon, no pipeline load, no network. It
probes Java, `JAVA_HOME`, the project's `./gradlew`, `gradle`/`mvn` on `PATH`, `git`,
`docker`/`nerdctl`, and a POSIX shell.

```bash
cd /path/to/your/project
karto doctor
```

```text
Kartographer doctor — 9 checks, 0 failing, 2 warnings

TOOL       STATUS  VERSION / PATH                        HINT
---------  ------  ------------------------------------  ---------------------------------
java       ok      21.0.2  /usr/lib/jvm/temurin-21-jdk   -
JAVA_HOME  ok      21.0.2  /usr/lib/jvm/temurin-21-jdk   -
gradlew    ok      8.7  /work/project/gradlew            -
gradle     warn    -                                     Only needed for GradleTask(useWrapper = false) ...
mvn        warn    -                                     Optional: Maven task support is tracked separately ...
git        ok      2.43.0  /usr/bin/git                  -
docker     ok      25.0.3  /usr/bin/docker               -
nerdctl    warn    -                                     Only container tasks need it; Docker is an alternative.
bash/sh    ok      /usr/bin/bash                         -

All required dependencies are present.
Something unexpected? Report it at https://github.com/BrunoSilvaFreire/kartographer/issues
```

**Exit codes.** `karto doctor` exits `0` when every *required* dependency is present, and `1` when
one is missing or too old. Optional gaps (Maven, Docker, nerdctl, `JAVA_HOME` being unset) are
warnings and do not fail the command.

**Machine-readable output.** `--json` prints one JSON document and nothing else, which is what
the bug report template asks for:

```bash
karto doctor --json | jq .
```

```json
{
  "schemaVersion": 1,
  "ok": true,
  "failures": 0,
  "warnings": 2,
  "checks": [
    {"id": "java", "label": "java", "required": true, "status": "ok", "version": "21.0.2", "path": "/usr/lib/jvm/temurin-21-jdk", "hint": null}
  ],
  "issueTracker": "https://github.com/BrunoSilvaFreire/kartographer/issues"
}
```

Statuses are `ok`, `warn`, `fail` and `skip` (`skip` means the probe does not apply here — for
example `gradlew` outside a Gradle project). Every probe is a file lookup or a short,
timeout-bounded version query.

---

## Install the agent skills

Kartographer ships short guides for AI coding agents (repo orientation, concepts, task best
practices, daemon/execution, testing/CI, release/packaging). They live in `docs/skills/` in the
repository and are packaged into the CLI jar, so the same command works from a checkout or an
installed archive.

```bash
karto skills install
```

That writes:

```text
Installed 6 bundled skills into /home/you/.config/opencode/skills
  installed     kartographer-concepts
  installed     kartographer-daemon-and-execution
  ...
Next step: restart your agent session so it loads the skills from /home/you/.config/opencode/skills
```

| Option | Effect |
|---|---|
| `--target <dir>` | Install somewhere other than `~/.config/opencode/skills` (for example `~/.claude/skills`). |
| `--list` | Show the bundled skills and their descriptions without writing anything. |
| `--dry-run` | Report what would change, write nothing. |
| `--force` | Replace files that differ from the bundled version. |

Re-running is safe: identical files are reported as `unchanged` and are not rewritten. If you
edited a skill locally, the command reports a `conflict` and leaves your file alone until you pass
`--force` or move it aside.

`karto skills` on its own is the same as `--list`.

---

## Your first `karto.kts`

Create `karto.kts` in the project root. The default pipeline path is
`<project dir>/karto.kts`, so no `-p` flag is needed.

```kotlin
import io.kartographer.tasks.gradle.GradleTask

project {
    rootDirectory = "."
}

task<GradleTask>("build") {
    useWrapper = true
    tasks.add("build")
}

task<GradleTask>("test") {
    useWrapper = true
    tasks.add("test")
    dependsOn("build")
}
```

Then, from that directory:

```bash
karto doctor          # confirm Java + ./gradlew before the first run
karto tasks           # list every node and its CLI properties
karto graph           # print the dependency graph karto validated
karto run test        # run test and its dependencies
karto ps              # see active and recent runs
```

Common next steps:

- `karto run <task> --dry-run` prints what would run without executing it.
- `karto run <task> --help` lists the properties a task exposes.
- `karto logs` reads the captured output of past runs; `karto logs --list` lists them.
- Groups are namespaces: `group("db") { task<...>("migrate") }` registers `db/migrate`.

For the full DSL (groups, providers, outputs, up-to-date checks, services, topology), read the
bundled `kartographer-task-best-practices` and `kartographer-concepts` skills after
`karto skills install`, or see [`docs/skills/`](skills).

---

## Troubleshooting

| Symptom | What it means | Fix |
|---|---|---|
| `karto doctor` reports `java` as `fail` | The JVM running the CLI is older than 21. | Install a JDK 21, then set `JAVA_HOME` and put its `bin` first on `PATH`. Re-run `karto doctor`. |
| `JAVA_HOME` row is `fail` | The variable points at a directory that does not exist, has no `bin/java`, or points at an old JDK. | Point it at a JDK 21 home (`/usr/lib/jvm/...`), or unset it and let `PATH` decide. |
| `gradlew` row is `fail` (missing) | A Gradle project without a wrapper. | `gradle wrapper` in the project, or set `useWrapper = false` on the `GradleTask` to use `gradle` from `PATH`. |
| `gradlew` row is `fail` (not executable) | The wrapper lost its executable bit (common after a zip round-trip). | `chmod +x gradlew`. |
| `bootstrap.sh` stops at "Java 21+ is required" | `java` on `PATH` is missing or older than 21. | Install a JDK 21 and re-run; the message names the detected version. |
| `bootstrap.sh` stops at "Gradle wrapper ... is missing" | The checkout has no `gradlew`. | `gradle wrapper`, or `git checkout -- gradlew gradle/wrapper`. |
| `Error: Could not connect to the Kartographer daemon` | The daemon did not start, or its socket lives elsewhere. | Run `kartographer-daemon` once by hand to see its error; set `KARTOGRAPHER_DAEMON_SOCKET` if you moved the socket. |
| A pipeline error says `Unresolved reference` after a code change | The daemon is serving a cached compiled pipeline. | `./bootstrap.sh` restarts it; otherwise stop the daemon (`karto ps` shows runs) and re-run. |
| `bash: ./gradlew: No such file or directory` | The task ran in a directory without a wrapper. | Fix the `GradleTask`'s project directory, or `useWrapper = false`. |
| Docker tasks fail with `permission denied` | The user cannot talk to the Docker socket. | Add the user to the `docker` group (log out/in), or use rootless Docker/nerdctl. |
| On Windows, tasks fail with `bash: not found` | No POSIX shell for task commands. | Install Git for Windows (includes Git Bash) and ensure `bash` is on `PATH`. |
| `karto skills install` reports `conflict` | A locally edited skill differs from the bundled copy. | Re-run with `--force`, or move your edited file out of the target directory first. |

If none of these fit, run `karto doctor --json` and open a bug report — see below.

---

## Suggest an improvement

- **Something is broken:** open a [bug report](https://github.com/BrunoSilvaFreire/kartographer/issues/new?template=bug_report.yml).
  It asks for the Kartographer version, OS, how you installed it, reproduction steps, and the
  output of `karto doctor --json`.
- **Something is missing:** open a [feature request](https://github.com/BrunoSilvaFreire/kartographer/issues/new?template=feature_request.yml).
  Describe the pipeline you are trying to write, not just the flag you want.
- **A question, or "how would I model this?":** use
  [Discussions](https://github.com/BrunoSilvaFreire/kartographer/discussions) so the answer stays
  searchable.
- **A docs or onboarding fix:** the same bug-report template is fine; mention `docs/onboarding.md`
  in the title.

Because `karto doctor` never contacts the network or starts the daemon, its output is safe to
paste into an issue. Review it once for paths or environment variables you would rather not
share.
