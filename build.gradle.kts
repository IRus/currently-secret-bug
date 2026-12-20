plugins {
    kotlin("jvm") version "2.5.0"
}

repositories {
    mavenCentral()
}

kotlin {
    jvmToolchain {
        languageVersion = JavaLanguageVersion.of(17)
        @Suppress("UnstableApiUsage")
        vendor = JvmVendorSpec.of("graalvm")
    }
}

val jmh = sourceSets.create("jmh")
configurations[jmh.implementationConfigurationName].extendsFrom(configurations.implementation.get())

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")

    testImplementation(kotlin("test-junit5"))
    testImplementation("org.jetbrains.lincheck:lincheck:4.0")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

    add(jmh.implementationConfigurationName, sourceSets.main.get().output)
    add(jmh.implementationConfigurationName, "org.openjdk.jmh:jmh-core:1.37")
    add(jmh.annotationProcessorConfigurationName, "org.openjdk.jmh:jmh-generator-annprocess:1.37")
}

tasks.test {
    useJUnitPlatform()
    inputs.file("docs/index.html")
}

tasks.register<JavaExec>("jmh") {
    group = "benchmark"
    classpath = jmh.runtimeClasspath
    mainClass.set("org.openjdk.jmh.Main")
    javaLauncher.set(javaToolchains.launcherFor(java.toolchain))
}
