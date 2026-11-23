import io.kartographer.tasks.gradle.GradleTask

project {
    rootDirectory = "."
}

// Unit tests in every module. This is the fast local loop; it is what CI runs on both
// operating systems.
task<GradleTask>("test") {
    useWrapper = true
    tasks.add("test")
}

// The Gherkin suite end to end: pipeline loading, scheduling, task modules, daemon/CLI wire
// and renderers. Linux-only in CI because the scenarios drive POSIX shells and signals.
task<GradleTask>("gherkin") {
    useWrapper = true
    tasks.add(":integration-tests:test")
    extraArgs.add("--tests")
    extraArgs.add("io.kartographer.integration.CucumberTestRunner")
}

// What "green" means before a release: unit tests, the Gherkin suite, one merged report and
// the per-module 80% line-coverage gate. `./gradlew coverage` is exactly this task.
task<GradleTask>("coverage") {
    useWrapper = true
    tasks.add("coverage")
}

// Unit tests plus the Gherkin suite, without the coverage gate. Useful when a change is
// expected to move coverage and the threshold would only be re-measured in CI.
task<GradleTask>("verify") {
    useWrapper = true
    tasks.add("test")
    dependsOn("gherkin")
}
