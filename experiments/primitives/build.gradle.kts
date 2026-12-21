plugins { kotlin("jvm") version "2.5.0" }
repositories { mavenCentral() }

kotlin {
    jvmToolchain {
        languageVersion = JavaLanguageVersion.of(17)
        vendor = JvmVendorSpec.of("graalvm")
    }
    sourceSets.main { kotlin.srcDir("../../src/main/kotlin") }
    sourceSets.test {
        kotlin.srcDir("../../src/test/kotlin")
        kotlin.include("MutexTest.kt", "LincheckRunner.kt", "MutexLincheckTest.kt",
            "WaiterLincheckTest.kt", "Primitive*.kt")
    }
}

val jmh = sourceSets.create("jmh")
configurations[jmh.implementationConfigurationName].extendsFrom(configurations.implementation.get())
dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.11.0")
    testImplementation(kotlin("test-junit5"))
    testImplementation("org.jetbrains.lincheck:lincheck:4.0")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    add(jmh.implementationConfigurationName, sourceSets.main.get().output)
    add(jmh.implementationConfigurationName, "org.openjdk.jmh:jmh-core:1.37")
    add(jmh.annotationProcessorConfigurationName, "org.openjdk.jmh:jmh-generator-annprocess:1.37")
}
tasks.test {
    useJUnitPlatform()
    filter { includeTestsMatching("Primitive*") }
}
tasks.register("runtime") {
    dependsOn(jmh.classesTaskName)
    val tool = javaToolchains.launcherFor(java.toolchain)
    val cp = jmh.runtimeClasspath
    doLast {
        println(tool.get().executablePath.asFile)
        println(cp.asPath)
    }
}
