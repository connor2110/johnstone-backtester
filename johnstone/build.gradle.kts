plugins {
    application
    `java-test-fixtures`
    id("me.champeau.jmh") version "0.7.2"
}

group = "johnstone"
version = "0.1.0"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("com.fasterxml.jackson.core:jackson-core:2.18.2")
    implementation("org.apache.commons:commons-compress:1.27.1")

    // johnstone.testing: hand-made tapes, the recording strategy and the like, shared with clark's tests
    testFixturesImplementation("org.apache.commons:commons-compress:1.27.1")

    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("net.jqwik:jqwik:1.9.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<JavaCompile>().configureEach {
    options.release = 21
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
}

application {
    mainClass = "johnstone.cli.Main"
    applicationDefaultJvmArgs = listOf("-Xmx2g")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // the synthetic tapes (tools/tapegen.py) live at the repository root
    systemProperty("testdata", rootProject.file("testdata").absolutePath)
    maxHeapSize = "1g"
    testLogging {
        events("failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// `jmh`: replay throughput (src/jmh/java/johnstone/ReplayBenchmark.java), by default over the
// synthetic league tape; -PjmhTape=DIR replays another.
jmh {
    jmhVersion = "1.37"
    fork = 1
    warmupIterations = 2
    iterations = 5
    timeOnIteration = "10s"
    warmup = "10s"
    jvmArgs = listOf("-Xmx2g")
    benchmarkParameters.put("tapeDir", objects.listProperty<String>().value(
        listOf(providers.gradleProperty("jmhTape").orNull ?: rootProject.file("testdata/league").absolutePath)))
}
