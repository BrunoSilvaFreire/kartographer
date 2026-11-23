/**
 * `karto skills` — install the bundled agent skill guides.
 *
 * The skills are written in `docs/skills/<name>/SKILL.md` and packaged into the CLI jar at build
 * time (see `cli/build.gradle.kts`), together with a generated `skills/index.json`. Nothing here
 * reads the repository checkout: the same code path works from `./gradlew run`, an installed
 * archive and a container image.
 */
package io.kartographer.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

internal const val SKILLS_INDEX_RESOURCE = "skills/index.json"

/** One packaged skill. [name] is also the directory it is installed into. */
internal data class BundledSkill(val name: String, val description: String? = null) {
    val resourcePath: String get() = "skills/$name/SKILL.md"
}

internal fun parseSkillsIndex(text: String): List<BundledSkill> {
    val root = Json.parseToJsonElement(text).jsonObject
    val entries = root["skills"]?.jsonArray ?: return emptyList()
    return entries.mapNotNull { element ->
        val name = element.jsonObject["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        if (name.isBlank()) return@mapNotNull null
        BundledSkill(name, element.jsonObject["description"]?.jsonPrimitive?.contentOrNull)
    }
}

/** Reads the packaged index and skill bodies through [loader]. */
internal class BundledSkills(private val loader: ClassLoader) {

    fun list(): List<BundledSkill> {
        val index = loader.getResourceAsStream(SKILLS_INDEX_RESOURCE)?.use {
            it.readBytes().toString(Charsets.UTF_8)
        } ?: return emptyList()
        return parseSkillsIndex(index)
    }

    fun read(skill: BundledSkill): String =
        loader.getResourceAsStream(skill.resourcePath)?.use {
            it.readBytes().toString(Charsets.UTF_8)
        } ?: throw IllegalStateException(
            "Bundled skill '${skill.name}' is listed in $SKILLS_INDEX_RESOURCE but " +
                "'${skill.resourcePath}' is missing from the CLI resources"
        )
}

internal enum class SkillOutcome(val label: String) {
    INSTALLED("installed"),
    UPDATED("updated"),
    UNCHANGED("unchanged"),
    WOULD_INSTALL("would install"),
    WOULD_UPDATE("would update"),
    CONFLICT("conflict"),
}

internal data class SkillAction(
    val skill: BundledSkill,
    val outcome: SkillOutcome,
    val path: Path,
)

/**
 * Copies skills into `<target>/<skill>/SKILL.md`.
 *
 * The operation is idempotent: an identical file is left alone, a differing file is only replaced
 * with [install]'s `force` flag. A conflict never clobbers the user's edits.
 */
internal class SkillInstaller(
    private val skills: List<BundledSkill>,
    private val contentOf: (BundledSkill) -> String,
) {

    fun install(target: Path, force: Boolean = false, dryRun: Boolean = false): List<SkillAction> {
        require(!Files.exists(target) || Files.isDirectory(target)) {
            "Skill target '$target' exists but is not a directory"
        }

        return skills.map { skill ->
            val destination = target.resolve(skill.name).resolve("SKILL.md")
            val content = contentOf(skill)
            when {
                !Files.exists(destination) -> {
                    if (!dryRun) write(destination, content)
                    SkillAction(skill, if (dryRun) SkillOutcome.WOULD_INSTALL else SkillOutcome.INSTALLED, destination)
                }

                !Files.isRegularFile(destination) -> SkillAction(skill, SkillOutcome.CONFLICT, destination)

                Files.readString(destination) == content -> SkillAction(skill, SkillOutcome.UNCHANGED, destination)

                force -> {
                    if (!dryRun) write(destination, content)
                    SkillAction(skill, if (dryRun) SkillOutcome.WOULD_UPDATE else SkillOutcome.UPDATED, destination)
                }

                else -> SkillAction(skill, SkillOutcome.CONFLICT, destination)
            }
        }
    }

    private fun write(destination: Path, content: String) {
        destination.parent?.let { Files.createDirectories(it) }
        Files.writeString(destination, content)
    }
}

/**
 * `karto skills` / `karto skills install`.
 *
 * `karto skills` on its own lists what is bundled; `install` writes them so an AI coding agent
 * (OpenCode by default) can pick them up.
 */
class SkillsCommand(
    private val loader: ClassLoader = SkillsCommand::class.java.classLoader,
    private val homeDir: Path = Paths.get(System.getProperty("user.home")),
) : CliktCommand(
    name = "skills",
    help = "Install the bundled Kartographer agent skills",
) {
    private val action by argument("action", help = "Action to run: 'install' (or 'list')").optional()
    private val target by option(
        "--target",
        help = "Directory to install into (default: ~/.config/opencode/skills)",
    )
    private val list by option("--list", help = "List the bundled skills and exit").flag()
    private val dryRun by option("--dry-run", help = "Report what would change without writing").flag()
    private val force by option("--force", help = "Overwrite files that differ from the bundle").flag()

    override fun run() {
        val bundled = BundledSkills(loader)
        val skills = bundled.list()
        if (skills.isEmpty()) {
            echo(
                "Error: no bundled skills found (resource '$SKILLS_INDEX_RESOURCE' is missing " +
                    "from this installation).",
                err = true,
            )
            throw ProgramResult(1)
        }

        if (list) {
            printList(skills)
            return
        }

        when (action?.lowercase()) {
            null, "list" -> {
                printList(skills)
                echo("")
                echo("Install them with: karto skills install [--target <dir>] [--force]")
            }

            "install" -> install(bundled, skills)

            else -> {
                echo("Error: unknown action '${action}'. Use 'karto skills install'.", err = true)
                throw ProgramResult(1)
            }
        }
    }

    private fun printList(skills: List<BundledSkill>) {
        echo("Bundled Kartographer agent skills (${skills.size}):")
        for (skill in skills) {
            val description = skill.description?.trim().orEmpty()
            if (description.isEmpty()) {
                echo("  ${skill.name}")
            } else {
                echo("  ${skill.name}")
                echo("      $description")
            }
        }
    }

    private fun install(bundled: BundledSkills, skills: List<BundledSkill>) {
        val destination = target?.let { Paths.get(it) }
            ?: homeDir.resolve(".config/opencode/skills")
        val absolute = destination.toAbsolutePath().normalize()

        val installer = SkillInstaller(skills) { bundled.read(it) }
        val actions = try {
            installer.install(destination, force = force, dryRun = dryRun)
        } catch (e: IllegalArgumentException) {
            echo("Error: ${e.message}", err = true)
            throw ProgramResult(1)
        } catch (e: IllegalStateException) {
            echo("Error: ${e.message}", err = true)
            throw ProgramResult(1)
        }

        echo(
            "${if (dryRun) "Would install" else "Installed"} ${actions.size} bundled skills into $absolute"
        )
        for (act in actions) {
            val suffix = when (act.outcome) {
                SkillOutcome.CONFLICT -> "  (differs from the bundled version; re-run with --force to overwrite)"
                else -> ""
            }
            echo("  ${act.outcome.label.padEnd(13)} ${act.skill.name}$suffix")
        }

        val conflicts = actions.count { it.outcome == SkillOutcome.CONFLICT }
        echo("")
        if (dryRun) {
            echo("Dry run: nothing was written. Re-run without --dry-run to install.")
        } else {
            echo("Next step: restart your agent session so it loads the skills from $absolute.")
        }

        if (conflicts > 0) {
            echo(
                "Error: $conflicts skill file(s) were not overwritten. " +
                    "Re-run with --force to replace them with the bundled versions.",
                err = true,
            )
            throw ProgramResult(1)
        }
    }
}
