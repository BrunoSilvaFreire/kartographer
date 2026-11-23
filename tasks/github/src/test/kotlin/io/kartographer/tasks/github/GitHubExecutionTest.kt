package io.kartographer.tasks.github

import io.kartographer.core.model.ExecutionContext
import io.kartographer.core.model.ExecutionEnvironment
import io.kartographer.core.model.ExecutionResult
import io.kartographer.core.model.InputSet
import io.kartographer.core.model.OutputSet
import io.kartographer.core.model.Task
import io.kartographer.core.model.Worker
import io.kartographer.core.model.WorkerId
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

/** Answers every command from the supplied lambdas and records what ran. */
private class GhEnv(
    private val onStdout: (String) -> String = { "" },
    private val onStderr: (String) -> String = { "" },
    private val exit: (String) -> Int = { 0 }
) : ExecutionEnvironment {
    val commands = mutableListOf<String>()
    val workingDirs = mutableListOf<String>()

    override suspend fun execute(
        command: String,
        workingDir: String,
        environment: Map<String, String>,
        requiresElevation: Boolean,
        onStdoutLine: ((String) -> Unit)?,
        onStderrLine: ((String) -> Unit)?
    ): Int {
        commands.add(command)
        workingDirs.add(workingDir)
        onStdout(command).lineSequence().filter { it.isNotEmpty() }.forEach { onStdoutLine?.invoke(it) }
        onStderr(command).lineSequence().filter { it.isNotEmpty() }.forEach { onStderrLine?.invoke(it) }
        return exit(command)
    }
}

private fun ghContext(
    projectDir: Path,
    env: ExecutionEnvironment,
    dryRun: Boolean = false
) = ExecutionContext(
    projectDir = projectDir,
    worker = Worker(WorkerId("test-worker"), capabilities = setOf("gh", "git")),
    executionEnvironment = env,
    dryRun = dryRun
)

private suspend fun <I : InputSet, O : OutputSet> Task<I, O>.runWith(
    context: ExecutionContext
): ExecutionResult<O> = execute(context, buildInputs(context))

@Suppress("UNCHECKED_CAST")
private fun <O : OutputSet> assertFailure(result: ExecutionResult<O>): ExecutionResult.Failure<O> {
    assertTrue(result is ExecutionResult.Failure<*>, "expected failure but was $result")
    return result as ExecutionResult.Failure<O>
}

private fun projectWithSettings(): Path {
    val dir = Files.createTempDirectory("gh-settings-exec")
    val settingsDir = Files.createDirectories(dir.resolve(".github/settings"))
    Files.writeString(settingsDir.resolve("repo-settings.json"), """{"has_wiki":true}""")
    Files.writeString(settingsDir.resolve("ruleset-main.json"), """{"name":"main-status-checks"}""")
    return dir
}

private fun projectWithWiki(): Path {
    val dir = Files.createTempDirectory("gh-wiki-exec")
    val wiki = Files.createDirectories(dir.resolve("docs/wiki"))
    Files.writeString(wiki.resolve("Home.md"), "# Home")
    Files.createDirectories(wiki.resolve("guides"))
    Files.writeString(wiki.resolve("guides/Setup.md"), "# Setup")
    return dir
}

class GitHubRepoSettingsValidationTest {

    @Test
    fun `a blank repo is rejected`() = runBlocking {
        val env = GhEnv()
        val result = GitHubRepoSettings("settings").runWith(ghContext(Files.createTempDirectory("gh"), env))

        assertTrue(assertFailure(result).error.message!!.contains("requires a 'repo' property"))
        assertEquals(emptyList<String>(), env.commands)
    }

    @Test
    fun `a missing settings file is rejected`() = runBlocking {
        val dir = Files.createTempDirectory("gh-no-settings")
        val env = GhEnv()
        val task = GitHubRepoSettings("settings").apply { repo = "o/r" }

        val failure = assertFailure(task.runWith(ghContext(dir, env)))

        assertTrue(failure.error.message!!.contains("Repository settings file not found"))
    }

    @Test
    fun `a missing ruleset file is rejected`() = runBlocking {
        val dir = Files.createTempDirectory("gh-no-ruleset")
        Files.createDirectories(dir.resolve(".github/settings"))
        Files.writeString(dir.resolve(".github/settings/repo-settings.json"), "{}")
        val env = GhEnv()
        val task = GitHubRepoSettings("settings").apply { repo = "o/r" }

        val failure = assertFailure(task.runWith(ghContext(dir, env)))

        assertTrue(failure.error.message!!.contains("Ruleset file not found"))
    }

    @Test
    fun `a ruleset file without a name is rejected`() = runBlocking {
        val dir = projectWithSettings()
        Files.writeString(dir.resolve(".github/settings/ruleset-main.json"), """{"target":"branch"}""")
        val env = GhEnv()
        val task = GitHubRepoSettings("settings").apply { repo = "o/r" }

        val failure = assertFailure(task.runWith(ghContext(dir, env)))

        assertTrue(failure.error.message!!.contains("Ruleset file has no 'name'"))
    }

    @Test
    fun `a failed settings patch is reported but the ruleset still applies`() = runBlocking {
        val env = GhEnv(
            onStdout = { if (it.endsWith("/rulesets")) "[]" else "" },
            exit = { if (it.contains("--method PATCH")) 1 else 0 }
        )
        val task = GitHubRepoSettings("settings").apply { repo = "o/r" }

        val result = task.runWith(ghContext(projectWithSettings(), env))

        assertTrue(result is ExecutionResult.Success<*>)
        assertEquals(3, env.commands.size)
        assertTrue(env.commands[0].contains("--method PATCH"))
        assertTrue(env.commands[2].contains("--method POST"))
    }

    @Test
    fun `a failed ruleset upsert fails the task with its exit code`() = runBlocking {
        val env = GhEnv(
            onStdout = { if (it.endsWith("/rulesets")) "[]" else "" },
            exit = { if (it.contains("--method POST")) 7 else 0 }
        )
        val task = GitHubRepoSettings("settings").apply { repo = "o/r" }

        val failure = assertFailure(task.runWith(ghContext(projectWithSettings(), env)))

        assertEquals(7, failure.exitCode)
        assertTrue(failure.error.message!!.contains("Failed to apply ruleset"))
    }
}

class GitHubWikiSyncExecutionTest {

    @Test
    fun `a blank repo is rejected`() = runBlocking {
        val env = GhEnv()
        val result = GitHubWikiSync("wiki").runWith(ghContext(projectWithWiki(), env))

        assertTrue(assertFailure(result).error.message!!.contains("requires a 'repo' property"))
        assertEquals(emptyList<String>(), env.commands)
    }

    @Test
    fun `a missing source directory is rejected`() = runBlocking {
        val env = GhEnv()
        val task = GitHubWikiSync("wiki").apply { repo = "o/r" }

        val failure = assertFailure(task.runWith(ghContext(Files.createTempDirectory("gh-empty"), env)))

        assertTrue(failure.error.message!!.contains("Wiki source directory not found"))
    }

    @Test
    fun `changed pages are committed and pushed`() = runBlocking {
        val env = GhEnv(
            exit = { command ->
                when {
                    command.contains("diff --staged") -> 1
                    else -> 0
                }
            }
        )
        val task = GitHubWikiSync("wiki").apply {
            repo = "o/r"
            message = "docs: sync"
        }

        val result = task.runWith(ghContext(projectWithWiki(), env))

        assertTrue(result is ExecutionResult.Success<*>)
        assertEquals(6, env.commands.size)
        assertEquals("git ls-remote https://github.com/o/r.wiki.git", env.commands[0])
        assertTrue(env.commands[1].startsWith("git clone https://github.com/o/r.wiki.git "))
        assertEquals("git add .", env.commands[2])
        assertEquals("git diff --staged --quiet", env.commands[3])
        // The commit message contains a space, so the shell quoting differs by platform.
        assertTrue(env.commands[4].startsWith("git commit -m "))
        assertTrue(env.commands[4].contains("docs: sync"))
        assertEquals("git push origin HEAD", env.commands[5])
        // The five clone-relative commands run inside the temporary wiki checkout.
        assertEquals(env.workingDirs[2], env.workingDirs[3])
        assertEquals(env.workingDirs[2], env.workingDirs[4])
        assertEquals(env.workingDirs[2], env.workingDirs[5])
        assertTrue(env.workingDirs[2] != env.workingDirs[0])
    }

    @Test
    fun `a failed clone is reported`() = runBlocking {
        val env = GhEnv(exit = { if (it.startsWith("git clone")) 2 else 0 })
        val task = GitHubWikiSync("wiki").apply { repo = "o/r" }

        val failure = assertFailure(task.runWith(ghContext(projectWithWiki(), env)))

        assertEquals(2, failure.exitCode)
        assertTrue(failure.error.message!!.contains("Failed to clone wiki repository"))
        assertEquals(2, env.commands.size)
    }

    @Test
    fun `a failed add is reported`() = runBlocking {
        val env = GhEnv(exit = { if (it == "git add .") 3 else 0 })
        val task = GitHubWikiSync("wiki").apply { repo = "o/r" }

        val failure = assertFailure(task.runWith(ghContext(projectWithWiki(), env)))

        assertEquals(3, failure.exitCode)
        assertTrue(failure.error.message!!.contains("git add failed"))
    }

    @Test
    fun `a failed commit is reported`() = runBlocking {
        val env = GhEnv(
            exit = { command ->
                when {
                    command.contains("diff --staged") -> 1
                    command.startsWith("git commit") -> 4
                    else -> 0
                }
            }
        )
        val task = GitHubWikiSync("wiki").apply { repo = "o/r" }

        val failure = assertFailure(task.runWith(ghContext(projectWithWiki(), env)))

        assertEquals(4, failure.exitCode)
        assertTrue(failure.error.message!!.contains("git commit failed"))
        assertFalse(env.commands.any { it.startsWith("git push") })
    }

    @Test
    fun `a failed push is reported`() = runBlocking {
        val env = GhEnv(
            exit = { command ->
                when {
                    command.contains("diff --staged") -> 1
                    command.startsWith("git push") -> 5
                    else -> 0
                }
            }
        )
        val task = GitHubWikiSync("wiki").apply { repo = "o/r" }

        val failure = assertFailure(task.runWith(ghContext(projectWithWiki(), env)))

        assertEquals(5, failure.exitCode)
        assertTrue(failure.error.message!!.contains("git push failed"))
    }
}

class GitHubVariablesEnsureExecutionTest {

    private fun configured(): GitHubVariablesEnsure = GitHubVariablesEnsure("variables").apply {
        repo = "o/r"
        projectId.set("project")
        projectNumber.set("42")
        region.set("us-central1")
        workloadIdentityProvider.set("projects/1/providers/gh")
        deployServiceAccount.set("deploy@example.test")
        previewServiceAccount.set("preview@example.test")
        pulumiBackendUrl.set("gs://state")
        pulumiSecretsProvider.set("gcpkms://key")
    }

    @Test
    fun `a blank repo is rejected`() = runBlocking {
        val env = GhEnv()
        val result = configured().apply { repo = "" }.runWith(ghContext(Files.createTempDirectory("gh"), env))

        assertTrue(assertFailure(result).error.message!!.contains("requires a 'repo' property"))
        assertEquals(emptyList<String>(), env.commands)
    }

    @Test
    fun `missing and changed variables are set`() = runBlocking {
        val env = GhEnv(
            onStdout = {
                """[{"name":"GCP_PROJECT_ID","value":"project"},{"name":"GCP_PROJECT_NUMBER","value":"old"}]"""
            }
        )

        val result = configured().runWith(ghContext(Files.createTempDirectory("gh"), env))

        assertTrue(result is ExecutionResult.Success<*>)
        assertEquals("gh variable list --repo o/r --json name,value", env.commands[0])
        assertFalse(env.commands.any { it == "gh variable set GCP_PROJECT_ID --repo o/r --body project" })
        assertTrue(env.commands.contains("gh variable set GCP_PROJECT_NUMBER --repo o/r --body 42"))
        assertTrue(env.commands.contains("gh variable set GCP_REGION --repo o/r --body us-central1"))
        assertTrue(env.commands.contains("gh variable set PULUMI_SECRETS_PROVIDER --repo o/r --body gcpkms://key"))
    }

    @Test
    fun `an unchanged variable set runs only the listing`() = runBlocking {
        val env = GhEnv(
            onStdout = {
                """[
                    {"name":"GCP_PROJECT_ID","value":"project"},
                    {"name":"GCP_PROJECT_NUMBER","value":"42"},
                    {"name":"GCP_REGION","value":"us-central1"},
                    {"name":"GCP_WORKLOAD_IDENTITY_PROVIDER","value":"projects/1/providers/gh"},
                    {"name":"GCP_DEPLOY_SERVICE_ACCOUNT","value":"deploy@example.test"},
                    {"name":"GCP_PREVIEW_SERVICE_ACCOUNT","value":"preview@example.test"},
                    {"name":"PULUMI_BACKEND_URL","value":"gs://state"},
                    {"name":"PULUMI_SECRETS_PROVIDER","value":"gcpkms://key"}
                ]"""
            }
        )

        val result = configured().runWith(ghContext(Files.createTempDirectory("gh"), env))

        assertTrue(result is ExecutionResult.Success<*>)
        assertEquals(listOf("gh variable list --repo o/r --json name,value"), env.commands)
    }

    @Test
    fun `a failed listing fails with its exit code`() = runBlocking {
        val env = GhEnv(exit = { 6 })

        val failure = assertFailure(configured().runWith(ghContext(Files.createTempDirectory("gh"), env)))

        assertEquals(6, failure.exitCode)
        assertTrue(failure.error.message!!.contains("Could not list variables"))
    }

    @Test
    fun `a failed set names the variable`() = runBlocking {
        val env = GhEnv(
            onStdout = { "[]" },
            exit = { if (it.startsWith("gh variable set")) 8 else 0 }
        )

        val failure = assertFailure(configured().runWith(ghContext(Files.createTempDirectory("gh"), env)))

        assertEquals(8, failure.exitCode)
        assertTrue(failure.error.message!!.contains("Could not set variable"))
        // Listing plus the first set attempt only.
        assertEquals(2, env.commands.size)
    }

    @Test
    fun `dry run lists but sets nothing`() = runBlocking {
        val env = GhEnv(onStdout = { "[]" })

        val result = configured().runWith(ghContext(Files.createTempDirectory("gh"), env, dryRun = true))

        assertTrue(result is ExecutionResult.Success<*>)
        assertEquals(listOf("gh variable list --repo o/r --json name,value"), env.commands)
    }

    @Test
    fun `malformed variable listings force a full rewrite`() = runBlocking {
        val env = GhEnv(onStdout = { "not json" })

        val result = configured().runWith(ghContext(Files.createTempDirectory("gh"), env))

        assertTrue(result is ExecutionResult.Success<*>)
        assertEquals(9, env.commands.size)
    }
}

class GitHubWorkflowRunExecutionTest {

    private fun task() = GitHubWorkflowRun("deploy").apply {
        repo = "o/r"
        workflow = "release.yml"
        ref = "main"
    }

    @Test
    fun `missing dispatch fields are rejected`() = runBlocking {
        val env = GhEnv()

        val failure = assertFailure(task().apply { workflow = "" }.runWith(ghContext(Files.createTempDirectory("gh"), env)))

        assertTrue(failure.error.message!!.contains("requires repo, workflow, and ref"))
        assertEquals(emptyList<String>(), env.commands)
    }

    @Test
    fun `dry run dispatches nothing`() = runBlocking {
        val env = GhEnv()

        val result = task().runWith(ghContext(Files.createTempDirectory("gh"), env, dryRun = true))

        assertTrue(result is ExecutionResult.Success<*>)
        assertEquals(emptyList<String>(), env.commands)
    }

    @Test
    fun `a failed dispatch is reported`() = runBlocking {
        val env = GhEnv(exit = { 3 })

        val failure = assertFailure(task().runWith(ghContext(Files.createTempDirectory("gh"), env)))

        assertEquals(3, failure.exitCode)
        assertTrue(failure.error.message!!.contains("Could not dispatch workflow"))
    }

    @Test
    fun `a failed run listing is reported`() = runBlocking {
        val env = GhEnv(exit = { command -> if (command.startsWith("gh run list")) 4 else 0 })

        val failure = assertFailure(task().runWith(ghContext(Files.createTempDirectory("gh"), env)))

        assertEquals(4, failure.exitCode)
        assertTrue(failure.error.message!!.contains("Could not find dispatched workflow run"))
    }

    @Test
    fun `the dispatched run is located watched and reported`() = runBlocking {
        val createdAt = Instant.now().toString()
        val env = GhEnv(
            onStdout = { command ->
                if (command.startsWith("gh run list")) {
                    """[{"databaseId":123,"url":"https://github.com/o/r/actions/runs/123","createdAt":"$createdAt","headBranch":"main"}]"""
                } else ""
            }
        )

        val result = task().runWith(ghContext(Files.createTempDirectory("gh"), env))

        assertTrue(result is ExecutionResult.Success<*>)
        assertEquals(123L, result.outputs.runId.get())
        assertEquals("https://github.com/o/r/actions/runs/123", result.outputs.url.get())
        assertEquals(
            listOf(
                "gh workflow run release.yml --ref main --repo o/r",
                "gh run list --workflow release.yml --branch main --event workflow_dispatch --limit 5 --json databaseId,url,createdAt,headBranch --repo o/r",
                "gh run watch 123 --exit-status --repo o/r"
            ),
            env.commands
        )
    }

    @Test
    fun `a failed watched run fails the task`() = runBlocking {
        val createdAt = Instant.now().toString()
        val env = GhEnv(
            onStdout = { command ->
                if (command.startsWith("gh run list")) {
                    """[{"databaseId":9,"url":"https://example.test/9","createdAt":"$createdAt","headBranch":"main"}]"""
                } else ""
            },
            exit = { command -> if (command.startsWith("gh run watch")) 9 else 0 }
        )

        val failure = assertFailure(task().runWith(ghContext(Files.createTempDirectory("gh"), env)))

        assertEquals(9, failure.exitCode)
        assertTrue(failure.error.message!!.contains("Workflow run 9 failed"))
    }

    @Test
    fun `a run on another branch is not matched on the first listing`() = runBlocking {
        // A candidate exists but belongs to a different branch; it is skipped and the next
        // poll finds the matching run.
        val createdAt = Instant.now().toString()
        var listings = 0
        val env = GhEnv(
            onStdout = { command ->
                if (command.startsWith("gh run list")) {
                    if (listings++ == 0) {
                        """[{"databaseId":1,"url":"https://example.test/1","createdAt":"$createdAt","headBranch":"release"}]"""
                    } else {
                        """[{"databaseId":2,"url":"https://example.test/2","createdAt":"$createdAt","headBranch":"main"}]"""
                    }
                } else ""
            }
        )

        val result = task().runWith(ghContext(Files.createTempDirectory("gh"), env))

        assertTrue(result is ExecutionResult.Success<*>)
        assertEquals(2L, result.outputs.runId.get())
        assertEquals(2, listings)
    }
}

class GitHubParsingEdgeCasesTest {

    @Test
    fun `malformed payloads degrade to empty values`() {
        assertEquals(emptyMap<String, String>(), parseVariables("not json"))
        assertEquals(emptyMap<String, String>(), parseVariables("""[{"name":"only-name"}]"""))
        assertEquals(null, parseRulesetName("not json"))
        assertEquals(emptyList<RepoRuleset>(), parseRulesets("""[{"id":"not-a-number","name":"x"},{"id":1}]"""))
        assertEquals(listOf(RepoRuleset(1, "kept")), parseRulesets("""[{"id":1,"name":"kept"}]"""))
    }
}
