plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("io.gitlab.arturbosch.detekt")
    id("org.jlleitschuh.gradle.ktlint")
}

detekt {
    config.setFrom(files(rootProject.file("config/detekt/detekt.yml")))
    buildUponDefaultConfig = true
    allRules = false
    autoCorrect = false
    // Match PR #29: existing findings are tracked in the checked-in baseline.
    baseline = file("$rootDir/config/detekt/baseline.xml")
    reports {
        html { required.set(true) }
        xml { required.set(false) }
        txt { required.set(false) }
        sarif { required.set(false) }
    }
}

// 部分单测依赖本机 era 游戏数据（如 CombatEngineVerificationTest 需要 /sdcard/.../era-games）。
// CI 无该数据，用 -PskipGgzTests=true 显式跳过，避免把环境依赖误判为代码回归。
tasks.withType<Test>().configureEach {
    if (providers.gradleProperty("skipGgzTests").orNull == "true") {
        exclude("**/CombatEngineVerificationTest*")
        exclude("**/SelfConvergenceAndWorldsTest*")
    }
}

ktlint {
    android.set(true)
    verbose.set(true)
    outputToConsole.set(true)
    // Match PR #29: pre-existing formatting findings stay in the checked-in baseline.
    baseline = file("$projectDir/config/ktlint/baseline.xml")
}

// ktlint-gradle 12.x does not see Android source sets under AGP 9, so :app:ktlintCheck used to
// scan only Kotlin scripts and every .kt finding went unreported. Run the same pinned ktlint
// version over the real sources so the gate actually gates.
val ktlintCli: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
}

dependencies {
    ktlintCli("com.pinterest.ktlint:ktlint-cli:1.1.1")
}

val ktlintSourcesCheck =
    tasks.register<JavaExec>("ktlintSourcesCheck") {
        group = "verification"
        description = "Runs the pinned ktlint CLI over the app's Kotlin sources."
        classpath = ktlintCli
        mainClass.set("com.pinterest.ktlint.Main")
        args("src/main/**/*.kt", "src/test/**/*.kt", "src/androidTest/**/*.kt")
    }

tasks.named("ktlintCheck").configure { dependsOn(ktlintSourcesCheck) }

val enableQualcommNpuRuntime = providers.gradleProperty("enableQualcommNpuRuntime").orNull == "true"
val enableVectorNeon = providers.gradleProperty("enableVectorNeon").orNull == "true"

android {
    namespace = "com.mistbell.tavern.v3"
    compileSdk = 37
    ndkVersion = "28.1.13356709"

    // 仅在显式开启（-PenableVectorNeon=true）时编译 NEON 内核；未安装 NDK 的构建机/CI 自动走纯 Kotlin。
    if (enableVectorNeon) {
        externalNativeBuild {
            cmake {
                path = file("src/main/cpp/CMakeLists.txt")
                version = "3.22.1"
            }
        }
    }

    defaultConfig {
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        applicationId = "com.mistbell.tavern.v3"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "3.0.0-dev"

        // 单包变体：把 .NET 引擎注入同一个 APK（manifest 里的 provider/service 由占位符开关）
        val eraMerged = providers.gradleProperty("eraMerged").orNull == "true"
        manifestPlaceholders["eraMerged"] = eraMerged.toString()
        buildConfigField("boolean", "ERA_MERGED", eraMerged.toString())

        // NPU device-test builds are arm64-only. Keep ordinary builds unrestricted so
        // x86_64 emulator tests and CPU/GPU development remain available.
        if (enableQualcommNpuRuntime) {
            ndk {
                abiFilters += setOf("arm64-v8a")
            }
        }
        // 设备测试包手动收窄 ABI：真机只有 arm64，四份运行时纯属浪费体积。
        providers.gradleProperty("abiFilter").orNull
            ?.split(",")
            ?.map(String::trim)
            ?.filter(String::isNotEmpty)
            ?.let { abis ->
                ndk {
                    abiFilters += abis
                }
            }
    }

    // CI 用仓库内固定的 dev keystore 签名，保证多次构建可覆盖安装（debug key 每次随机会逼用户卸载）。
    // 本地不设 MISTBELL_DEV_KEYSTORE 时行为不变，仍是默认 debug 签名。
    val devKeystorePath = System.getenv("MISTBELL_DEV_KEYSTORE")
    if (!devKeystorePath.isNullOrBlank()) {
        signingConfigs {
            create("mistbellDev") {
                storeFile = file(devKeystorePath)
                storePassword = System.getenv("MISTBELL_DEV_KEYSTORE_PASSWORD") ?: "mistbelldev"
                keyAlias = System.getenv("MISTBELL_DEV_KEY_ALIAS") ?: "mistbell-dev"
                keyPassword = System.getenv("MISTBELL_DEV_KEY_PASSWORD") ?: "mistbelldev"
            }
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    if (!devKeystorePath.isNullOrBlank()) {
        buildTypes {
            getByName("debug") {
                signingConfig = signingConfigs.getByName("mistbellDev")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // Native runtime payloads staged under app/src/main/jniLibs/arm64-v8a are copied
    // into the APK as real ELF libraries. Legacy packaging also makes the files available
    // under nativeLibraryDir for runtime loaders that require extracted .so files.
    packaging {
        jniLibs {
            // QNN 需要 libQnnHtp.so 以文件形式落在 nativeLibraryDir 才能 dlopen；
            // 本地已把 CI 产物中的 QAIRT 库放进 jniLibs 时，也要开启 legacy 打包。
            val hasQnnPayload = file("src/main/jniLibs/arm64-v8a/libQnnHtp.so").exists()
            useLegacyPackaging = enableQualcommNpuRuntime || hasQnnPayload
            // 启用 NDK/CMake 后 AGP 会对所有 jniLibs 做 strip，导致 GPU/QNN 预编译库
            // 与发布清单的 SHA-256 不一致；保留符号，保证打包字节与上游逐字节一致。
            keepDebugSymbols += "**/*.so"
        }
        // .tflite 必须不压缩：EraAnimeCutout 用 assets.openFd() 做 mmap
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    androidResources {
        noCompress += listOf("tflite", "onnx")
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// Opt-in staging of the proprietary/local QAIRT payload and the matching LiteRT Qualcomm
// dispatch plugin. Normal CI/builds remain usable without a local SDK; when enabled, preBuild
// runs the strict allowlist/checksum staging script before Android packages jniLibs.
val packageQualcommNpuRuntime =
    tasks.register<Exec>("packageQualcommNpuRuntime") {
        onlyIf { enableQualcommNpuRuntime }
        workingDir(rootProject.projectDir.parentFile)
        commandLine("bash", ".github/scripts/package-litertlm-qualcomm-runtime.sh")
    }

tasks.named("preBuild").configure {
    dependsOn(packageQualcommNpuRuntime)
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.09.00")
    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.0")
    implementation("androidx.work:work-runtime-ktx:2.10.5")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.18.0")
    // IS-Net 抠图需要 LiteRT 解释器；默认不引入（离线环境解析不到），需要时 -PeraLitert=true 打开
    val wantsLitert =
        providers.gradleProperty("eraLitert").orNull?.toBoolean() == true ||
            providers.gradleProperty("eraMerged").orNull?.toBoolean() == true
    if (wantsLitert) {
        implementation("com.google.ai.edge.litert:litert:1.0.1")
    }
    // ONNX 推理（IS-Net 抠图 + Depth-Anything V2 深度图）：直接引入，
    // 避免不带 -PeraOnnx/-PeraMerged 开关的普通编译/CI 因 ai.onnxruntime 缺失而失败。
    implementation("com.microsoft.onnxruntime:onnxruntime-android-qnn:1.22.0") {
        exclude(group = "com.qualcomm.qti", module = "qnn-runtime")
    }
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")

    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.json:json:20250517")
}
