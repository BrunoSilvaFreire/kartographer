import java.io.File

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.compose")
    application
}

repositories {
    mavenCentral()
    google()
}

// The CLI is a thin gRPC client: it parses arguments, renders output, and forwards
// everything else to the daemon. It deliberately does NOT depend on the task modules or the
// Kotlin compiler — those live in :daemon now, and keeping them off this classpath is what
// makes `karto` start quickly.
dependencies {
    implementation(project(":core"))
    implementation("com.github.ajalt.clikt:clikt:4.4.0")
    implementation("com.jakewharton.mosaic:mosaic-runtime:0.18.0")

    // gRPC: core exposes the generated stubs, but its own gRPC dependencies are
    // `implementation`, so the client needs them declared here to compile against.
    implementation("io.grpc:grpc-netty-shaded:1.60.0")
    implementation("io.grpc:grpc-protobuf:1.60.0")
    implementation("io.grpc:grpc-stub:1.60.0")
    implementation("io.grpc:grpc-kotlin-stub:1.4.1")
    implementation("com.google.protobuf:protobuf-kotlin:3.25.1")

    implementation("org.slf4j:slf4j-api:2.0.12")
    implementation("ch.qos.logback:logback-classic:1.5.3")

    testImplementation("org.junit.jupiter:junit-jupiter:5.10.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

application {
    mainClass.set("io.kartographer.cli.MainKt")
    applicationDefaultJvmArgs = listOf("-Xmx256m", "-XX:+UseSerialGC")
}

tasks.startScripts {
    optsEnvironmentVar = "KARTOGRAPHER_OPTS"
}

tasks.test {
    useJUnitPlatform()
    // Command tests drive the real daemon-facing code against an in-process fake daemon
    // (see FakeDaemon in the test sources). Pointing the CLI's socket override at a path
    // inside this module's build directory keeps the tests hermetic: they never touch a
    // developer's running daemon or leave a socket behind in $HOME.
    environment(
        "KARTOGRAPHER_DAEMON_SOCKET",
        layout.buildDirectory.file("test-daemon/daemon.sock").get().asFile.absolutePath
    )
}

// ---------------------------------------------------------------------------------------------
// Bundled agent skills
//
// `docs/skills/` is the source of truth for the skill guides. `karto skills install` reads them
// from the CLI jar, so they are copied into this module's resources at build time together with a
// generated index the CLI can enumerate from a jar (a jar cannot list a directory portably).
// Nothing is duplicated in the repository: the generated tree lives under build/.
// ---------------------------------------------------------------------------------------------
val skillsSourceDir = rootProject.layout.projectDirectory.dir("docs/skills")

/** Reads the `description:` field out of a SKILL.md YAML front matter block. */
fun skillDescriptionOf(file: java.io.File): String {
    val lines = file.readLines()
    val start = lines.indexOfFirst { it.trim() == "---" }
    if (start < 0) return ""
    val end = lines.drop(start + 1).indexOfFirst { it.trim() == "---" }
    if (end < 0) return ""
    val header = lines.subList(start + 1, start + 1 + end)
    val descriptionStart = header.indexOfFirst { it.startsWith("description:") }
    if (descriptionStart < 0) return ""
    val first = header[descriptionStart].removePrefix("description:").trim()
    val continuation = header.drop(descriptionStart + 1)
        .takeWhile { it.isBlank() || it.firstOrNull()?.isWhitespace() == true }
        .filter { it.isNotBlank() }
        .map { it.trim() }
    return (listOf(first) + continuation).filter { it.isNotEmpty() }.joinToString(" ")
}

val generateSkillResources = tasks.register("generateSkillResources") {
    group = "build"
    description = "Package docs/skills/** into the CLI resources with a generated index."

    val sourceDir = skillsSourceDir.asFile
    val outputDir = layout.buildDirectory.dir("generated/skill-resources").get().asFile
    inputs.dir(sourceDir).withPropertyName("skills")
    outputs.dir(outputDir).withPropertyName("resources")

    doLast {
        outputDir.deleteRecursively()
        val skills = sourceDir.listFiles { file -> file.isDirectory && File(file, "SKILL.md").isFile }
            .orEmpty()
            .sortedBy { it.name }
        if (skills.isEmpty()) {
            throw GradleException("No SKILL.md files found under $sourceDir; karto skills install would be empty.")
        }

        val index = StringBuilder()
        for (skill in skills) {
            val documentation = File(skill, "SKILL.md")
            val destination = File(outputDir, "skills/${skill.name}/SKILL.md")
            destination.parentFile.mkdirs()
            documentation.copyTo(destination, overwrite = true)

            if (index.isNotEmpty()) index.append(",\n")
            index.append("    {")
            index.append("\"name\":\"${escapeJsonForIndex(skill.name)}\",")
            index.append("\"description\":\"${escapeJsonForIndex(skillDescriptionOf(documentation))}\"")
            index.append("}")
        }

        val indexFile = File(outputDir, "skills/index.json")
        indexFile.parentFile.mkdirs()
        indexFile.writeText(
            "{\n  \"schemaVersion\": 1,\n  \"skills\": [\n$index\n  ]\n}\n"
        )
    }
}

fun escapeJsonForIndex(value: String): String = buildString {
    for (c in value) {
        when (c) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c.code < 0x20) append(String.format("\\u%04x", c.code)) else append(c)
        }
    }
}

sourceSets.main {
    resources.srcDir(generateSkillResources)
}

tasks.named("processResources") {
    dependsOn(generateSkillResources)
}
