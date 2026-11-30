import java.io.File
import java.util.Properties
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.testing.Test

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.ksp)
}

// ————— Release signing —————
// The keystore and its passwords live OUTSIDE the working tree, so no
// `git add -A`, stash or worktree can ever pick them up:
//
//   ~/.config/instantjpdict/keystore.properties   (0600)
//     storeFile=…/keys/instantjpdict-release.p12
//     storeType=PKCS12
//     storePassword=…
//     keyAlias=instantjpdict
//     keyPassword=…
//
// `providers.fileContents` rather than a raw File read: creating or editing
// the file invalidates the configuration cache instead of silently reusing a
// configuration that fell back to the debug key. The env override exists for
// testing; real builds use the default path. See AGENTS.md.
val keystorePropertiesFile: File =
    System.getenv("IJPD_KEYSTORE_PROPERTIES")?.let { File(it) }
        ?: File(System.getProperty("user.home"), ".config/instantjpdict/keystore.properties")

val releaseKeystore: Properties? =
    providers.fileContents(objects.fileProperty().fileValue(keystorePropertiesFile))
        .asText.orNull
        ?.let { text -> Properties().apply { text.reader().use { load(it) } } }
        ?.also { props ->
            val missing = listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
                .filter { props.getProperty(it).isNullOrBlank() }
            check(missing.isEmpty()) {
                "${keystorePropertiesFile.path} is missing: ${missing.joinToString()}"
            }
            val store = File(props.getProperty("storeFile"))
            check(store.isFile) {
                "${keystorePropertiesFile.path} points at a missing storeFile: ${store.path}"
            }
        }

/** Built-in "debug" when the release keystore is not configured. */
val releaseSigningConfig: String = if (releaseKeystore != null) "release" else "debug"

if (releaseKeystore == null) {
    logger.warn(
        "release signing: ${keystorePropertiesFile.path} not found; " +
            "release/benchmark APKs will be debug-signed"
    )
}

// Configuration-time warnings vanish when the configuration cache is reused,
// so say it at execution time too: a debug-signed "release" must never ship.
// Values are captured into locals inside configureEach; referencing script
// properties from the action would make the configuration cache unserializable.
tasks.matching { it.name == "assembleRelease" }.configureEach {
    val debugSigned = releaseKeystore == null
    val keystorePathForLog = keystorePropertiesFile.path
    doLast {
        if (debugSigned) {
            println(
                "release signing: $keystorePathForLog not found; " +
                    "the APK just assembled is DEBUG-SIGNED"
            )
        }
    }
}

// ————— experiment/rune-overlay: temporary install identity —————
// This branch must never take the normal id or label, even if it is tagged or
// built with -Ptagged, so an experiment APK always lands beside the rc16
// release instead of updating it. Both builds use the maintainer's release key
// and a separate data directory; the accessibility service has to be enabled
// once for the new id. Remove this block when the experiment is merged.
val runeExperiment = true
val runeExperimentSuffix = ".rune"
val runeExperimentVersion = "-rune"
val runeExperimentLabel = "InstantJPDict Rune"

// ————— Build namespace and the static shortcut —————
// The rune experiment block above overrides both suffixes with `.rune`; the
// tag check below still runs for the normal branches.
// A test build must install ALONGSIDE a release install, not fight it for the
// same application id: different signatures and separate data mean the two
// cannot share one. Commits without an exact tag therefore build as a `.dev`
// application (plus a `-dev` version suffix and a "… Dev" label), and their
// static camera shortcut points at the dev id. A tagged commit — an RC or final
// — builds with the normal id. Debug builds get their own `.debug` id, so a
// native-triage APK can also sit beside the normal install.
//
// Git state is not a configuration-cache input, so a cached configuration could
// keep a decision the working tree no longer matches; [verifyBuildNamespace]
// re-reads the tag at execution time and fails instead of shipping the wrong id.
// -Pdev / -Ptagged make the decision explicit and skip that check, which is how
// a release build pins its id rather than trusting the checkout.
val headTag: String = runCatching {
    providers.exec {
        commandLine("git", "describe", "--tags", "--exact-match", "HEAD")
        isIgnoreExitValue = true
    }.standardOutput.asText.get().trim()
}.getOrDefault("")

val explicitDevNamespace = providers.gradleProperty("dev").isPresent
val explicitTaggedNamespace = providers.gradleProperty("tagged").isPresent
if (explicitDevNamespace && explicitTaggedNamespace) {
    error("pass at most one of -Pdev / -Ptagged")
}
val taggedBuild = when {
    explicitDevNamespace -> false
    explicitTaggedNamespace -> true
    else -> headTag.isNotEmpty()
}
logger.lifecycle(
    "build namespace: " +
        (if (runeExperiment) "rune experiment id ($runeExperimentSuffix)"
        else if (taggedBuild) "tagged (normal id)" else "untagged (dev id)") +
        (if (explicitDevNamespace || explicitTaggedNamespace) " [explicit]" else " [from git]")
)

/** Writes the static shortcuts XML with the variant's application id in place of
 *  the template's `${applicationId}` token. An `<intent>` element takes only a
 *  literal package (no string resource, and manifest placeholders never reach
 *  resource XML), so each variant gets its own file while the template stays the
 *  one source of truth. */
abstract class GenerateShortcutsXml : DefaultTask() {
    @get:Input
    abstract val applicationId: Property<String>

    @get:InputFile
    abstract val template: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val outDir = outputDir.get().asFile.resolve("xml").apply { mkdirs() }
        outDir.resolve("shortcuts.xml").writeText(
            template.get().asFile.readText(Charsets.UTF_8)
                .replace("\${applicationId}", applicationId.get()),
            Charsets.UTF_8,
        )
    }
}

/** Guards the namespace decision above against a stale configuration cache. */
abstract class VerifyBuildNamespace : DefaultTask() {
    @get:Input
    abstract val tagged: Property<Boolean>

    @get:Input
    abstract val explicit: Property<Boolean>

    @get:Internal
    abstract val workingDir: DirectoryProperty

    @TaskAction
    fun verify() {
        if (explicit.get()) return
        val git = ProcessBuilder("git", "describe", "--tags", "--exact-match", "HEAD")
            .directory(workingDir.get().asFile)
            .redirectErrorStream(true)
            .start()
        git.inputStream.readBytes()
        val actuallyTagged = git.waitFor() == 0
        check(actuallyTagged == tagged.get()) {
            "build namespace is stale: the configuration decided tagged=${tagged.get()} " +
                "but HEAD is ${if (actuallyTagged) "tagged" else "untagged"} now; re-run " +
                "with --no-configuration-cache, or pass -Pdev / -Ptagged"
        }
    }
}

val verifyBuildNamespace = tasks.register<VerifyBuildNamespace>("verifyBuildNamespace") {
    tagged.set(taggedBuild)
    explicit.set(explicitDevNamespace || explicitTaggedNamespace)
    workingDir.set(layout.projectDirectory)
}

android {
    namespace = "com.holopengin.instantjpdict"
    compileSdk = 35

    // On-device instrumentation tests run against the `benchmark` variant:
    // initWith(release), minify off, isDebuggable = false, release-signing.
    // A debuggable process badly inflates ART/JIT timing (the device decode
    // benchmark read 447us in `debug` vs 105us in `benchmark`), so this is the
    // only build type that produces meaningful device numbers. It also lets the
    // benchmark install over a release install without an uninstall.
    testBuildType = "benchmark"

    defaultConfig {
        applicationId = "com.holopengin.instantjpdict"
        minSdk = 30
        targetSdk = 35
        versionCode = 16
        versionName = "1.0.0-rc16"

        // The label follows the namespace decision above: two installs sitting
        // side by side must be told apart in the launcher, not just in Settings.
        manifestPlaceholders["appLabel"] = "InstantJPDict"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Pinned: AGP resolved 28.2.13676358 for the JNI build (#29 Track 1).
        // Keep in sync with nav_graph_core/build_nav_graph.sh fallback.
        ndkVersion = "28.2.13676358"
        ndk {
            abiFilters.add("arm64-v8a")
            // experiment/rune-overlay: local emulator runs need the host ABI.
            // Release builds pass nothing and ship arm64 only.
            providers.gradleProperty("emulatorAbi").orNull?.let { abiFilters.add(it) }
        }
    }

    signingConfigs {
        // Declared only when the real keystore is configured; otherwise the
        // build types below name the built-in debug config.
        releaseKeystore?.let { props ->
            create("release") {
                storeFile = File(props.getProperty("storeFile"))
                storeType = props.getProperty("storeType") ?: "PKCS12"
                storePassword = props.getProperty("storePassword")
                keyAlias = props.getProperty("keyAlias")
                keyPassword = props.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            // Debug installs never share the release id either: the debug key
            // differs from the release key, so without a suffix installing a
            // debug APK over the normal app needs an uninstall.
            applicationIdSuffix = if (runeExperiment) "$runeExperimentSuffix.debug" else ".debug"
            versionNameSuffix = if (runeExperiment) "$runeExperimentVersion-debug" else "-debug"
            manifestPlaceholders["appLabel"] =
                if (runeExperiment) "$runeExperimentLabel Debug" else "InstantJPDict Debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            when {
                runeExperiment -> {
                    applicationIdSuffix = runeExperimentSuffix
                    versionNameSuffix = runeExperimentVersion
                    manifestPlaceholders["appLabel"] = runeExperimentLabel
                }
                !taggedBuild -> {
                    applicationIdSuffix = ".dev"
                    versionNameSuffix = "-dev"
                    manifestPlaceholders["appLabel"] = "InstantJPDict Dev"
                }
            }
            // The maintainer's release key when ~/.config/instantjpdict is
            // configured, the debug key otherwise (with a warning). Installs
            // signed with the old debug key cannot update over this switch.
            signingConfig = signingConfigs.getByName(releaseSigningConfig)
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        create("benchmark") {
            initWith(getByName("release"))
            // Same key as release so a benchmark build installs over a release
            // install without an uninstall.
            signingConfig = signingConfigs.getByName(releaseSigningConfig)
            isMinifyEnabled = false
            isShrinkResources = false
            isDebuggable = false
            matchingFallbacks += listOf("release")
        }
    }
    packaging {
        jniLibs {
            // The Rust/OCR libraries are stripped by build_nav_graph.sh before
            // packaging; pass -PkeepNativeDebugSymbols to keep the symbols
            // Gradle can still see for local native-crash triage.
            if (providers.gradleProperty("keepNativeDebugSymbols").isPresent) {
                keepDebugSymbols += "*/arm64-v8a/*.so"
            }
        }
    }
    androidResources {
        // #84: the bundled overlay fonts (assets/fonts/*.ttf) must stay
        // uncompressed. Typeface.createFromAsset prefers the file-descriptor
        // path (memory-mapped) and only falls back to decompressing into a
        // buffer when the asset is compressed — a fallback that is not reliable
        // across API levels. Uncompressed costs ~6 MB in the APK against the
        // deflated alternative; the fonts are still static Regular instances so
        // the growth stays bounded (see docs/licenses.md).
        noCompress += "ttf"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    kotlinOptions {
        jvmTarget = "21"
    }
}

// The static shortcut names a literal package, so it is generated per variant
// rather than kept as a shared resource: an untagged (dev) build's shortcut must
// open the dev app, a tagged build's the normal one. See [GenerateShortcutsXml]
// and app/shortcuts.xml.template.
androidComponents {
    onVariants { variant ->
        val generateShortcuts = tasks.register<GenerateShortcutsXml>(
            "generate${variant.name.replaceFirstChar(Char::uppercaseChar)}Shortcuts"
        ) {
            applicationId.set(variant.applicationId)
            template.set(layout.projectDirectory.file("shortcuts.xml.template"))
            outputDir.set(layout.buildDirectory.dir("generated/shortcuts/${variant.name}"))
        }
        variant.sources.res?.addGeneratedSourceDirectory(
            generateShortcuts, GenerateShortcutsXml::outputDir
        )
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)
    implementation(libs.gson)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.recyclerview)
    implementation("net.java.dev.jna:jna:5.14.0@aar")
    // Pipeline-sharing/04: the JVM nav-graph mirror (NavGraphCoreTest) calls the
    // real Rust core through the UniFFI/JNA bindings on the host. The @aar above
    // carries no linux-x86-64 dispatch native, so unit tests need the plain JAR
    // (same version — identical classes, only the test classpath gains the
    // `com/sun/jna/linux-x86-64/libjnidispatch.so` resource JNA extracts).
    testImplementation("net.java.dev.jna:jna:5.14.0")
    // #57: the androidx ExifInterface, not the platform one — the platform class cannot read
    // HEIF/WebP, which is what a photo shared from a modern phone camera often is.
    implementation("androidx.exifinterface:exifinterface:1.4.2")
    // #78: the camera viewfinder's stack (ProtoCameraActivity). camera-view carries
    // the PreviewView the activity draws the reticle over, and pulls
    // camera-core/-camera2/-lifecycle in transitively — all four are named explicitly
    // so the camera stack the app ships is legible at a glance.
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}

// Guard: the vendored libncnn.a must contain the fused-GELU code required by
// rec_dyn.param's 13x `9=7` conv layers (#41). A lib without it links fine
// but silently mis-infers rec (dense garbage, blank collapse — caught
// 2026-09 after a fresh-tree rebuild silently dropped the patch). Rebuild it with
// tools/build_ncnn.sh (marker + artifact gates enforced there too).
tasks.register<Exec>("verifyNcnnBlob") {
    workingDir = file("src/main/cpp/ncnn/lib/arm64-v8a")
    commandLine(
        "bash", "-c",
        "grep -q activation_ss libncnn.a || " +
            "(echo 'ERROR: libncnn.a lacks fused GELU (activation_ss); rebuild with tools/build_ncnn.sh' >&2; exit 1)"
    )
}

// Fail fast on a bad blob before any native build, and fail fast on a stale
// configuration-cache namespace decision (see VerifyBuildNamespace above).
tasks.named("preBuild") {
    dependsOn("verifyNcnnBlob")
    dependsOn(verifyBuildNamespace)
}

// Build nav_graph_core Rust library for Android.
//
// F1/#86: this task used to swallow its own failure (`isIgnoreExitValue = true`),
// so a machine without the toolchain silently packaged whatever `.so` was
// committed — which is how the 4 KB-aligned library below survived all the way
// into an APK. A failure here now fails the build: a stale artifact is never
// quietly packaged. The build itself fails fast with a message naming the pinned
// NDK when the toolchain is missing.
tasks.register<Exec>("buildNavGraphCore") {
    workingDir = file("${project.rootDir}/nav_graph_core")
    commandLine("bash", "./build_nav_graph.sh")
}

// ————— #106: keep the generated shim's string sanitiser —————
//
// `app/src/main/java/uniffi/nav_graph_core/nav_graph_core.kt` is generated, and
// `buildNavGraphCore` regenerates it as part of the build. The #106 patch inside it
// (an unpaired surrogate in app text used to throw `MalformedInputException` out of
// every Rust call taking a string) is therefore re-applied here, after the generator
// and before any Kotlin is compiled, rather than by hand — observed on this repo:
// patched file, unit tests green, `assembleRelease`, patch gone.
//
// The script is idempotent and fails loudly if the generated shape changes.
val patchShimStringSanitise by tasks.registering {
    group = "build"
    description = "Re-applies the #106 lone-surrogate sanitiser to the generated shim bindings"
    mustRunAfter("buildNavGraphCore")
    val script = rootProject.file("tools/patch_uniffi_string_sanitise.py")
    inputs.file(script)
    // The file it patches is generated output; never cache a run.
    outputs.upToDateWhen { false }
    doLast {
        var ran = false
        for (interpreter in listOf("python3", "python3.11", "python")) {
            try {
                val process = ProcessBuilder(interpreter, script.absolutePath)
                    .redirectErrorStream(true)
                    .start()
                val output = process.inputStream.bufferedReader().readText().trim()
                val exit = process.waitFor()
                logger.lifecycle("patchShimStringSanitise: $output")
                if (exit != 0) error("patch_uniffi_string_sanitise.py failed (exit $exit)")
                ran = true
                break
            } catch (_: java.io.IOException) {
                // Not this interpreter; try the next.
            }
        }
        if (!ran) error("no python interpreter found for tools/patch_uniffi_string_sanitise.py")
    }
}

tasks.matching { it.name.startsWith("compile") && it.name.endsWith("Kotlin") }.configureEach {
    dependsOn(patchShimStringSanitise)
}

// Host build of the same crate for the JVM nav-graph mirror (NavGraphCoreTest,
// pipeline-sharing/04): unit tests run on x86-64 and cannot load the arm64
// `.so` from jniLibs, so they load this host artifact instead (see the `Test`
// wiring below). Inputs/outputs are declared so the 2-minute Rust link is
// up-to-date-checked rather than rebuilt on every test run.
tasks.register<Exec>("buildNavGraphCoreHost") {
    group = "build"
    description = "Build nav_graph_core for the host so JVM unit tests can call the real Rust core"
    workingDir = file("${project.rootDir}/nav_graph_core")
    commandLine("cargo", "build")
    inputs.files(
        file("${project.rootDir}/nav_graph_core/Cargo.toml"),
        file("${project.rootDir}/nav_graph_core/Cargo.lock"),
    )
    inputs.dir(file("${project.rootDir}/nav_graph_core/src"))
    outputs.file(file("${project.rootDir}/nav_graph_core/target/debug/libnav_graph_core.so"))
}

// JVM nav-graph mirror wiring: build the host `.so` first, then point JNA at
// it. `jna.library.path` is where JNA's `Native.load("nav_graph_core")` looks
// before `java.library.path`; the app itself is unaffected (it loads the arm64
// `.so` from the APK on-device).
tasks.withType<Test>().configureEach {
    dependsOn("buildNavGraphCoreHost")
    systemProperty(
        "jna.library.path",
        file("${project.rootDir}/nav_graph_core/target/debug").absolutePath,
    )
}

// ————— F1 (#86): 16 KB page-size guard over the bundled jniLibs —————
//
// The shipped libnav_graph_core.so was built by NDK r27 with 4 KB-aligned LOAD
// segments, so it would fail to load on a 16 KB-page device while every other
// `.so` in the APK is 0x4000 or higher. build_nav_graph.sh asserts the alignment
// of what it just built; this checks the file that is actually about to be
// packaged, so a hand-replaced or stale `.so` cannot slip through either.
//
// llvm-readelf is the pinned NDK's, resolved the same way the shell script
// resolves its NDK (env vars, then local.properties' sdk.dir, then the usual
// roots). A machine without it gets a warning and no check rather than a failed
// build it cannot diagnose.
fun ndkReadelf(): File? {
    val pinnedNdk = "28.2.13676358"
    val toolRel = "toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf"
    val localSdkDir = rootProject.file("local.properties")
        .takeIf { it.isFile }
        ?.readLines()
        ?.firstOrNull { it.trimStart().startsWith("sdk.dir") }
        ?.substringAfter('=')
        ?.trim()
    val ndkRoots = buildList {
        System.getenv("ANDROID_NDK_HOME")?.let { add(File(it, toolRel)) }
        listOfNotNull(System.getenv("ANDROID_HOME"), System.getenv("ANDROID_SDK_ROOT"), localSdkDir)
            .forEach { add(File(it, "ndk/$pinnedNdk/$toolRel")) }
    }
    return ndkRoots.firstOrNull { it.isFile }
}

val verifyJniLibAlignment = tasks.register("verifyJniLibAlignment") {
    group = "verification"
    description = "Fail if a bundled .so has a LOAD segment below the 16 KB page size (#86/F1)"
    val jniLibs = layout.projectDirectory.dir("src/main/jniLibs").asFile
    val readelf = ndkReadelf()
    val soFiles = if (jniLibs.isDirectory) fileTree(jniLibs) { include("**/*.so") }.files.sorted() else emptyList()
    inputs.files(soFiles)
    doLast {
        if (readelf == null) {
            logger.warn(
                "verifyJniLibAlignment: no llvm-readelf found under the pinned NDK; " +
                    "skipping the 16 KB alignment check"
            )
            return@doLast
        }
        val offenders = mutableListOf<String>()
        soFiles.forEach { so ->
            val process = ProcessBuilder(readelf.absolutePath, "-lW", so.absolutePath)
                .redirectErrorStream(true)
                .start()
            val out = process.inputStream.bufferedReader().use { it.readText() }
            val exit = process.waitFor()
            val loadLines = out.lineSequence().map { it.trim() }.filter { it.startsWith("LOAD") }.toList()
            val aligns = loadLines.mapNotNull { line ->
                line.split(Regex("\\s+")).lastOrNull()?.removePrefix("0x")?.toLongOrNull(16)
            }
            if (exit != 0 || loadLines.isEmpty() || aligns.size != loadLines.size) {
                offenders.add(
                    "${so.relativeTo(jniLibs)}: llvm-readelf could not read the program headers " +
                        "(exit $exit): ${out.trim().lineSequence().lastOrNull()}"
                )
            } else if (aligns.any { it < 0x4000 }) {
                offenders.add(
                    "${so.relativeTo(jniLibs)}: LOAD segment alignment " +
                        aligns.joinToString { "0x" + it.toString(16) } + " (16 KB/0x4000 required)"
                )
            }
        }
        if (offenders.isNotEmpty()) {
            throw GradleException(
                "A bundled native library is not 16 KB-page aligned; it will not load on an\n" +
                    "Android 15/16 device with 16 KB pages:\n" +
                    offenders.joinToString("\n") { "  $it" } +
                    "\n\nRebuild the library with the pinned NDK (nav_graph_core/build_nav_graph.sh\n" +
                    "handles the Rust one) and its linker page size left at >= 0x4000. See #86/F1."
            )
        }
        logger.lifecycle("verifyJniLibAlignment: ${soFiles.size} .so(s) at 16 KB alignment")
    }
}

// Ensure Rust library is built before merging JNI libs, and check the alignment
// of what is about to be packaged (after the Rust build, so a fresh rebuild is
// what gets judged).
tasks.whenTaskAdded {
    if (name.contains("mergeDebugJniLibFolders") || name.contains("mergeReleaseJniLibFolders") || name.contains("mergeBenchmarkJniLibFolders")) {
        dependsOn("buildNavGraphCore")
        dependsOn(verifyJniLibAlignment)
        mustRunAfter("buildNavGraphCore")
    }
}
verifyJniLibAlignment.configure { mustRunAfter("buildNavGraphCore") }

// ————— #70: bundled licence / attribution index —————
//
// See docs/licenses.md. Two tasks:
//
//   generateLicenseIndex — rewrites src/main/assets/licenses/INDEX.txt from the
//     hand-maintained components (licenses/components.tsv), the resolved runtime
//     classpath (every module mapped through licenses/maven.tsv) and the Rust
//     crate closure compiled into libnav_graph_core.so (licenses/rust.tsv). It
//     also refreshes the AGPL-3.0 copy in the assets so what the APK ships
//     cannot drift from the repository's LICENSE.
//
//   verifyLicenseIndex — same computation, no writing; wired into preBuild. A
//     dependency added (or removed) without regenerating the index fails the
//     build here instead of shipping with no notice.
//
// No licence text is assembled by this script. Every entry points at a file
// under src/main/assets/licenses/, and both the generator and the verifier
// refuse an index that references a file which is not there.
//
// The index is computed while the build is configured rather than inside the
// task actions: a Gradle script function cannot be referenced from a task action
// without capturing the script object, which the configuration cache rejects.
// The actions therefore close over plain Strings and Files only.
val licenseDir = layout.projectDirectory.dir("licenses")
val licenseComponentsTsv = licenseDir.file("components.tsv").asFile
val licenseMavenTsv = licenseDir.file("maven.tsv").asFile
val licenseRustTsv = licenseDir.file("rust.tsv").asFile
val licenseAssetsRoot = layout.projectDirectory.dir("src/main/assets").asFile
val licenseIndexFile = File(licenseAssetsRoot, "licenses/INDEX.txt")
val licenseAgplRel = "licenses/texts/agpl-3.0.txt"
val licenseAgplCopy = File(licenseAssetsRoot, licenseAgplRel)
val licenseRepoLicense = File(rootDir, "LICENSE")

/** Rows of a TAB-separated manifest: comments (`#`) and blanks dropped. */
fun licenseTsvRows(file: File): List<List<String>> =
    if (!file.isFile) emptyList() else file.readLines()
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .map { it.split('\t') }

/** Fails the build if a referenced licence/notice file is missing or empty.
 *
 *  [regenerated] holds asset paths this build writes itself (the AGPL-3.0 copy);
 *  they are checked by content instead, so the first run can create them. */
fun licenseRequireFiles(rows: List<List<String>>, where: String, regenerated: Set<String> = emptySet()) {
    if (rows.isEmpty()) throw GradleException("$where: no entries")
    rows.forEachIndexed { i, cols ->
        if (cols.size < 6) {
            throw GradleException(
                "$where line ${i + 1}: expected 6 TAB-separated columns, got ${cols.size}: " +
                    cols.joinToString(" | ")
            )
        }
        val name = cols[0].trim()
        if (name.isEmpty() || cols[1].trim().isEmpty()) {
            throw GradleException("$where line ${i + 1}: empty name or licence label")
        }
        fun check(rel: String, what: String) {
            if (rel in regenerated) return
            val f = File(licenseAssetsRoot, rel)
            if (!f.isFile) throw GradleException("$where line ${i + 1}: '$name' references missing $what '$rel'")
            if (f.length() == 0L) throw GradleException("$where line ${i + 1}: '$name' references empty $what '$rel'")
        }
        val texts = cols[3].split(',').map { it.trim() }.filter { it.isNotEmpty() && it != "-" }
        if (texts.isEmpty() && cols[4].trim() == "-") {
            // A bundled asset with no licence of its own (public-domain data) is
            // allowed, but it must still be noticed: the notice is where that is said.
            throw GradleException("$where line ${i + 1}: '$name' has neither a licence text nor a notice")
        }
        texts.forEach { check(it, "licence text") }
        if (cols[4].trim() != "-") check(cols[4].trim(), "notice")
    }
}

/** Dependency rows, or a build failure naming every module with no notice. */
fun licenseDependencyRows(modules: List<String>, maven: List<List<String>>): List<List<String>> {
    val rows = maven.filter { it.size >= 5 }
    val exact = rows.filterNot { it[0].trim().endsWith("*") }.associateBy { it[0].trim() }
    // A row whose module id ends in '*' is a prefix rule: it covers every resolved
    // module whose "group:artifact" starts with that prefix (longest wins), e.g.
    // `androidx.*` for the whole AndroidX family.
    val prefixes = rows.filter { it[0].trim().endsWith("*") }
        .map { it[0].trim().removeSuffix("*") to it }
        .sortedByDescending { it.first.length }

    fun rowFor(module: String): List<String>? {
        val ga = module.substringBeforeLast(':')
        return exact[ga] ?: prefixes.firstOrNull { ga.startsWith(it.first) }?.second
    }
    val missing = modules.filter { rowFor(it) == null }
    if (missing.isNotEmpty()) {
        throw GradleException(
            "No licence notice for ${missing.size} dependency/dependencies on the runtime classpath:\n" +
                missing.joinToString("\n") { "  $it" } +
                "\n\nAdd each one to app/licenses/maven.tsv (group:artifact or group:*, licence label,\n" +
                "licence text file(s) under src/main/assets/licenses/, notice file or '-', and where the\n" +
                "licence was verified from), then run ./gradlew :app:generateLicenseIndex.\n" +
                "See docs/licenses.md."
        )
    }
    return modules.map { module ->
        val cols = rowFor(module)!!
        listOf(
            module.substringBeforeLast(':'),
            cols[1].trim(),
            module.substringAfterLast(':'),
            cols[2].trim(),
            cols[3].trim(),
            cols[4].trim(),
        )
    }
}

/** The whole index, or a build failure. Shared by both tasks. */
fun licenseBuildIndex(): String {
    val components = licenseTsvRows(licenseComponentsTsv)
    val rust = licenseTsvRows(licenseRustTsv)
    val maven = licenseTsvRows(licenseMavenTsv)
    licenseRequireFiles(components, "app/licenses/components.tsv", setOf(licenseAgplRel))
    licenseRequireFiles(rust, "app/licenses/rust.tsv")
    val modules = licenseRuntimeModules.get()
    val deps = licenseDependencyRows(modules, maven)
    licenseRequireFiles(deps, "app/licenses/maven.tsv")

    val sb = StringBuilder()
    sb.append(
        """
        # InstantJPDict bundled-licence index — GENERATED, do not edit by hand.
        #
        # Everything the APK bundles that carries a licence: the app itself, its
        # Gradle runtime dependencies, the vendored native libraries, the OCR and
        # kana models, and the dictionary data derived from upstream corpora.
        #
        # Regenerate with:  ./gradlew :app:generateLicenseIndex
        # Coverage is enforced: :app:verifyLicenseIndex (a preBuild dependency)
        # fails when a dependency is added without an entry in app/licenses/maven.tsv.
        # Rust crates: tools/gen_rust_license_bundle.py.  Docs: docs/licenses.md.
        #
        # TAB-separated columns:
        #   name | licence label | version | licence text file(s) | notice file | provenance
        # Licence text and notice paths are relative to app/src/main/assets/.
        # '#' at the start of a line is a comment; blank lines are ignored.
        #
        """.trimIndent()
    )
    fun section(title: String, rows: List<List<String>>) {
        sb.append("\n# ---- ").append(title).append(' ')
            .append("-".repeat(maxOf(3, 74 - title.length))).append('\n')
        rows.forEach { sb.append(it.joinToString("\t")).append('\n') }
    }
    section("the app and its bundled components (app/licenses/components.tsv)", components)
    section("Gradle runtime dependencies — ${modules.size} modules (resolved classpath)", deps)
    section("Rust crates compiled into lib/arm64-v8a/libnav_graph_core.so", rust)
    return sb.toString()
}

/** The app's resolved runtime classpath, as sorted "group:artifact:version".
 *
 *  AGP creates `debugRuntimeClasspath` in its own afterEvaluate, so this is filled
 *  in from this script's afterEvaluate (which runs after the plugin's). An
 *  unresolvable value would be worse than no guard: a dependency with no notice
 *  must fail the build, not quietly produce an empty list. */
val licenseRuntimeModules = objects.listProperty(String::class.java)

afterEvaluate {
    licenseRuntimeModules.set(
        configurations.getByName("debugRuntimeClasspath").incoming.resolutionResult.allComponents
            .mapNotNull { it.id as? org.gradle.api.artifacts.component.ModuleComponentIdentifier }
            .map { "${it.group}:${it.module}:${it.version}" }
            .distinct()
            .sorted()
    )

    // Computed here, so the task actions below capture only values.
    val wanted = licenseBuildIndex()
    val wantedModules = licenseRuntimeModules.get()
    val wantedAgpl = licenseRepoLicense.readText().trimEnd() + "\n"
    val index = licenseIndexFile
    val agpl = licenseAgplCopy
    val componentsTsv = licenseComponentsTsv
    val mavenTsv = licenseMavenTsv
    val rustTsv = licenseRustTsv
    val repoLicense = licenseRepoLicense

    tasks.register("generateLicenseIndex") {
        group = "licence"
        description = "Regenerate app/src/main/assets/licenses/INDEX.txt (#70)"
        inputs.files(componentsTsv, mavenTsv, rustTsv, repoLicense)
        inputs.property("runtimeModules", wantedModules)
        outputs.files(index, agpl)
        doLast {
            index.writeText(wanted)
            agpl.writeText(wantedAgpl)
            logger.lifecycle(
                "generateLicenseIndex: ${wantedModules.size} dependencies, " +
                    "${index.length()} bytes -> $index"
            )
        }
    }

    tasks.register("verifyLicenseIndex") {
        group = "licence"
        description = "Fail if the committed licence index no longer matches the build (#70)"
        inputs.files(componentsTsv, mavenTsv, rustTsv, repoLicense)
        inputs.property("runtimeModules", wantedModules)
        doLast {
            val have = if (index.isFile) index.readText() else ""
            if (wanted != have) {
                throw GradleException(
                    "The bundled licence index is stale: app/src/main/assets/licenses/INDEX.txt does\n" +
                        "not match this build's resolved dependencies and manifests. Run\n" +
                        "  ./gradlew :app:generateLicenseIndex\n" +
                        "and commit the result. (A dependency was added or removed, or an entry in\n" +
                        "app/licenses/{components,maven,rust}.tsv changed.) See docs/licenses.md."
                )
            }
            if (!agpl.isFile || agpl.readText().trim() != repoLicense.readText().trim()) {
                throw GradleException(
                    "app/src/main/assets/licenses/texts/agpl-3.0.txt no longer matches the repository\n" +
                        "LICENSE. Run ./gradlew :app:generateLicenseIndex and commit the result."
                )
            }
        }
    }

    tasks.named("preBuild") {
        dependsOn("verifyLicenseIndex")
    }
}
