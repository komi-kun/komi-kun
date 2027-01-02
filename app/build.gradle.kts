import mihon.buildlogic.Config
import mihon.buildlogic.getBuildTime
import mihon.buildlogic.getCommitCount
import mihon.buildlogic.getGitSha
import mihon.buildlogic.tasks.ReplaceShortcutsPlaceholderTask
import org.gradle.api.tasks.Exec
import java.io.FileInputStream
import java.util.Properties
import kotlin.io.encoding.Base64

plugins {
    id("mihon.android.application")
    id("mihon.android.application.compose")
    kotlin("plugin.parcelize")
    kotlin("plugin.serialization")
    alias(libs.plugins.aboutLibraries)
    alias(libs.plugins.apollo)
    alias(libs.plugins.metro)
    alias(libs.plugins.androidx.baselineProfile)
    id("com.github.ben-manes.versions")
}

if (Config.includeTelemetry) {
    pluginManager.apply {
        apply(libs.plugins.google.services.get().pluginId)
        apply(libs.plugins.firebase.crashlytics.get().pluginId)
    }
}

val keystorePropertiesFile = layout.settingsDirectory.file("keystore.properties").asFile

android {
    namespace = "eu.kanade.tachiyomi"

    defaultConfig {
        applicationId = "app.komikun"

        versionCode = 83
        versionName = "1.14.1"

        buildConfigField("String", "COMMIT_COUNT", "\"${getCommitCount()}\"")
        buildConfigField("String", "COMMIT_SHA", "\"${getGitSha()}\"")
        buildConfigField("String", "BUILD_TIME", "\"${getBuildTime(useLastCommitTime = false)}\"")
        buildConfigField("boolean", "TELEMETRY_INCLUDED", "${Config.includeTelemetry}")
        buildConfigField("boolean", "UPDATER_ENABLED", "${Config.enableUpdater}")

        // KUN -->
        // `splits.abi.include` (below) only decides which split APKs exist: the universal APK still
        // packages every ABI a dependency ships, so the third-party AARs alone put a 32-bit `x86`
        // native set back into it. Filtering here is what makes the universal APK carry exactly the
        // three supported ABIs, the same set the dictionary engine and Paddle OCR build for.
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
        // KUN <--

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    if (System.getenv("MIHON_GITHUB_RELEASE").toBoolean()) {
        // KUN -->
        val tempStoreFile = file(System.getenv("RUNNER_TEMP")).resolve("komikun.keystore")
        // KUN <--

        val storeFileBytes = System.getenv("storeFileBase64").let(Base64::decode)
        tempStoreFile.outputStream().use { it.write(storeFileBytes) }

        signingConfigs {
            named("debug") {
                storeFile = tempStoreFile
                storePassword = System.getenv("storePassword")
                keyAlias = System.getenv("keyAlias")
                keyPassword = System.getenv("keyPassword")
            }
        }
    } else if (keystorePropertiesFile.exists()) {
        val keystoreProperties = FileInputStream(keystorePropertiesFile).use { Properties().apply { load(it) } }

        signingConfigs {
            named("debug") {
                storeFile = file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        val debug = getByName("debug") {
            applicationIdSuffix = ".dev"
            versionNameSuffix = "-${getCommitCount()}"
            isPseudoLocalesEnabled = true

            // KUN -->
            // Debug builds are installed locally; never check for or download app updates.
            buildConfigField("boolean", "UPDATER_ENABLED", "false")
            // KUN <--
        }
        val release = getByName("release") {
            isMinifyEnabled = Config.enableCodeShrink
            isShrinkResources = Config.enableCodeShrink

            signingConfig = debug.signingConfig

            isProfileable = true

            proguardFiles("proguard-android-optimize.txt", "proguard-rules.pro")

            buildConfigField("String", "BUILD_TIME", "\"${getBuildTime(useLastCommitTime = true)}\"")
        }

        val commonMatchingFallbacks = listOf(release.name)

        create("releaseTest") {
            initWith(release)

            applicationIdSuffix = ".rt"
            isMinifyEnabled = false
            isShrinkResources = false

            matchingFallbacks.addAll(commonMatchingFallbacks)
        }
        create("foss") {
            initWith(release)

            applicationIdSuffix = ".foss"

            matchingFallbacks.addAll(commonMatchingFallbacks)
        }
        create("nightly") {
            initWith(release)

            applicationIdSuffix = ".beta"

            versionNameSuffix = debug.versionNameSuffix

            matchingFallbacks.addAll(commonMatchingFallbacks)

            buildConfigField("String", "BUILD_TIME", "\"${getBuildTime(useLastCommitTime = false)}\"")
        }
        create("benchmark") {
            initWith(release)

            versionNameSuffix = "${debug.versionNameSuffix}-benchmark"
            applicationIdSuffix = ".benchmark"

            matchingFallbacks.addAll(commonMatchingFallbacks)
        }

        if (Config.includeTelemetry) {
            configureEach {
                configure<com.google.firebase.crashlytics.buildtools.gradle.CrashlyticsExtension> {
                    mappingFileUploadEnabled = Config.uploadCrashlyticsMapping
                }
            }
        }
    }

    sourceSets {
        getByName("nightly").res.directories.add("src/beta/res")
        getByName("benchmark").res.directories.add("src/debug/res")
    }

    splits {
        abi {
            isEnable = true
            isUniversalApk = true
            reset()
            // KUN -->
            // One ABI set for all native artifacts (contract §1.5): the vendored dictionary
            // engine and Paddle OCR both build for `arm64-v8a`/`armeabi-v7a`/`x86_64`.
            // 32-bit `x86` (i686) is obsolete and dropped.
            include("armeabi-v7a", "arm64-v8a", "x86_64")
            // KUN <--
        }
    }

    packaging {
        jniLibs {
            keepDebugSymbols += listOf(
                "libandroidx.graphics.path",
                "libarchive-jni",
                "libconscrypt_jni",
                "libimagedecoder",
                "libquickjs",
            )
                .map { "**/$it.so" }
        }
        resources {
            excludes += setOf(
                "kotlin-tooling-metadata.json",
                "LICENSE.txt",
                "META-INF/**/*.properties",
                "META-INF/**/LICENSE.txt",
                "META-INF/*.properties",
                "META-INF/*.version",
                "META-INF/INDEX.LIST",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/NOTICE",
                "META-INF/README.md",
            )
        }
    }

    dependenciesInfo {
        includeInApk = Config.includeDependencyInfo
        includeInBundle = Config.includeDependencyInfo
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
        aidl = true
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

// KUN -->
// Native debug symbols for the dictionary/OCR libraries are **variant-conditional**: a debuggable
// build keeps them (they are how a native crash in `libhoshidicts_jni`/Paddle is symbolicated while
// debugging), while the non-debuggable build types (release, releaseTest, foss, nightly, benchmark)
// ship them stripped.
//
// Measured on `libhoshidicts_jni.so`: 14.2 MB unstripped vs 1.73 MB stripped; `libomp` 1.23 MB vs
// 0.97 MB — about 12.5 MB per ABI that used to reach every release user for no runtime benefit.
// The upstream entries in `packaging.jniLibs.keepDebugSymbols` above are left exactly as upstream
// has them; only these four are added, and only for a debuggable build type.
//
// The thing this costs is **not** only a debugging convenience: the build that reports crashes is the
// nightly, and it is not debuggable. With `-Pdist=ci` it enables telemetry (Crashlytics), unless the
// `GOOGLE_SERVICES_JSON` secret is missing, which turns it off — and telemetry is exactly what the
// stripped symbols would have helped. Nothing sets `ndk.debugSymbolLevel` either, and only the
// Java/Kotlin mapping upload is configured (`Config.uploadCrashlyticsMapping`, GITHUB distribution
// only), so there is no separate native symbol file to fall back on: a native crash in these
// libraries reaches Crashlytics unsymbolicated.
//
// Giving the telemetry builds `ndk.debugSymbolLevel = "FULL"` (plus a native symbol upload) would fix
// that and is worth a follow-up of its own; it is not done here, because it is a build/CI change with
// its own artifact-size and release-pipeline consequences, not a symbol-keeping tweak.
val kunDebuggableBuildTypes = android.buildTypes.filter { it.isDebuggable }.map { it.name }.toSet()

androidComponents {
    onVariants { variant ->
        if (variant.buildType !in kunDebuggableBuildTypes) return@onVariants
        variant.packaging.jniLibs.keepDebugSymbols.addAll(
            listOf(
                "libhoshidicts_jni",
                "libpaddle_ocr",
                "libonnxruntime",
                "libomp",
            ).map { "**/$it.so" },
        )
    }
}

// Smoke gate for the minified (R8) nightly: prove the WG Tunnel parser/backend/serializers and
// the komikun.vpn models/routing classes survive shrinking. Runs scripts/verify-vpn-r8.sh against
// the built nightly APK + mapping; skipped when code shrinking is explicitly disabled.
tasks.register<Exec>("verifyVpnR8") {
    group = "verification"
    description = "Verifies the minified nightly APK/mapping still contains the VPN keep-rule classes."
    dependsOn("assembleNightly")
    val codeShrinkEnabled = Config.enableCodeShrink
    onlyIf("code shrinking is enabled") { codeShrinkEnabled }
    val repoRoot = rootDir
    val script = File(repoRoot, "scripts/verify-vpn-r8.sh")
    inputs.file(script)
    inputs.file(layout.buildDirectory.file("outputs/mapping/nightly/mapping.txt"))
    inputs.dir(layout.buildDirectory.dir("outputs/apk/nightly"))
    workingDir(repoRoot)
    commandLine("bash", script.absolutePath)
}
// KUN <--

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll(
            "-opt-in=androidx.compose.animation.ExperimentalAnimationApi",
            "-opt-in=androidx.compose.animation.graphics.ExperimentalAnimationGraphicsApi",
            "-opt-in=androidx.compose.foundation.ExperimentalFoundationApi",
            "-opt-in=androidx.compose.foundation.layout.ExperimentalLayoutApi",
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api",
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3ExpressiveApi",
            "-opt-in=androidx.compose.ui.ExperimentalComposeUiApi",
            "-opt-in=coil3.annotation.ExperimentalCoilApi",
            "-opt-in=kotlinx.coroutines.ExperimentalCoroutinesApi",
            "-opt-in=kotlinx.coroutines.FlowPreview",
            "-opt-in=kotlinx.coroutines.InternalCoroutinesApi",
            "-opt-in=kotlinx.serialization.ExperimentalSerializationApi",
        )
    }
}

// KUN -->
// webgpuviewer (v28+) pulls Compose 1.12.0 transitively, whose AAR metadata requires
// AGP 9.1.0. Komikku builds with AGP 9.4.1, so no version pinning is needed.
// KUN <--

baselineProfile {
    baselineProfileOutputDir = "baselineProfiles"
    mergeIntoMain = true
}

dependencies {
    baselineProfile(projects.baselineProfile)

    implementation(projects.i18n)
    // KMK -->
    implementation(projects.i18nKmk)
    // KMK <--
    // SY -->
    implementation(projects.i18nSy)
    // SY <--
    // KUN -->
    implementation(projects.i18nKun)
    // KUN <--
    implementation(projects.icons.customMaterialSymbols)
    implementation(projects.icons.materialSymbols)
    implementation(projects.icons.simpleIcons)
    // SY -->
    implementation(projects.iconsSy.brands)
    implementation(projects.iconsSy.customMaterialSymbols)
    implementation(projects.iconsSy.materialSymbols)
    // SY <--
    implementation(projects.core.archive)
    implementation(projects.core.common)
    // KUN -->
    implementation(projects.core.dictionary)
    implementation(projects.core.ocr)
    implementation(projects.core.vpn)
    // KUN <--
    implementation(projects.coreMetadata)
    implementation(projects.sourceApi)
    implementation(projects.sourceLocal)
    implementation(projects.data)
    implementation(projects.domain)
    implementation(projects.presentationCore)
    implementation(projects.presentationWidget)
    implementation(projects.telemetry)

    implementation(projects.core.metro)
    implementation(projects.core.navigation)
    implementation(libs.metro.runtime)
    implementation(libs.metrox.viewmodel)
    implementation(libs.metrox.viewmodel.compose)

    // Compose
    implementation(compose.activity)
    implementation(compose.foundation)
    implementation(compose.material3.core)
    implementation(compose.animation)
    implementation(compose.animation.graphics)
    debugImplementation(compose.ui.tooling)
    implementation(compose.ui.tooling.preview)
    implementation(compose.ui.util)
    implementation(androidx.navigationevent)

    implementation(androidx.interpolator)

    implementation(androidx.paging.runtime)
    implementation(androidx.paging.compose)

    implementation(androidx.sqlite.bundled)
    // SY -->
    implementation(sylibs.sqlcipher)
    // SY <--

    implementation(kotlinx.reflect)

    implementation(platform(kotlinx.coroutines.bom))
    implementation(kotlinx.bundles.coroutines)

    implementation(libs.sqldelight.async)

    // AndroidX libraries
    implementation(androidx.annotation)
    implementation(androidx.appcompat)
    implementation(androidx.biometricktx)
    implementation(androidx.constraintlayout)
    implementation(androidx.corektx)
    implementation(androidx.splashscreen)
    implementation(androidx.recyclerview)
    implementation(androidx.viewpager)
    implementation(androidx.profileinstaller)

    implementation(androidx.bundles.lifecycle)
    implementation(androidx.bundles.navigation3)

    // Job scheduling
    implementation(androidx.workmanager)

    // RxJava
    implementation(libs.rxjava)

    // Networking
    implementation(libs.bundles.okhttp)
    implementation(libs.okio)
    implementation(libs.conscrypt.android) // TLS 1.3 support for Android < 10

    // Data serialization (JSON, protobuf, xml)
    implementation(kotlinx.bundles.serialization)
    implementation(kotlinx.datetime)

    // HTML parser
    implementation(libs.jsoup)

    // Disk
    implementation(libs.disklrucache)
    implementation(libs.unifile)

    // Preferences
    implementation(libs.preferencektx)

    // Dependency injection
    implementation(libs.injekt)

    // Image loading
    implementation(platform(libs.coil.bom))
    implementation(libs.bundles.coil)
    implementation(libs.subsamplingscaleimageview) {
        exclude(module = "image-decoder")
    }
    implementation(libs.image.decoder)

    implementation(libs.webgpuviewer)

    // UI libraries
    implementation(libs.material)
    implementation(libs.flexibleAdapter)
    implementation(libs.photoview)
    implementation(libs.directionalviewpager) {
        exclude(group = "androidx.viewpager", module = "viewpager")
    }
    implementation(libs.richeditor.compose)
    implementation(libs.aboutLibraries.compose)
    implementation(libs.compose.materialmotion)
    implementation(libs.swipe)
    implementation(libs.compose.webview)
    implementation(libs.compose.grid)
    implementation(libs.reorderable)
    implementation(libs.bundles.markdown)
    implementation(libs.materialKolor)

    // KMK -->
    implementation(libs.palette.ktx)
    implementation(libs.haze)
    implementation(compose.colorpicker)
    implementation(projects.flagkit)
    // KMK <--

    // Logging
    implementation(libs.timber)
    implementation(libs.logcat)

    // Shizuku
    implementation(libs.bundles.shizuku)

    // String similarity
    implementation(libs.stringSimilarity)

    // GraphQL generation
    implementation(libs.apollo)
    implementation(libs.apollo.adapters)

    // Tests
    testImplementation(libs.bundles.test)
    testImplementation(libs.sqldelight.sqlite.driver)
    testRuntimeOnly(libs.junit.platform.launcher)
    // KUN -->
    // Real org.json for JVM unit tests (Android's is stubbed and throws "not mocked").
    testImplementation(libs.org.json)
    // Device tests for the OCR bake's archive round trip: libarchive, the AndroidKeyStore-backed CBZ
    // password and UniFile are not on the JVM. The runner and its JUnit4 integration (junit:junit).
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.ext.junit)
    // KUN <--

    // For detecting memory leaks; see https://square.github.io/leakcanary/
    // debugImplementation(libs.leakcanary.android)
    implementation(libs.leakcanary.plumber)

    testImplementation(kotlinx.coroutines.test)

    // SY -->
    // Better logging (EH)
    implementation(sylibs.xlog)

    // RatingBar (SY)
    implementation(sylibs.composeRatingbar)

    // Google drive
    implementation(sylibs.google.api.services.drive)

    // ZXing Android Embedded
    implementation(sylibs.zxing.android.embedded)
}

apollo {
    val schemaBasePath = "src/main/graphql/mihon/graphql"
    service("anilist") {
        packageName.set("mihon.graphql.anilist")
        val srcDir = "$schemaBasePath/anilist"
        srcDir(file(srcDir))

        introspection {
            endpointUrl.set("https://graphql.anilist.co")
            schemaFile.set(file("$srcDir/anilist.graphqls"))
        }

        // ISO 3166-1 alpha-2 country code
        mapScalarToKotlinString("CountryCode")
    }

    service("kitsu") {
        packageName.set("mihon.graphql.kitsu")
        val srcDir = "$schemaBasePath/kitsu"
        srcDir(file(srcDir))

        introspection {
            // Kitsu doesn't like requests without a UA
            // KUN -->
            headers.put(
                "User-Agent",
                "Komikun v${android.defaultConfig.versionName} (${android.defaultConfig.applicationId})",
            )
            // KUN <--
            endpointUrl.set("https://kitsu.app/api/graphql")
            schemaFile.set(file("$srcDir/kitsu.graphqls"))
        }

        // A date, expressed as an ISO8601 string
        mapScalarToKotlinString("Date")
        // An ISO 8601-encoded datetime
        mapScalar("ISO8601DateTime", "kotlin.time.Instant", "com.apollographql.adapter.core.KotlinInstantAdapter")
        // A loose key-value map in GraphQL
        mapScalar(
            "Map",
            "kotlin.collections.Map<String, Any?>",
            "mihon.graphql.kitsu.adapter.KitsuMapAdapter",
        )
    }

    service("shikimori") {
        packageName.set("mihon.graphql.shikimori")
        val srcDir = "$schemaBasePath/shikimori"
        srcDir(file(srcDir))

        introspection {
            endpointUrl.set("https://shikimori.io/api/graphql")
            schemaFile.set(file("$srcDir/shikimori.graphqls"))
        }

        // An ISO 8601-encoded date
        mapScalarToKotlinString("ISO8601Date")
    }

    service("suwayomi") {
        packageName.set("mihon.graphql.suwayomi")
        val srcDir = "$schemaBasePath/suwayomi"
        srcDir(file(srcDir))

        introspection {
            endpointUrl.set("http://localhost:4567/api/graphql")
            schemaFile.set(file("$srcDir/suwayomi.graphqls"))
        }
    }
}

androidComponents {
    onVariants(selector().withFlavor("default" to "standard")) {
        // Only excluding in standard flavor because this breaks
        // Layout Inspector's Compose tree
        it.packaging.resources.excludes.add("META-INF/*.version")
    }

    onVariants { variant ->
        val resSource = variant.sources.res ?: return@onVariants

        val variantName = variant.name.replaceFirstChar { it.uppercase() }
        val replaceShortcutsPlaceholderTask = tasks.register<ReplaceShortcutsPlaceholderTask>(
            "replace${variantName}ShortcutPlaceholder",
        ) {
            applicationId.set(variant.applicationId)
            shortcutsFile.set(layout.projectDirectory.file("src/main/shortcuts.xml"))
        }
        resSource.addGeneratedSourceDirectory(replaceShortcutsPlaceholderTask) { it.outputDir }
    }
}

// KUN -->
// GPL-free boundary check (contract §1.3/§1.9). Defined in :app so `./gradlew verifyGplFree`
// resolves to this task, which wraps scripts/verify-gpl-free.sh so CI and local runs share one
// code path. The script's self-test runs after it: a guard that only passes on the current tree
// has not been shown to catch a planted violation of any of the shapes it must catch.
val verifyGplFree by tasks.registering(Exec::class) {
    group = "verification"
    description = "Fails if a GPL-free file (§1.3) references a GPL package (§1.9)."
    val guard = layout.settingsDirectory.file("scripts/verify-gpl-free.sh").asFile.absolutePath
    val selfTest = layout.settingsDirectory.file("scripts/test-verify-gpl-free.sh").asFile.absolutePath
    commandLine("bash", "-c", "bash \"$guard\" && bash \"$selfTest\"")
}

// JNI symbol check. Neither native bridge uses `RegisterNatives`, so every `external fun` must have
// an exported `Java_…` counterpart in *every* ABI the module declares. It is a *name* check: the
// class and method parts are escaped (`_` -> `_1`, `$` -> `_00024`) and the `__<signature>` suffix is
// derived for overloaded natives — a changed parameter list or return type is NOT covered, because
// the JVM binds a non-overloaded native by name alone (signature drift needs the module tests or
// `-Xcheck:jni` on a device). Without this gate a C++ rename or a drifted Kotlin declaration
// compiles, passes CI and fails only on a device. Defined in :app (like `verifyGplFree`) so
// `./gradlew verifyJniSymbols` resolves from the root, and it depends on the two tasks that produce
// the libraries it reads — the CMake external build for `libhoshidicts_jni.so` and
// `fetchPaddleNativeLibs` for `libpaddle_ocr.so` — so the gate never reads a stale or absent
// artifact (the script fails, rather than skips, when a library is missing). The script's self-test
// runs after it: a guard that only passes on the current tree has not been shown to catch the shapes
// it must catch (an unescaped method name, a symbol missing from one ABI, an unparseable declaration,
// a Release tree standing in for the Debug one).
val verifyJniSymbols by tasks.registering(Exec::class) {
    group = "verification"
    description = "Fails if a declared `external fun` has no exported JNI symbol in every declared ABI (names only; signature drift is out of scope)."
    dependsOn(":core:dictionary:externalNativeBuildDebug")
    dependsOn(":core:ocr:fetchPaddleNativeLibs")
    val guard = layout.settingsDirectory.file("scripts/verify-jni-symbols.sh").asFile.absolutePath
    val selfTest = layout.settingsDirectory.file("scripts/test-verify-jni-symbols.sh").asFile.absolutePath
    commandLine("bash", "-c", "bash \"$guard\" && bash \"$selfTest\"")
}
// KUN <--
