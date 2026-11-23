#!/usr/bin/env bash
# Builds the Kartographer CLI and daemon, then links both into ~/.local/bin.
#
# The preflight below turns the three most common first-run failures — no Java 21, a missing or
# non-executable Gradle wrapper, and no POSIX shell — into one actionable line instead of a
# stack trace from Gradle. `karto doctor` performs the same checks after the CLI is built.
set -e

die() {
    printf 'bootstrap: %s\n' "$1" >&2
    exit 1
}

# Resolve paths relative to the checkout, not the caller's working directory.
cd "$(dirname "$0")"

# --- preflight ----------------------------------------------------------------------------

if ! command -v sh >/dev/null 2>&1; then
    die "No POSIX shell (sh) found on PATH. Kartographer runs task commands through a POSIX shell; install bash (on Windows, Git Bash provides it) and re-run ./bootstrap.sh."
fi

if ! command -v java >/dev/null 2>&1; then
    die "Java 21+ is required but 'java' is not on PATH. Install a JDK 21 (for example 'sudo apt install openjdk-21-jdk' or 'brew install openjdk@21'), set JAVA_HOME to it, and re-run ./bootstrap.sh."
fi

JAVA_VERSION_LINE="$(java -version 2>&1 | head -n 1)"
JAVA_MAJOR="$(printf '%s\n' "$JAVA_VERSION_LINE" | sed -n 's/.*version "\([0-9][0-9]*\).*/\1/p')"
if [ -n "$JAVA_MAJOR" ] && [ "$JAVA_MAJOR" -eq 1 ]; then
    # Legacy 1.8.0_402 style.
    JAVA_MAJOR="$(printf '%s\n' "$JAVA_VERSION_LINE" | sed -n 's/.*version "1\.\([0-9][0-9]*\).*/\1/p')"
fi
if [ -z "$JAVA_MAJOR" ]; then
    die "Could not read the Java version from: $JAVA_VERSION_LINE. Install a JDK 21 and check that 'java -version' works."
fi
if [ "$JAVA_MAJOR" -lt 21 ]; then
    die "Kartographer needs Java 21+ but 'java -version' reports: $JAVA_VERSION_LINE. Install a JDK 21, or point JAVA_HOME (and your PATH) at a JDK 21."
fi

if [ ! -f ./gradlew ]; then
    die "The Gradle wrapper './gradlew' is missing from $(pwd). Run 'gradle wrapper' there, or restore it from git ('git checkout -- gradlew gradle/wrapper')."
fi
if [ ! -x ./gradlew ]; then
    die "The Gradle wrapper './gradlew' is not executable. Run 'chmod +x gradlew' and re-run ./bootstrap.sh."
fi

# --- build and link -----------------------------------------------------------------------

echo "Building Kartographer CLI and Daemon..."
./gradlew :cli:installDist :daemon:installDist

BIN_DIR="$HOME/.local/bin"
mkdir -p "$BIN_DIR"

CLI_BIN="$(pwd)/cli/build/install/cli/bin/cli"
DAEMON_BIN="$(pwd)/daemon/build/install/daemon/bin/daemon"

echo "Symlinking $CLI_BIN to $BIN_DIR/karto"
ln -sf "$CLI_BIN" "$BIN_DIR/karto"

echo "Symlinking $CLI_BIN to $BIN_DIR/kartographer"
ln -sf "$CLI_BIN" "$BIN_DIR/kartographer"

echo "Symlinking $DAEMON_BIN to $BIN_DIR/kartographer-daemon"
ln -sf "$DAEMON_BIN" "$BIN_DIR/kartographer-daemon"

# Stop any running daemon so it restarts from the freshly built distribution.
# The daemon caches compiled pipelines and task classes, so a rebuild would
# otherwise keep executing stale code until the next CLI connect detected the
# mismatch. Its shutdown hook removes the socket; the next `karto` invocation
# spawns a fresh daemon on demand.
echo "Restarting the Kartographer daemon..."
if pkill -f 'io.kartographer.daemon.MainKt' 2>/dev/null; then
    for _ in $(seq 1 20); do
        pgrep -f 'io.kartographer.daemon.MainKt' >/dev/null 2>&1 || break
        sleep 0.25
    done
    pkill -9 -f 'io.kartographer.daemon.MainKt' 2>/dev/null || true
    echo "Stopped a stale Kartographer daemon; it will start fresh on the next 'karto' run."
else
    echo "No Kartographer daemon was running."
fi

echo "Bootstrap complete! Make sure $BIN_DIR is in your PATH."
echo "You can now run 'karto' from your terminal."
echo "Next: run 'karto doctor' to check the rest of your toolchain."
