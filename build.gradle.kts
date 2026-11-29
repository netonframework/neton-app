import java.nio.file.Files

plugins {
    kotlin("multiplatform") version "2.4.21"
    kotlin("plugin.serialization") version "2.4.21"
    id("com.google.devtools.ksp") version "2.3.14"
}

// Kotlin 版本下限 2.4.20：低于它（包括 2.4.20 的 Beta / RC）直接拒绝编译。
// Neton 各仓走同一条 Kotlin 线 —— 混用时 K/N klib 与 KSP 产物会以很难看懂的方式失败。
run {
    val required = KotlinVersion(2, 4, 20)
    val actual = org.jetbrains.kotlin.gradle.plugin.getKotlinPluginVersion(logger)
    val parts = actual.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 } + listOf(0, 0, 0)
    val parsed = KotlinVersion(parts[0], parts[1], parts[2])
    require(parsed > required || (parsed == required && '-' !in actual)) {
        "Kotlin $actual is below the required minimum $required. Upgrade the Kotlin Gradle plugin."
    }
}

repositories {
    mavenCentral()
    providers.gradleProperty("neton.repository").orNull?.let { path ->
        require(file(path).isDirectory) { "Missing candidate repository: $path" }
        exclusiveContent {
            forRepository { maven { url = uri(path) } }
            filter { includeModuleByRegex("com[.]netonstream", "neton(-.*)?") }
        }
    }
}

val netonVersion = providers.gradleProperty("netonVersion").get()
val frameworkSource = providers.gradleProperty("neton.frameworkSource").orNull?.let(::file)
val contractTools = providers.gradleProperty("neton.contractTools").orNull?.let(::file) ?: frameworkSource
val exportContract = providers.gradleProperty("neton.openApi").orNull == "true"
if (exportContract) {
    requireNotNull(contractTools) { "OpenAPI requires the matching Neton contract build tools" }
    require(frameworkSource == null || !providers.gradleProperty("neton.repository").isPresent) {
        "Choose either the Neton source candidate or the staged artifact repository"
    }
}

kotlin {
    listOf(macosArm64(), macosX64(), linuxX64(), linuxArm64(), mingwX64()).forEach { target ->
        target.binaries.executable { entryPoint = if (exportContract) "appcontract.main" else "main" }
        target.compilerOptions.freeCompilerArgs.add("-Xklib-relative-path-base=${projectDir.invariantSeparatorsPath}")
    }

    sourceSets {
        commonMain.dependencies {
            // One versioned line: core + logging + http + routing, plus version constraints
            // for framework modules. Independent AI/compatibility adapters require
            // their own explicit compatible versions; they are not framework BOM entries.
            implementation("com.netonstream:neton:$netonVersion")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
        }
        if (exportContract) commonMain.get().kotlin.srcDir("src/openapiMain/kotlin")
    }
}

// KSP generates routes for @Controller classes. Generation runs once, on the host's own
// target, and the output is shared with every target because it is identical for all of them.
val hostTarget = with(System.getProperty("os.name").lowercase() to System.getProperty("os.arch").lowercase()) {
    when {
        first.contains("mac") && (second.contains("aarch64") || second.contains("arm")) -> "macosArm64"
        first.contains("mac") -> "macosX64"
        first.contains("linux") && (second.contains("aarch64") || second.contains("arm")) -> "linuxArm64"
        first.contains("linux") -> "linuxX64"
        first.contains("windows") -> "mingwX64"
        else -> error("Unsupported host: $first/$second")
    }
}
val hostTargetCapital = hostTarget.replaceFirstChar { it.uppercase() }

if (exportContract) ksp { arg("neton.contractMetadata", "true") }

dependencies {
    add("ksp$hostTargetCapital", "com.netonstream:neton-ksp:$netonVersion")
}

kotlin.sourceSets.named("commonMain") {
    kotlin.srcDir("build/generated/ksp/$hostTarget/${hostTarget}Main/kotlin")
}
afterEvaluate {
    kotlin.sourceSets.findByName("${hostTarget}Main")?.let { ss ->
        val filtered = ss.kotlin.srcDirs.filter { !it.invariantSeparatorsPath.contains("generated/ksp") }
        if (filtered.size < ss.kotlin.srcDirs.size) ss.kotlin.setSrcDirs(filtered)
    }
}
tasks.matching { it.name.matches(Regex("compileKotlin(MacosArm64|MacosX64|LinuxX64|LinuxArm64|MingwX64)")) }.configureEach {
    dependsOn("kspKotlin$hostTargetCapital")
}
// The generated sources are added to commonMain, so the metadata compilation reads them too
// and `./gradlew build` fails on an unresolved GeneratedInitializer without this.
tasks.matching { it.name == "compileCommonMainKotlinMetadata" }.configureEach {
    dependsOn("kspKotlin$hostTargetCapital")
}

// `./gradlew run` builds and starts the executable for whatever machine you are on.
tasks.register("run") {
    group = "application"
    description = "Build and run neton-app for the current host."
    dependsOn("runDebugExecutable$hostTargetCapital")
}

if (exportContract) {
    val framework = requireNotNull(contractTools)
    val link = tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinNativeLink>("linkReleaseExecutable$hostTargetCapital")
    extra["contractLinkTask"] = link.name
    extra["contractLinkConfiguration"] = "${hostTarget}CompileKlibraries"
    extra["contractLinkTarget"] = hostTarget
    apply(from = framework.resolve("gradle/contract-link-inventory.gradle"))

    val openapi = layout.buildDirectory.file("openapi/openapi.json")
    val bundle = layout.buildDirectory.file("openapi/contract.zip")
    val checksum = layout.buildDirectory.file("openapi/contract.sha256")
    val inventory = layout.buildDirectory.file("openapi/link-inventory.json")
    val python = providers.environmentVariable("NETON_OPENAPI_PYTHON")
        .orElse(if (hostTarget == "mingwX64") "python" else "python3")
    val profileEnvironment = providers.gradleProperty("neton.openapiEnvironment").orElse("production")
    val export = tasks.register<Exec>("exportOpenApi") {
        dependsOn(link)
        inputs.file(link.flatMap { it.outputFile })
        inputs.files(fileTree("config") { include("*.conf") })
        inputs.property("profileEnvironment", profileEnvironment)
        outputs.file(openapi)
        // Configuration can also be supplied by the process environment.
        outputs.upToDateWhen { false }
        doFirst {
            val destination = openapi.get().asFile
            destination.parentFile.mkdirs()
            commandLine(link.get().outputFile.get(), "export-openapi", destination, "--env=${profileEnvironment.get()}")
        }
    }
    val assembleContract = tasks.register<Exec>("assembleOpenApiRelease") {
        dependsOn(export, "writeContractLinkInventory")
        val binder = framework.resolve("tools/ci/openapi_bundle.py")
        inputs.files(binder, openapi, inventory)
        outputs.files(bundle, checksum)
        doFirst {
            commandLine(python.get(), "-B", binder, bundle.get().asFile,
                "--document", openapi.get().asFile, "--inventory", inventory.get().asFile,
                "--checksum-file", checksum.get().asFile)
        }
    }
    val verifyContract = tasks.register<Exec>("verifyOpenApiRelease") {
        dependsOn(assembleContract)
        doFirst {
            val evidence = Files.createTempDirectory("neton-openapi-wire-").resolve("evidence")
            commandLine(python.get(), "-B", file("scripts/openapi_wire.py"),
                "--framework", framework, "--binary", link.get().outputFile.get(),
                "--release", inventory.get().asFile.parentFile, "--output", evidence,
                "--environment", profileEnvironment.get())
        }
    }
    tasks.register<Zip>("stageOpenApiRelease") {
        dependsOn(verifyContract)
        group = "distribution"
        description = "Stage the verified native release executable and its OpenAPI bundle without publishing."
        from(link.flatMap { it.outputFile }) {
            filePermissions { unix("rwxr-xr-x") }
        }
        from(bundle, checksum, inventory)
        archiveClassifier.set("openapi-$hostTarget")
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
    }
}
