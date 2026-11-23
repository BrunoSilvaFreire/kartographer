plugins {
    id("org.jetbrains.kotlin.jvm")
    jacoco
}

repositories {
    mavenCentral()
    google()
}

dependencies {
    implementation(project(":core"))
    implementation(project(":cli"))
    // Pipeline loading and the project cache live in the daemon now.
    implementation(project(":daemon"))
    implementation(project(":tasks:go"))
    implementation(project(":tasks:proto"))
    implementation(project(":tasks:gradle"))
    implementation(project(":tasks:containers"))
    implementation(project(":tasks:python"))
    implementation(project(":tasks:flutter"))
    implementation(project(":tasks:pulumi"))
    implementation(project(":tasks:ansible"))
    implementation(project(":tasks:apt"))

    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.0")
    testImplementation("org.jetbrains.kotlin:kotlin-test")

    // Cucumber
    testImplementation("io.cucumber:cucumber-java:7.18.0")
    testImplementation("io.cucumber:cucumber-junit-platform-engine:7.18.0")
    testImplementation("org.junit.platform:junit-platform-suite:1.10.1")
    testImplementation(testFixtures(project(":core")))
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    // The local-plugin fixture builds a separate Gradle project that resolves
    // io.kartographer:*:0.1.0-SNAPSHOT from mavenLocal. Publish every sibling module first,
    // or a clean machine (CI) has nothing for that fixture to compile against.
    rootProject.subprojects
        .filter { it.path != project.path }
        .forEach { sibling ->
            dependsOn(sibling.tasks.matching { it.name == "publishToMavenLocal" })
        }
    // Show test output in console
    testLogging {
        events("passed", "skipped", "failed")
    }

    // Propagate Cucumber tag filter if provided via -Pcucumber.filter.tags="..." or system property
    val filterTags = project.findProperty("cucumber.filter.tags") as? String
        ?: System.getProperty("cucumber.filter.tags")
    if (!filterTags.isNullOrBlank()) {
        systemProperty("cucumber.filter.tags", filterTags)
    }

    // Coverage is merged and gated at the root: `./gradlew coverage` runs this suite plus every
    // unit test and produces one per-module report. The previous aggregate report here mixed
    // module classes into this module's report and could not enforce a per-module rule.
}
