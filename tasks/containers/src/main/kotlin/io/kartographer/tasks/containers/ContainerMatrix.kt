package io.kartographer.tasks.containers

import io.kartographer.core.model.ExecutionContext
import io.kartographer.core.model.ExecutionResult
import io.kartographer.core.model.InputSet
import io.kartographer.core.model.NoOutputs
import io.kartographer.core.model.Task
import io.kartographer.dsl.GroupSpec
// TODO: move this import into the io.kartographer.core block above to keep imports sorted.
import io.kartographer.core.scheduler.TaskStateStore

data class ImmutableReleaseTagInputs(var version: String) : InputSet()

class ImmutableReleaseTag(name: String) : Task<ImmutableReleaseTagInputs, NoOutputs>(name) {
    val version = property<String>().withCLI("version", "Override the image version")

    init {
        upToDateWhen { context, task ->
            TaskStateStore.loadState(context, task)?.inputHash == context.inputHash
        }
    }

    override suspend fun buildInputs(context: ExecutionContext) = ImmutableReleaseTagInputs(version.get())
    override fun buildOutputs() = NoOutputs()

    // TODO: also fail when the tag already exists in the registry; otherwise a source change + push overwrites a published release tag (ContainerPush reruns on digest mismatch).
    override suspend fun execute(
        context: ExecutionContext,
        inputSet: ImmutableReleaseTagInputs,
    ): ExecutionResult<NoOutputs> = if (inputSet.version == "latest") {
        failure(
            IllegalArgumentException(
                "Production images require an immutable version (got 'latest'). " +
                    "Set --version to a unique release identifier."
            )
        )
    } else {
        success()
    }
}

/**
 * One image in a project's container set.
 *
 * [deps] names other images in the same set whose build must happen first — a Containerfile
 * that starts `FROM $PROJECT_NAMESPACE/<other>:$PROJECT_VERSION` depends on `<other>`.
 */
data class ContainerImage(
    val name: String,
    val containerfile: String,
    val context: String = ".",
    val deps: List<String> = emptyList(),
    /** Registry image name, when it differs from the task name. */
    val imageName: String = name,
)

/**
 * The buildkit daemon, as a scheduler resource.
 *
 * Every build task runs against the shared `buildkitd` daemon and containerd content store;
 * naming the resource here lets the scheduler bound how many container builds execute at once.
 */
const val CONTAINER_BUILD_RESOURCE = "container-build"

/**
 * Registers the `build/<image>` and `push/<image>` pair for every image in [images], wiring
 * [ContainerImage.deps] into build ordering and each push onto its own build.
 *
 * Every Cityscape repo that ships images had its own copy of this loop; they differed only in
 * which fields their image records happened to carry.
 *
 * With [requireImmutableTag], a `validate_release_tag` guard is registered and every build
 * depends on it, so a production run refuses the mutable `latest` default before it starts
 * pushing anything.
 *
 * [maxConcurrentBuilds] caps how many of these builds hold the shared buildkit daemon at once
 * (see [CONTAINER_BUILD_RESOURCE]). Builds that are far apart in the dependency graph still
 * overlap up to that cap.
 *
 * Returns the builds by image name so a caller can attach extra dependencies — an image built
 * from a compiled artifact needs to depend on whatever produces it.
 */
fun GroupSpec.containerMatrix(
    images: List<ContainerImage>,
    registry: String,
    namespace: String,
    releaseTag: String,
    client: ContainerClient,
    platforms: List<String>,
    containerdNamespace: String = "k8s.io",
    requireImmutableTag: Boolean = false,
    buildArgs: Map<String, String> = emptyMap(),
    maxConcurrentBuilds: Int = 2,
): Map<String, ContainerBuild> {
    val tagGuard = if (requireImmutableTag) {
        task<ImmutableReleaseTag>("validate_release_tag") {
            version.set(releaseTag)
        }
    } else {
        null
    }

    val builds = LinkedHashMap<String, ContainerBuild>()

    group("build") {
        for (image in images) {
            builds[image.name] = task<ContainerBuild>(image.name) {
                imageName.set("$registry/$namespace/${image.imageName}")
                containerfile.set(image.containerfile)
                context.set(image.context)
                containerClient.set(client)
                this.platforms.set(platforms)
                this.namespace.set(containerdNamespace)
                version.set(releaseTag)
                acquires(CONTAINER_BUILD_RESOURCE, maxConcurrentBuilds)
                if (buildArgs.isNotEmpty()) {
                    this.buildArgs.set(buildArgs)
                }
                tagGuard?.let { dependsOn(it) }
                // Declared before use: an image may only depend on one already registered,
                // which is what keeps the set acyclic.
                for (dep in image.deps) {
                    val upstream = builds[dep]
                        ?: throw IllegalArgumentException(
                            "Image '${image.name}' depends on '$dep', which is not defined before it."
                        )
                    dependsOn(upstream)
                }
            }
        }
    }

    group("push") {
        // The group itself exposes --version so `push` can be run as a whole at
        // one release tag; the value is applied to each member push (and, through
        // the shared --version CLI flag, each build) by the CLI's property plumbing.
        property<String> { withCLI("version", "Override the image version to build and push") }
        for (image in images) {
            val build = builds.getValue(image.name)
            task<ContainerPush>(image.name) {
                // A plain dependency on the build: `push/<image> --version=X` still
                // tags the image X, because the CLI applies the shared --version flag
                // to every task in the run that declares it — ContainerBuild included.
                //
                // A parametrized dependency would instead mint a second build
                // invocation (its own TaskInvocationRef and its own state file), so a
                // run that includes both the build and push groups would build the
                // image twice — concurrently, with neither reusing the other's cache.
                val builtImage = dependsOn(build)
                imageRef.setProvider(builtImage.imageRef)
                // The image name already carries the registry host.
                this.registry.set("")
                containerClient.set(client)
                this.namespace.set(containerdNamespace)
            }
        }
    }

    return builds
}
