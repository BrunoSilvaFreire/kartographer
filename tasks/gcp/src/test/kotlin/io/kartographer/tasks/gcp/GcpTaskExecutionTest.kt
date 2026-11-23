package io.kartographer.tasks.gcp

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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Paths

/**
 * Exercises the gcloud task types end to end with a recording [ExecutionEnvironment].
 *
 * The environment answers each command line with canned stdout/stderr/exit code, so tests
 * assert the exact CLI the task builds as well as the [ExecutionResult] it returns.
 */
private data class GcpReply(val exit: Int = 0, val stdout: String = "", val stderr: String = "")

private class GcpEnv(private val replies: (String) -> GcpReply = { GcpReply() }) : ExecutionEnvironment {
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
        val reply = replies(command)
        reply.stdout.lineSequence().filter { it.isNotEmpty() }.forEach { onStdoutLine?.invoke(it) }
        reply.stderr.lineSequence().filter { it.isNotEmpty() }.forEach { onStderrLine?.invoke(it) }
        return reply.exit
    }
}

private suspend fun <I : InputSet, O : OutputSet> Task<I, O>.runWith(
    env: GcpEnv,
    dryRun: Boolean = false
): ExecutionResult<O> {
    val context = ExecutionContext(
        projectDir = Paths.get("").toAbsolutePath(),
        worker = Worker(WorkerId("test-worker"), capabilities = setOf("gcloud")),
        executionEnvironment = env,
        dryRun = dryRun,
        task = this
    )
    return execute(context, buildInputs(context))
}

@Suppress("UNCHECKED_CAST")
private fun <O : OutputSet> assertSuccess(result: ExecutionResult<O>): ExecutionResult.Success<O> {
    assertTrue(result is ExecutionResult.Success<*>, "expected success but was $result")
    return result as ExecutionResult.Success<O>
}

@Suppress("UNCHECKED_CAST")
private fun <O : OutputSet> assertFailure(result: ExecutionResult<O>): ExecutionResult.Failure<O> {
    assertTrue(result is ExecutionResult.Failure<*>, "expected failure but was $result")
    return result as ExecutionResult.Failure<O>
}

class GcpPreflightTest {

    @Test
    fun `preflight verifies the active account and ACTIVE project`() = runBlocking {
        val env = GcpEnv { command ->
            when {
                command.startsWith("gcloud auth list") -> GcpReply(stdout = "someone@example.com\nme@example.com")
                else -> GcpReply(stdout = """{"lifecycleState":"ACTIVE","projectNumber":"12345"}""")
            }
        }
        val task = GcloudPreflight("preflight").apply {
            project = "cityscape"
            account = "me@example.com"
        }

        val result = assertSuccess(task.runWith(env))

        assertEquals("me@example.com", result.outputs.account.get())
        assertEquals("12345", result.outputs.projectNumber.get())
        assertEquals(2, env.commands.size)
        // The format argument contains parentheses, so the shell quoting differs by platform.
        assertTrue(env.commands[0].startsWith("gcloud auth list --filter=status:ACTIVE "))
        assertTrue(env.commands[0].contains("--format=value(account)"))
        assertTrue(env.commands[0].endsWith(" --quiet"))
        assertEquals("gcloud projects describe cityscape --format=json --quiet", env.commands[1])
    }

    @Test
    fun `preflight fails when the expected account is not active`() = runBlocking {
        val env = GcpEnv { GcpReply(stdout = "other@example.com") }
        val task = GcloudPreflight("preflight").apply {
            project = "cityscape"
            account = "me@example.com"
        }

        val failure = assertFailure(task.runWith(env))

        assertTrue(failure.error.message!!.contains("Expected active gcloud account 'me@example.com'"))
        assertEquals(1, env.commands.size)
    }

    @Test
    fun `preflight fails when the auth command fails`() = runBlocking {
        val env = GcpEnv { GcpReply(exit = 7, stderr = "boom") }
        val task = GcloudPreflight("preflight").apply { account = "me@example.com" }

        val failure = assertFailure(task.runWith(env))

        assertTrue(failure.error.message!!.contains("Expected active gcloud account"))
    }

    @Test
    fun `preflight fails when the project cannot be described`() = runBlocking {
        val env = GcpEnv { command ->
            if (command.startsWith("gcloud auth")) GcpReply(stdout = "me@example.com")
            else GcpReply(exit = 3, stderr = "permission denied")
        }
        val task = GcloudPreflight("preflight").apply {
            project = "cityscape"
            account = "me@example.com"
        }

        val failure = assertFailure(task.runWith(env))

        assertTrue(failure.error.message!!.contains("Could not describe project 'cityscape'"))
    }

    @Test
    fun `preflight fails on invalid project JSON`() = runBlocking {
        val env = GcpEnv { command ->
            if (command.startsWith("gcloud auth")) GcpReply(stdout = "me@example.com")
            else GcpReply(stdout = "not json")
        }
        val task = GcloudPreflight("preflight").apply {
            project = "cityscape"
            account = "me@example.com"
        }

        val failure = assertFailure(task.runWith(env))

        assertTrue(failure.error.message!!.contains("Invalid project JSON"))
    }

    @Test
    fun `preflight fails when the project is not ACTIVE`() = runBlocking {
        val env = GcpEnv { command ->
            if (command.startsWith("gcloud auth")) GcpReply(stdout = "me@example.com")
            else GcpReply(stdout = """{"lifecycleState":"DELETE_REQUESTED"}""")
        }
        val task = GcloudPreflight("preflight").apply {
            project = "cityscape"
            account = "me@example.com"
        }

        val failure = assertFailure(task.runWith(env))

        assertTrue(failure.error.message!!.contains("is not ACTIVE"))
    }

    @Test
    fun `preflight still verifies in dry run`() = runBlocking {
        val env = GcpEnv { command ->
            if (command.startsWith("gcloud auth")) GcpReply(stdout = "me@example.com")
            else GcpReply(stdout = """{"lifecycleState":"ACTIVE","projectNumber":"9"}""")
        }
        val task = GcloudPreflight("preflight").apply {
            project = "cityscape"
            account = "me@example.com"
        }

        assertSuccess(task.runWith(env, dryRun = true))
        assertEquals(2, env.commands.size)
    }
}

class GcpBillingCheckTest {

    @Test
    fun `billing enabled succeeds`() = runBlocking {
        val env = GcpEnv { GcpReply(stdout = """{"billingEnabled":true}""") }
        val task = GcloudBillingCheck("billing").apply { project = "cityscape" }

        val result = assertSuccess(task.runWith(env))

        assertTrue(result.outputs.billingEnabled.get())
        assertEquals("gcloud billing projects describe cityscape --format=json --quiet", env.commands.single())
    }

    @Test
    fun `billing disabled fails with an administrator hint`() = runBlocking {
        val env = GcpEnv { GcpReply(stdout = """{"billingEnabled":false}""") }
        val task = GcloudBillingCheck("billing").apply { project = "cityscape" }

        val failure = assertFailure(task.runWith(env))

        assertTrue(failure.error.message!!.contains("Billing is not enabled for project 'cityscape'"))
        assertTrue(failure.error.message!!.contains("link billing"))
    }

    @Test
    fun `billing check fails when the command fails`() = runBlocking {
        val env = GcpEnv { GcpReply(exit = 5, stderr = "denied") }
        val task = GcloudBillingCheck("billing").apply { project = "cityscape" }

        val failure = assertFailure(task.runWith(env))

        assertTrue(failure.error.message!!.contains("Could not read billing status"))
    }

    @Test
    fun `billing check fails on malformed JSON`() = runBlocking {
        val env = GcpEnv { GcpReply(stdout = "???") }
        val task = GcloudBillingCheck("billing").apply { project = "cityscape" }

        assertFailure(task.runWith(env))
    }

    @Test
    fun `billing check runs in dry run`() = runBlocking {
        val env = GcpEnv { GcpReply(stdout = """{"billingEnabled":true}""") }
        val task = GcloudBillingCheck("billing").apply { project = "cityscape" }

        assertSuccess(task.runWith(env, dryRun = true))
        assertEquals(1, env.commands.size)
    }
}

class GcpServicesEnsureTest {

    @Test
    fun `already enabled services are not enabled again`() = runBlocking {
        val env = GcpEnv {
            GcpReply(stdout = """[{"config":{"name":"iam.googleapis.com"}},{"config":{"name":"run.googleapis.com"}}]""")
        }
        val task = GcloudServicesEnsure("services").apply {
            project = "cityscape"
            services = listOf("iam.googleapis.com", "run.googleapis.com")
        }

        val result = assertSuccess(task.runWith(env))

        assertEquals(listOf("iam.googleapis.com", "run.googleapis.com"), result.outputs.services.get())
        assertEquals("gcloud services list --enabled --project cityscape --format=json --quiet", env.commands.single())
    }

    @Test
    fun `missing services are enabled`() = runBlocking {
        val env = GcpEnv { command ->
            if (command.contains("services list")) GcpReply(stdout = """[{"config":{"name":"iam.googleapis.com"}}]""")
            else GcpReply()
        }
        val task = GcloudServicesEnsure("services").apply {
            project = "cityscape"
            services = listOf("iam.googleapis.com", "run.googleapis.com")
        }

        assertSuccess(task.runWith(env))

        assertEquals(
            listOf(
                "gcloud services list --enabled --project cityscape --format=json --quiet",
                "gcloud services enable run.googleapis.com --project cityscape --quiet"
            ),
            env.commands
        )
    }

    @Test
    fun `a failed enable is reported`() = runBlocking {
        val env = GcpEnv { command ->
            if (command.contains("services list")) GcpReply(stdout = "[]") else GcpReply(exit = 4, stderr = "denied")
        }
        val task = GcloudServicesEnsure("services").apply {
            project = "cityscape"
            services = listOf("run.googleapis.com")
        }

        val failure = assertFailure(task.runWith(env))

        assertTrue(failure.error.message!!.contains("Could not enable run.googleapis.com"))
    }

    @Test
    fun `a failed list stops the task`() = runBlocking {
        val env = GcpEnv { GcpReply(exit = 2, stderr = "no project") }
        val task = GcloudServicesEnsure("services").apply { project = "cityscape" }

        val failure = assertFailure(task.runWith(env))

        assertTrue(failure.error.message!!.contains("Could not list enabled services"))
    }

    @Test
    fun `dry run reports missing services without enabling them`() = runBlocking {
        val env = GcpEnv { GcpReply(stdout = "[]") }
        val task = GcloudServicesEnsure("services").apply {
            project = "cityscape"
            services = listOf("run.googleapis.com")
        }

        assertSuccess(task.runWith(env, dryRun = true))

        assertEquals(1, env.commands.size)
    }

    @Test
    fun `malformed service listings treat everything as missing`() = runBlocking {
        val env = GcpEnv { command ->
            if (command.contains("services list")) GcpReply(stdout = "not json") else GcpReply()
        }
        val task = GcloudServicesEnsure("services").apply {
            project = "cityscape"
            services = listOf("run.googleapis.com")
        }

        assertSuccess(task.runWith(env))
        assertEquals(2, env.commands.size)
    }
}

class GcpServiceAccountEnsureTest {

    @Test
    fun `an existing matching service account is reused`() = runBlocking {
        val env = GcpEnv { GcpReply(stdout = """{"displayName":"deployer"}""") }
        val task = GcloudServiceAccountEnsure("sa").apply {
            project = "cityscape"
            accountId = "deployer"
            displayName = "deployer"
        }

        val result = assertSuccess(task.runWith(env))

        assertEquals("deployer@cityscape.iam.gserviceaccount.com", result.outputs.email.get())
        assertEquals(
            "gcloud iam service-accounts describe deployer@cityscape.iam.gserviceaccount.com --project cityscape --format=json --quiet",
            env.commands.single()
        )
    }

    @Test
    fun `a display name mismatch is a conflict`() = runBlocking {
        val env = GcpEnv { GcpReply(stdout = """{"displayName":"old"}""") }
        val task = GcloudServiceAccountEnsure("sa").apply {
            project = "cityscape"
            accountId = "deployer"
            displayName = "new"
        }

        val failure = assertFailure(task.runWith(env))

        assertTrue(failure.error.message!!.startsWith("conflict: service account"))
        assertTrue(failure.error.message!!.contains("displayName expected 'new', found 'old'"))
    }

    @Test
    fun `a NOT_FOUND service account is created`() = runBlocking {
        val env = GcpEnv { command ->
            if (command.contains(" describe ")) GcpReply(exit = 1, stderr = "NOT_FOUND: account missing")
            else GcpReply()
        }
        val task = GcloudServiceAccountEnsure("sa").apply {
            project = "cityscape"
            accountId = "deployer"
            displayName = "deployer"
        }

        assertSuccess(task.runWith(env))

        assertEquals(
            listOf(
                "gcloud iam service-accounts describe deployer@cityscape.iam.gserviceaccount.com --project cityscape --format=json --quiet",
                "gcloud iam service-accounts create deployer --project cityscape --display-name deployer --quiet"
            ),
            env.commands
        )
    }

    @Test
    fun `dry run plans creation without running it`() = runBlocking {
        val env = GcpEnv { GcpReply(exit = 1, stderr = "NOT_FOUND") }
        val task = GcloudServiceAccountEnsure("sa").apply {
            project = "cityscape"
            accountId = "deployer"
            displayName = "deployer"
        }

        assertSuccess(task.runWith(env, dryRun = true))

        assertEquals(1, env.commands.size)
    }

    @Test
    fun `a failed create is reported`() = runBlocking {
        val env = GcpEnv { command ->
            if (command.contains(" describe ")) GcpReply(exit = 1, stderr = "NOT_FOUND")
            else GcpReply(exit = 9, stderr = "quota")
        }
        val task = GcloudServiceAccountEnsure("sa").apply {
            project = "cityscape"
            accountId = "deployer"
            displayName = "deployer"
        }

        val failure = assertFailure(task.runWith(env))

        assertTrue(failure.error.message!!.contains("Could not create service account"))
    }

    @Test
    fun `a describe failure other than NOT_FOUND stops the task`() = runBlocking {
        val env = GcpEnv { GcpReply(exit = 3, stderr = "permission denied") }
        val task = GcloudServiceAccountEnsure("sa").apply {
            project = "cityscape"
            accountId = "deployer"
            displayName = "deployer"
        }

        val failure = assertFailure(task.runWith(env))

        assertTrue(failure.error.message!!.contains("Could not describe service account"))
    }

    @Test
    fun `dry run reuses a matching service account`() = runBlocking {
        val env = GcpEnv { GcpReply(stdout = """{"displayName":"deployer"}""") }
        val task = GcloudServiceAccountEnsure("sa").apply {
            project = "cityscape"
            accountId = "deployer"
            displayName = "deployer"
        }

        assertSuccess(task.runWith(env, dryRun = true))
    }
}

class GcpWorkloadIdentityPoolEnsureTest {

    private fun task() = GcloudWorkloadIdentityPoolEnsure("pool").apply {
        project = "cityscape"
        poolId = "github"
        displayName = "github-pool"
    }

    @Test
    fun `an existing matching pool is reused`() = runBlocking {
        val env = GcpEnv { GcpReply(stdout = """{"displayName":"github-pool","state":"ACTIVE"}""") }

        val result = assertSuccess(task().runWith(env))

        assertEquals("projects/cityscape/locations/global/workloadIdentityPools/github", result.outputs.name.get())
        assertEquals(
            "gcloud iam workload-identity-pools describe github --location=global --project cityscape --format=json --quiet",
            env.commands.single()
        )
    }

    @Test
    fun `a DELETED pool is a conflict`() = runBlocking {
        val env = GcpEnv { GcpReply(stdout = """{"state":"DELETED","displayName":"github-pool"}""") }

        val failure = assertFailure(task().runWith(env))

        assertTrue(failure.error.message!!.contains("is DELETED; undelete it"))
    }

    @Test
    fun `a display name mismatch is a conflict`() = runBlocking {
        val env = GcpEnv { GcpReply(stdout = """{"state":"ACTIVE","displayName":"other"}""") }

        val failure = assertFailure(task().runWith(env))

        assertTrue(failure.error.message!!.contains("displayName expected 'github-pool', found 'other'"))
    }

    @Test
    fun `a missing pool is created`() = runBlocking {
        val env = GcpEnv { command ->
            if (command.contains(" describe ")) GcpReply(exit = 1, stderr = "NOT_FOUND") else GcpReply()
        }

        assertSuccess(task().runWith(env))

        assertEquals(
            listOf(
                "gcloud iam workload-identity-pools describe github --location=global --project cityscape --format=json --quiet",
                "gcloud iam workload-identity-pools create github --location=global --project cityscape --display-name github-pool --quiet"
            ),
            env.commands
        )
    }

    @Test
    fun `a failed create is reported`() = runBlocking {
        val env = GcpEnv { command ->
            if (command.contains(" describe ")) GcpReply(exit = 1, stderr = "NOT_FOUND") else GcpReply(exit = 2, stderr = "boom")
        }

        val failure = assertFailure(task().runWith(env))

        assertTrue(failure.error.message!!.contains("Could not create workload identity pool"))
    }

    @Test
    fun `a describe failure other than NOT_FOUND stops the task`() = runBlocking {
        val env = GcpEnv { GcpReply(exit = 3, stderr = "permission denied") }

        val failure = assertFailure(task().runWith(env))

        assertTrue(failure.error.message!!.contains("Could not describe workload identity pool"))
    }

    @Test
    fun `dry run plans pool creation`() = runBlocking {
        val env = GcpEnv { GcpReply(exit = 1, stderr = "NOT_FOUND") }

        assertSuccess(task().runWith(env, dryRun = true))
        assertEquals(1, env.commands.size)
    }

    @Test
    fun `dry run reuses an existing pool`() = runBlocking {
        val env = GcpEnv { GcpReply(stdout = """{"displayName":"github-pool"}""") }

        assertSuccess(task().runWith(env, dryRun = true))
    }
}

class GcpOidcProviderEnsureTest {

    private fun task() = GcloudOidcProviderEnsure("provider").apply {
        project = "cityscape"
        poolId = "github"
        providerId = "github-oidc"
        issuerUri = "https://issuer"
        attributeMapping = linkedMapOf("google.subject" to "assertion.sub", "attribute.repository" to "assertion.repository")
        attributeCondition = "claim.sub"
    }

    private val matchingJson = """
        {"attributeMapping":{"google.subject":"assertion.sub","attribute.repository":"assertion.repository"},
         "oidc":{"issuerUri":"https://issuer"},"attributeCondition":"claim.sub"}
    """.trimIndent()

    @Test
    fun `an existing matching provider is reused`() = runBlocking {
        val env = GcpEnv { GcpReply(stdout = matchingJson) }

        val result = assertSuccess(task().runWith(env))

        assertEquals(
            "projects/cityscape/locations/global/workloadIdentityPools/github/providers/github-oidc",
            result.outputs.name.get()
        )
        assertEquals(
            "gcloud iam workload-identity-pools providers describe github-oidc --workload-identity-pool github --location=global --project cityscape --format=json --quiet",
            env.commands.single()
        )
    }

    @Test
    fun `an issuer mismatch is a conflict`() = runBlocking {
        val env = GcpEnv { GcpReply(stdout = matchingJson.replace("https://issuer", "https://other")) }

        val failure = assertFailure(task().runWith(env))

        assertTrue(failure.error.message!!.contains("issuerUri expected 'https://issuer', found 'https://other'"))
    }

    @Test
    fun `a mapping mismatch is a conflict`() = runBlocking {
        val env = GcpEnv { GcpReply(stdout = matchingJson.replace("assertion.repository", "assertion.ref")) }

        val failure = assertFailure(task().runWith(env))

        assertTrue(failure.error.message!!.contains("attributeMapping expected"))
    }

    @Test
    fun `a condition mismatch is a conflict`() = runBlocking {
        val env = GcpEnv { GcpReply(stdout = matchingJson.replace("claim.sub", "claim.other")) }

        val failure = assertFailure(task().runWith(env))

        assertTrue(failure.error.message!!.contains("attributeCondition expected 'claim.sub'"))
    }

    @Test
    fun `invalid provider JSON fails`() = runBlocking {
        val env = GcpEnv { GcpReply(stdout = "not json") }

        val failure = assertFailure(task().runWith(env))

        assertTrue(failure.error.message!!.contains("Invalid provider JSON"))
    }

    @Test
    fun `a missing provider is created with the mapping arguments`() = runBlocking {
        val env = GcpEnv { command ->
            if (command.contains(" describe ")) GcpReply(exit = 1, stderr = "NOT_FOUND") else GcpReply()
        }

        assertSuccess(task().runWith(env))

        assertEquals(
            "gcloud iam workload-identity-pools providers create-oidc github-oidc --workload-identity-pool github --location=global --project cityscape --issuer-uri https://issuer --attribute-mapping google.subject=assertion.sub,attribute.repository=assertion.repository --attribute-condition claim.sub --quiet",
            env.commands[1]
        )
    }

    @Test
    fun `a failed create is reported`() = runBlocking {
        val env = GcpEnv { command ->
            if (command.contains(" describe ")) GcpReply(exit = 1, stderr = "NOT_FOUND") else GcpReply(exit = 8, stderr = "conflict")
        }

        val failure = assertFailure(task().runWith(env))

        assertTrue(failure.error.message!!.contains("Could not create provider"))
    }

    @Test
    fun `dry run plans provider creation`() = runBlocking {
        val env = GcpEnv { GcpReply(exit = 1, stderr = "NOT_FOUND") }

        assertSuccess(task().runWith(env, dryRun = true))
        assertEquals(1, env.commands.size)
    }

    @Test
    fun `dry run reuses an existing provider`() = runBlocking {
        val env = GcpEnv { GcpReply(stdout = matchingJson) }

        assertSuccess(task().runWith(env, dryRun = true))
    }

    @Test
    fun `a describe failure other than NOT_FOUND stops the task`() = runBlocking {
        val env = GcpEnv { GcpReply(exit = 3, stderr = "permission denied") }

        val failure = assertFailure(task().runWith(env))

        assertTrue(failure.error.message!!.contains("Could not describe provider"))
    }
}

class GcpStorageBucketEnsureTest {

    private fun task() = GcloudStorageBucketEnsure("bucket").apply {
        project = "cityscape"
        bucket = "cityscape-assets"
        location = "us-central1"
    }

    private val hardenedJson = """
        {"location":"US-CENTRAL1",
         "versioning":{"enabled":true},
         "iamConfiguration":{"uniformBucketLevelAccess":{"enabled":true},"publicAccessPrevention":"enforced"}}
    """.trimIndent()

    @Test
    fun `a matching hardened bucket is reused`() = runBlocking {
        val env = GcpEnv { GcpReply(stdout = hardenedJson) }

        val result = assertSuccess(task().runWith(env))

        assertEquals("gs://cityscape-assets", result.outputs.url.get())
        assertEquals("gcloud storage buckets describe gs://cityscape-assets --format=json --quiet", env.commands.single())
    }

    @Test
    fun `bucket configuration drift is a conflict`() = runBlocking {
        val env = GcpEnv {
            GcpReply(stdout = """{"location":"europe-west1","versioning":{"enabled":false},"iamConfiguration":{}}""")
        }

        val failure = assertFailure(task().runWith(env))

        val message = failure.error.message!!
        assertTrue(message.contains("location expected us-central1, found europe-west1"))
        assertTrue(message.contains("versioning is disabled"))
        assertTrue(message.contains("uniform bucket-level access is disabled"))
        assertTrue(message.contains("public access prevention is not enforced"))
    }

    @Test
    fun `a missing bucket is created and versioning is enabled`() = runBlocking {
        val env = GcpEnv { command ->
            if (command.contains(" describe ")) GcpReply(exit = 1, stderr = "404 not found") else GcpReply()
        }

        assertSuccess(task().runWith(env))

        assertEquals(
            listOf(
                "gcloud storage buckets describe gs://cityscape-assets --format=json --quiet",
                "gcloud storage buckets create gs://cityscape-assets --project cityscape --location us-central1 --uniform-bucket-level-access --public-access-prevention --quiet",
                "gcloud storage buckets update gs://cityscape-assets --versioning --quiet"
            ),
            env.commands
        )
    }

    @Test
    fun `a failed create is reported`() = runBlocking {
        val env = GcpEnv { command ->
            if (command.contains(" describe ")) GcpReply(exit = 1, stderr = "not found") else GcpReply(exit = 2, stderr = "boom")
        }

        val failure = assertFailure(task().runWith(env))

        assertTrue(failure.error.message!!.contains("Could not create bucket"))
    }

    @Test
    fun `a failed versioning update is reported`() = runBlocking {
        val env = GcpEnv { command ->
            when {
                command.contains(" describe ") -> GcpReply(exit = 1, stderr = "not found")
                command.contains(" create ") -> GcpReply()
                else -> GcpReply(exit = 3, stderr = "boom")
            }
        }

        val failure = assertFailure(task().runWith(env))

        assertTrue(failure.error.message!!.contains("Could not enable versioning"))
    }

    @Test
    fun `invalid bucket JSON fails`() = runBlocking {
        val env = GcpEnv { GcpReply(stdout = "not json") }

        val failure = assertFailure(task().runWith(env))

        assertTrue(failure.error.message!!.contains("Invalid bucket JSON"))
    }

    @Test
    fun `a describe failure other than not found stops the task`() = runBlocking {
        val env = GcpEnv { GcpReply(exit = 3, stderr = "permission denied") }

        val failure = assertFailure(task().runWith(env))

        assertTrue(failure.error.message!!.contains("Could not describe gs://cityscape-assets"))
    }

    @Test
    fun `dry run plans creation without executing it`() = runBlocking {
        val env = GcpEnv { GcpReply(exit = 1, stderr = "404") }

        assertSuccess(task().runWith(env, dryRun = true))
        assertEquals(1, env.commands.size)
    }

    @Test
    fun `dry run reuses an existing bucket`() = runBlocking {
        val env = GcpEnv { GcpReply(stdout = hardenedJson) }

        assertSuccess(task().runWith(env, dryRun = true))
    }
}

class GcpKmsKeyEnsureTest {

    private fun task() = GcloudKmsKeyEnsure("kms").apply {
        project = "cityscape"
        location = "global"
        keyRing = "pulumi"
        key = "state"
    }

    @Test
    fun `an existing encrypted key is reused`() = runBlocking {
        val env = GcpEnv { command ->
            if (command.contains("keyrings describe")) GcpReply(stdout = "{}")
            else GcpReply(stdout = """{"purpose":"ENCRYPT_DECRYPT"}""")
        }

        val result = assertSuccess(task().runWith(env))

        assertEquals("projects/cityscape/locations/global/keyRings/pulumi/cryptoKeys/state", result.outputs.name.get())
        assertEquals(
            listOf(
                "gcloud kms keyrings describe pulumi --location global --project cityscape --format=json --quiet",
                "gcloud kms keys describe state --keyring pulumi --location global --project cityscape --format=json --quiet"
            ),
            env.commands
        )
    }

    @Test
    fun `a key with the wrong purpose is a conflict`() = runBlocking {
        val env = GcpEnv { command ->
            if (command.contains("keyrings describe")) GcpReply(stdout = "{}")
            else GcpReply(stdout = """{"purpose":"ASYMMETRIC_SIGN"}""")
        }

        val failure = assertFailure(task().runWith(env))

        assertTrue(failure.error.message!!.contains("purpose expected ENCRYPT_DECRYPT, found 'ASYMMETRIC_SIGN'"))
    }

    @Test
    fun `a missing key ring fails outside dry run`() = runBlocking {
        // Missing resources are only tolerated while planning; a real run cannot create one
        // on the strength of a NOT_FOUND describe.
        val env = GcpEnv { GcpReply(exit = 1, stderr = "NOT_FOUND") }

        val failure = assertFailure(task().runWith(env))

        assertTrue(failure.error.message!!.contains("Could not describe key ring"))
        assertEquals(1, env.commands.size)
    }

    @Test
    fun `a missing key fails outside dry run`() = runBlocking {
        val env = GcpEnv { command ->
            if (command.contains("keyrings describe")) GcpReply() else GcpReply(exit = 1, stderr = "NOT_FOUND")
        }

        val failure = assertFailure(task().runWith(env))

        assertTrue(failure.error.message!!.contains("Could not describe key"))
        assertEquals(2, env.commands.size)
    }

    @Test
    fun `dry run plans a missing key ring and key`() = runBlocking {
        val env = GcpEnv { GcpReply(exit = 1, stderr = "NOT_FOUND") }

        assertSuccess(task().runWith(env, dryRun = true))

        assertEquals(
            listOf(
                "gcloud kms keyrings describe pulumi --location global --project cityscape --format=json --quiet",
                "gcloud kms keys describe state --keyring pulumi --location global --project cityscape --format=json --quiet"
            ),
            env.commands
        )
    }

    @Test
    fun `a failed key ring describe stops when not in dry run`() = runBlocking {
        val env = GcpEnv { GcpReply(exit = 3, stderr = "permission denied") }

        val failure = assertFailure(task().runWith(env))

        assertTrue(failure.error.message!!.contains("Could not describe key ring"))
    }

    @Test
    fun `a failed key describe stops even when the ring exists`() = runBlocking {
        val env = GcpEnv { command ->
            if (command.contains("keyrings describe")) GcpReply() else GcpReply(exit = 3, stderr = "permission denied")
        }

        val failure = assertFailure(task().runWith(env))

        assertTrue(failure.error.message!!.contains("Could not describe key"))
    }

    @Test
    fun `dry run reuses an existing key`() = runBlocking {
        val env = GcpEnv { GcpReply(stdout = """{"purpose":"ENCRYPT_DECRYPT"}""") }

        assertSuccess(task().runWith(env, dryRun = true))
    }
}

class GcpIamBindingEnsureTest {

    private val member = "serviceAccount:deployer@cityscape.iam.gserviceaccount.com"
    private val role = "roles/run.admin"

    private fun task(bindingScope: String, resourceName: String = "cityscape"): GcloudIamBindingEnsure {
        val task = GcloudIamBindingEnsure("iam")
        task.project = "cityscape"
        task.scope = bindingScope
        task.role = role
        task.resource.set(resourceName)
        task.member.set(member)
        return task
    }

    private val presentPolicy = """
        {"bindings":[{"role":"roles/run.admin","members":["serviceAccount:deployer@cityscape.iam.gserviceaccount.com"]}]}
    """.trimIndent()

    @Test
    fun `an existing project binding is reused`() = runBlocking {
        val env = GcpEnv { GcpReply(stdout = presentPolicy) }

        val result = assertSuccess(task("project").runWith(env))

        assertTrue(result.outputs.present.get())
        assertEquals("gcloud projects get-iam-policy cityscape --format=json --quiet", env.commands.single())
    }

    @Test
    fun `a missing project binding is added`() = runBlocking {
        val env = GcpEnv { command ->
            if (command.contains(" get-iam-policy ")) GcpReply(stdout = """{"bindings":[]}""") else GcpReply()
        }

        assertSuccess(task("project").runWith(env))

        assertEquals(
            listOf(
                "gcloud projects get-iam-policy cityscape --format=json --quiet",
                "gcloud projects add-iam-policy-binding cityscape --member $member --role roles/run.admin --quiet"
            ),
            env.commands
        )
    }

    @Test
    fun `a service account policy uses the service account resource`() = runBlocking {
        val env = GcpEnv { GcpReply(stdout = presentPolicy) }

        assertSuccess(task("serviceAccount", "deployer@cityscape.iam.gserviceaccount.com").runWith(env))

        assertEquals(
            "gcloud iam service-accounts get-iam-policy deployer@cityscape.iam.gserviceaccount.com --project cityscape --format=json --quiet",
            env.commands.single()
        )
    }

    @Test
    fun `a missing service account binding is added`() = runBlocking {
        val env = GcpEnv { command ->
            if (command.contains(" get-iam-policy ")) GcpReply(stdout = "{}") else GcpReply()
        }

        assertSuccess(task("serviceAccount", "deployer@cityscape.iam.gserviceaccount.com").runWith(env))

        assertEquals(
            "gcloud iam service-accounts add-iam-policy-binding deployer@cityscape.iam.gserviceaccount.com --project cityscape --member $member --role roles/run.admin --quiet",
            env.commands[1]
        )
    }

    @Test
    fun `a bucket policy uses the gs url`() = runBlocking {
        val env = GcpEnv { GcpReply(stdout = presentPolicy) }

        assertSuccess(task("bucket", "cityscape-assets").runWith(env))

        assertEquals("gcloud storage buckets get-iam-policy gs://cityscape-assets --format=json --quiet", env.commands.single())
    }

    @Test
    fun `a missing bucket binding is added`() = runBlocking {
        val env = GcpEnv { command ->
            if (command.contains(" get-iam-policy ")) GcpReply(stdout = "{}") else GcpReply()
        }

        assertSuccess(task("bucket", "cityscape-assets").runWith(env))

        assertEquals(
            "gcloud storage buckets add-iam-policy-binding gs://cityscape-assets --member $member --role roles/run.admin --quiet",
            env.commands[1]
        )
    }

    @Test
    fun `a kms key policy is addressed by key ring and location`() = runBlocking {
        val env = GcpEnv { GcpReply(stdout = presentPolicy) }
        val resource = "projects/cityscape/locations/global/keyRings/pulumi/cryptoKeys/state"

        assertSuccess(task("kmsKey", resource).runWith(env))

        assertEquals(
            "gcloud kms keys get-iam-policy state --keyring pulumi --location global --project cityscape --format=json --quiet",
            env.commands.single()
        )
    }

    @Test
    fun `a missing kms binding is added`() = runBlocking {
        val env = GcpEnv { command ->
            if (command.contains(" get-iam-policy ")) GcpReply(stdout = "{}") else GcpReply()
        }
        val resource = "projects/cityscape/locations/global/keyRings/pulumi/cryptoKeys/state"

        assertSuccess(task("kmsKey", resource).runWith(env))

        assertEquals(
            "gcloud kms keys add-iam-policy-binding state --keyring pulumi --location global --project cityscape --member $member --role roles/run.admin --quiet",
            env.commands[1]
        )
    }

    @Test
    fun `an unknown scope fails before running anything`() = runBlocking {
        val env = GcpEnv()

        val failure = assertFailure(task("organisation").runWith(env))

        assertTrue(failure.error.message!!.contains("Unknown IAM scope 'organisation'"))
        assertEquals(emptyList<String>(), env.commands)
    }

    @Test
    fun `a failed policy read fails for the project scope`() = runBlocking {
        val env = GcpEnv { GcpReply(exit = 4, stderr = "denied") }

        val failure = assertFailure(task("project").runWith(env))

        assertTrue(failure.error.message!!.contains("Could not read IAM policy"))
    }

    @Test
    fun `dry run plans a non-project binding whose resource does not exist yet`() = runBlocking {
        val env = GcpEnv { GcpReply(exit = 1, stderr = "NOT_FOUND") }

        val result = assertSuccess(task("bucket", "cityscape-assets").runWith(env, dryRun = true))

        assertTrue(result.outputs.present.get())
        assertEquals(1, env.commands.size)
    }

    @Test
    fun `a failed policy read in dry run still fails for a project scope`() = runBlocking {
        val env = GcpEnv { GcpReply(exit = 1, stderr = "NOT_FOUND") }

        val failure = assertFailure(task("project").runWith(env, dryRun = true))

        assertTrue(failure.error.message!!.contains("Could not read IAM policy"))
    }

    @Test
    fun `a failed policy read in dry run still fails for a non-missing resource`() = runBlocking {
        val env = GcpEnv { GcpReply(exit = 1, stderr = "permission denied") }

        val failure = assertFailure(task("bucket", "cityscape-assets").runWith(env, dryRun = true))

        assertTrue(failure.error.message!!.contains("Could not read IAM policy"))
    }

    @Test
    fun `a failed binding add is reported`() = runBlocking {
        val env = GcpEnv { command ->
            if (command.contains(" get-iam-policy ")) GcpReply(stdout = "{}") else GcpReply(exit = 5, stderr = "denied")
        }

        val failure = assertFailure(task("project").runWith(env))

        assertTrue(failure.error.message!!.contains("Could not add IAM binding"))
    }

    @Test
    fun `dry run plans a project binding without adding it`() = runBlocking {
        val env = GcpEnv { command ->
            if (command.contains(" get-iam-policy ")) GcpReply(stdout = "{}") else GcpReply()
        }

        assertSuccess(task("project").runWith(env, dryRun = true))

        assertEquals(1, env.commands.size)
    }
}

class GcpParsingEdgeCasesTest {

    @Test
    fun `invalid objects parse to null`() {
        assertEquals(null, parseGcpObject("not json"))
        assertEquals(null, parseGcpObject("[]"))
        assertEquals(mapOf("location" to "us-central1"), parseGcpObject("""{"location":"us-central1"}"""))
    }

    @Test
    fun `service entries without config are skipped`() {
        assertEquals(
            setOf("run.googleapis.com"),
            parseEnabledServices("""[{"name":"ignored"},{"config":{"name":"run.googleapis.com"}}]""")
        )
    }

    @Test
    fun `missing resource detection ignores unrelated failures`() {
        assertTrue(isMissingResource("Error 404"))
        assertTrue(isMissingResource("The resource was not found"))
        assertTrue(isMissingResource("unknown service account"))
        assertTrue(isMissingResource("API is not enabled on project x"))
        assertTrue(isMissingResource("service is disabled"))
        assertTrue(isMissingResource("NOT_FOUND"))
        assertTrue(!isMissingResource("permission denied"))
    }

    @Test
    fun `null input means the resource must be created`() {
        assertEquals(EnsureDecision.Create, decideEnsure(null, emptyMap()))
    }
}
