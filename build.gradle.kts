import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.testing.Test
import org.gradle.testing.jacoco.plugins.JacocoPluginExtension
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension
import org.gradle.testing.jacoco.tasks.JacocoCoverageVerification
import org.gradle.testing.jacoco.tasks.JacocoReport
import java.math.BigDecimal

plugins {
    id("org.jetbrains.kotlin.jvm") version "2.2.10" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.2.10" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.10" apply false
    id("com.google.protobuf") version "0.9.4" apply false
    id("maven-publish")
    jacoco
}

// The root project owns the merged coverage report (and therefore JaCoCo's Ant task), so it
// needs its own repository declaration and the same tool version the modules use.
repositories {
    mavenCentral()
}

jacoco {
    toolVersion = "0.8.12"
}

// Every module's unit-test run and the Gherkin suite write a `test.exec` under their own build
// directory. A module's coverage is measured against the union of both: the Gherkin scenarios
// exercise core, daemon, cli and task modules end to end, so ignoring them would understate it.
val coverageExecFiles = fileTree(rootDir) {
    include("*/build/jacoco/*.exec")
    include("*/*/build/jacoco/*.exec")
}

// Generated protobuf/gRPC classes are not hand-written code and would otherwise dominate the
// core module's denominator.
val coverageExcludedPackages = listOf("io/kartographer/daemon/proto/**")

subprojects {
    apply(plugin = "maven-publish")

    group = "io.kartographer"
    // `-Pversion=0.1.0` overrides this for a release bundle; SNAPSHOT stays the default.
    version = providers.gradleProperty("version").getOrElse("0.1.0-SNAPSHOT")

    plugins.withType<org.jetbrains.kotlin.gradle.plugin.KotlinPluginWrapper> {
        apply(plugin = "jacoco")
        extensions.configure<JacocoPluginExtension> {
            toolVersion = "0.8.12"
        }
        tasks.withType<Test>().configureEach {
            extensions.configure<JacocoTaskExtension> {
                isIncludeNoLocationClasses = true
                excludes = listOf("jdk.internal.*")
            }
        }

        val moduleSourceSets = extensions.getByName("sourceSets") as SourceSetContainer
        val mainClasses = moduleSourceSets.getByName("main").output.asFileTree.matching {
            exclude(coverageExcludedPackages)
        }

        tasks.named<JacocoReport>("jacocoTestReport") {
            executionData.setFrom(coverageExecFiles)
            classDirectories.setFrom(mainClasses)
        }

        // Fast iteration target: this module's unit tests only, no Gherkin suite. If unit
        // coverage alone clears 80%, the merged e2e run necessarily does too.
        val unitTestExec = tasks.named<Test>("test").map {
            it.extensions.getByType(JacocoTaskExtension::class.java).destinationFile
        }
        tasks.register<JacocoReport>("unitCoverageReport") {
            group = "verification"
            description = "JaCoCo report for $path using only its own unit tests."
            dependsOn("test")
            executionData.setFrom(unitTestExec)
            classDirectories.setFrom(mainClasses)
            sourceDirectories.setFrom(moduleSourceSets.getByName("main").allSource.srcDirs)
            reports {
                html.required.set(true)
                xml.required.set(true)
                csv.required.set(false)
            }
        }

        // The integration-tests module only holds test sources; its execution data feeds the
        // other modules' reports instead of being gated on its own.
        if (path != ":integration-tests") {
            tasks.named<JacocoCoverageVerification>("jacocoTestCoverageVerification") {
                executionData.setFrom(coverageExecFiles)
                classDirectories.setFrom(mainClasses)
                violationRules {
                    rule {
                        element = "BUNDLE"
                        limit {
                            counter = "LINE"
                            value = "COVEREDRATIO"
                            minimum = BigDecimal("0.80")
                        }
                    }
                }
            }
        }

        publishing {
            publications {
                create<MavenPublication>("maven") {
                    from(components["java"])
                    pom {
                        licenses {
                            license {
                                name.set("MIT")
                                url.set("https://opensource.org/licenses/MIT")
                            }
                        }
                    }
                }
            }
        }
    }
}

// The merged, human-readable report over every module. It is deliberately separate from each
// module's report so CI can archive one artifact that shows the whole picture.
tasks.register<JacocoReport>("coverageReport") {
    group = "verification"
    description = "Merged JaCoCo report for every module, unit tests plus the Gherkin suite."
    executionData.setFrom(coverageExecFiles)
    reports {
        html.required.set(true)
        xml.required.set(true)
        csv.required.set(false)
    }
}

// `coverage` is the single local/CI entry point: run every unit test, run the Gherkin suite,
// then enforce the per-module 80% line-coverage rule.
tasks.register("coverageVerify") {
    group = "verification"
    description = "Fails if any module is below its line-coverage threshold."
}

tasks.register("coverage") {
    group = "verification"
    description = "Run all tests and enforce per-module line coverage."
    dependsOn("coverageReport", "coverageVerify")
}

tasks.register("unitCoverage") {
    group = "verification"
    description = "Per-module JaCoCo reports from unit tests only (fast local loop)."
}

gradle.projectsEvaluated {
    val covered = subprojects.filter { it.plugins.hasPlugin("jacoco") }
    val allTestTasks = covered.mapNotNull { it.tasks.findByName("test") }

    covered.forEach { module ->
        module.tasks.matching {
            it.name == "jacocoTestReport" || it.name == "jacocoTestCoverageVerification"
        }.configureEach {
            dependsOn(allTestTasks)
        }
    }

    val report = tasks.named<JacocoReport>("coverageReport").get()
    report.dependsOn(allTestTasks)
    report.classDirectories.setFrom(
        covered.filter { it.path != ":integration-tests" }.map {
            (it.extensions.getByName("sourceSets") as SourceSetContainer)
                .getByName("main").output.asFileTree.matching {
                    exclude(coverageExcludedPackages)
                }
        }
    )
    report.sourceDirectories.setFrom(
        covered.filter { it.path != ":integration-tests" }.map {
            (it.extensions.getByName("sourceSets") as SourceSetContainer)
                .getByName("main").allSource.srcDirs
        }
    )

    tasks.named("coverageVerify") {
        dependsOn(covered
            .filter { it.path != ":integration-tests" }
            .map { it.tasks.named("jacocoTestCoverageVerification") })
    }

    tasks.named("unitCoverage") {
        dependsOn(covered
            .filter { it.path != ":integration-tests" }
            .map { it.tasks.named("unitCoverageReport") })
    }
}
