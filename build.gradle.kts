plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

group = "com.netonstream.app"
version = "1.0.0"

repositories { mavenCentral() }

kotlin {
    // No mingw: the msgtrans/neton-io transport has no Windows target yet. Server runs on
    // macOS (dev) and Linux.
    listOf(macosArm64(), linuxX64(), linuxArm64()).forEach { target ->
        val coreInterop = file("$projectDir/../neton/neton-core/build/nativeInterop/${target.name}").absolutePath
        target.binaries.forEach { binary ->
            binary.linkerOpts.add("-L$coreInterop")
            binary.linkerOpts.add("-lenv")
        }
    }

    sourceSets {
        commonMain {
            dependencies {
                implementation("com.netonstream.app:module-system")
                implementation("com.netonstream:neton-core")
                implementation("com.netonstream:neton-database")
                implementation("com.netonstream:neton-redis")
                implementation("com.netonstream:neton-logging")
                implementation("com.netonstream:neton-security")
                // Outbound HTTP for alert webhooks; the engine is chosen by the application.
                implementation("com.netonstream:neton-http")
                // Scheduled alert evaluation (@Job).
                implementation("com.netonstream:neton-jobs")
                // The msgtrans long-connection ingest transport. It brings com.netonstream:io (the
                // renamed neton-io) through its api dependency; the old neton-io coordinate must not be
                // added beside it, both hold the neton.io packages.
                implementation("com.netonstream:msgtrans:0.5.1")
                implementation(libs.kotlinx.serialization.json)
                implementation(libs.kotlinx.coroutines.core)
            }
        }
        commonTest {
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.kotlinx.coroutines.test)
            }
        }
    }
}

// Error message guard (suite rule: business error messages are machine codes, see docs/pulse-errors.md).
// The shared fixture lives in neton-application-contract and only joins the test source set.
kotlin.sourceSets.named("macosArm64Test") { kotlin.srcDir("../neton-application-contract/src/testFixtures/kotlin") }
tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest>().configureEach {
    environment("NETON_MODULE_DIR", projectDir.absolutePath)
}

dependencies {
    add("kspMacosArm64", "com.netonstream:neton-ksp")
    add("kspLinuxX64", "com.netonstream:neton-ksp")
    add("kspLinuxArm64", "com.netonstream:neton-ksp")
}

ksp { arg("neton.moduleId", "pulse") }

val kspHost = if (System.getProperty("os.name").startsWith("Mac", ignoreCase = true)) "macosArm64" else "linuxX64"
val kspHostTask = "kspKotlin" + kspHost.replaceFirstChar { it.uppercase() }

afterEvaluate {
    val kspOut = file("build/generated/ksp/$kspHost/${kspHost}Main/kotlin")
    kotlin.sourceSets.named("commonMain") { kotlin.srcDir(kspOut) }
    listOf("macosArm64Main", "linuxX64Main", "linuxArm64Main").forEach { name ->
        kotlin.sourceSets.findByName(name)?.let { ss ->
            val filtered = ss.kotlin.srcDirs.filter { !it.path.contains("generated/ksp") }
            if (filtered.size < ss.kotlin.srcDirs.size) ss.kotlin.setSrcDirs(filtered)
        }
    }
}
tasks.matching { it.name == "compileCommonMainKotlinMetadata" }.configureEach { dependsOn(kspHostTask) }
tasks.matching { it.name.matches(Regex("compileKotlin(MacosArm64|LinuxX64|LinuxArm64)")) }.configureEach { dependsOn(kspHostTask) }
tasks.matching { it.name.matches(Regex("kspKotlin(MacosArm64|LinuxX64|LinuxArm64)")) && it.name != kspHostTask }.configureEach { dependsOn(kspHostTask) }

extra["neton.migration.moduleId"] = "pulse"
extra["neton.migration.dialects"] = listOf("postgresql")
extra["neton.migration.sqlSourceDir"] = file("sql")
apply(from = "../neton/scripts/embed-migration-resources.gradle.kts")
