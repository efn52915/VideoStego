
import java.util.Properties
import java.io.FileInputStream

plugins {
    // Use the explicit Android application plugin ID for IDE module detection.
    id("com.android.application") version "9.3.1"
}

val keystorePropsFile = rootProject.file("release.properties")
val keystoreProps = Properties()

// Load signing properties once and always close the file descriptor.
val hasValidSigningProps = if (keystorePropsFile.isFile) {
    FileInputStream(keystorePropsFile).use { keystoreProps.load(it) }
    listOf("storeFile", "storePassword", "keyAlias", "keyPassword").all { key ->
        !keystoreProps.getProperty(key).isNullOrBlank()
    }
} else false


android {
    namespace = "com.example.videostego"
    // logsender.aar requires Android API 36 metadata. This only raises the
    // compile-time API surface; minSdk and targetSdk remain unchanged.
    compileSdk = 36

    // Keep release lint enabled so packaging issues are not silently skipped.
    lint {
        checkReleaseBuilds = true
    }

    signingConfigs {
        if (hasValidSigningProps) {
            create("release") {
                storeFile = rootProject.file(keystoreProps["storeFile"] as String)
                storePassword = keystoreProps["storePassword"] as String
                keyAlias = keystoreProps["keyAlias"] as String
                keyPassword = keystoreProps["keyPassword"] as String
            }
        }
        // GitHub Actions 通过环境变量注入签名信息，不将密码写死在代码里
        create("githubRelease") {
            storeFile = rootProject.file("release-keystore.jks")
            storePassword = System.getenv("RELEASE_STORE_PASSWORD")
            keyAlias = System.getenv("RELEASE_KEY_ALIAS")
            keyPassword = System.getenv("RELEASE_KEY_PASSWORD")
        }
    }

    defaultConfig {
        applicationId = "com.example.videostego"
        minSdk = 29
        targetSdk = 34 // Keep the confirmed Android 14 target baseline.
        // The bundled native 7-Zip engine is currently built and verified for ARM64 only.
        ndk { abiFilters += "arm64-v8a" }
        versionCode = 3 // Keep monotonic so 1.0 can install as an update over previous builds.
        versionName = "1.0"

        vectorDrawables {
            useSupportLibrary = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildTypes {
        // Keep debug APKs explicitly installable on physical devices.
        // AGP creates the standard debug keystore automatically; this avoids
        // accidentally inheriting release signing/minification settings.
        debug {
            isDebuggable = true
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = signingConfigs.getByName("debug")
        }

        release {
            if (hasValidSigningProps) {
                signingConfig = signingConfigs.getByName("release")
            } else {
                signingConfig = signingConfigs.getByName("githubRelease")
            }
            isMinifyEnabled = true
            // Quick Win (优化方案 Phase 0): 资源压缩与 R8 配合，移除未引用的 drawable/layout，
            // 进一步缩小 APK 体积。仅影响 release 包，debug 构建不受影响。
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    buildFeatures {
        viewBinding = true
        // Quick Win (优化方案 Phase 0): 启用 BuildConfig 以支持生产环境日志采样判断。
        buildConfig = true
    }
    packaging {
        resources {
            excludes.add("/META-INF/{AL2.0,LGPL2.1}")
            excludes.add("META-INF/kotlinx_coroutines_core.version")

            // The part below is only needed for compose builds.
            // This packaging block is required to solve interdependency conflicts.
            // They arise only when using local maven repo, so I suppose online repos have some way of solving such issues.

            // Caused by: com.android.builder.merge.DuplicateRelativeFileException: 4 files found with path 'commonMain/default/linkdata/module' from inputs:
            // - AndroidIDE\libs_source\gradle\localMvnRepository\androidx\collection\collection\1.4.2\collection-1.4.2.jar
            // - AndroidIDE\libs_source\gradle\localMvnRepository\androidx\lifecycle\lifecycle-common\2.8.7\lifecycle-common-2.8.7.jar
            // - AndroidIDE\libs_source\gradle\localMvnRepository\androidx\annotation\annotation\1.8.1\annotation-1.8.1.jar
            // - AndroidIDE\libs_source\gradle\localMvnRepository\org.jetbrains.kotlinx\kotlinx-coroutines-core\1.7.3\kotlinx-coroutines-core-1.7.3.jar
            // And some others.
            pickFirsts.add("nonJvmMain/default/linkdata/package_androidx/0_androidx.knm")
            pickFirsts.add("nonJvmMain/default/linkdata/root_package/0_.knm")
            pickFirsts.add("nonJvmMain/default/linkdata/module")

            pickFirsts.add("nativeMain/default/linkdata/root_package/0_.knm")
            pickFirsts.add("nativeMain/default/linkdata/module")

            pickFirsts.add("commonMain/default/linkdata/root_package/0_.knm")
            pickFirsts.add("commonMain/default/linkdata/module")
            pickFirsts.add("commonMain/default/linkdata/package_androidx/0_androidx.knm")

            pickFirsts.add("META-INF/kotlin-project-structure-metadata.json")

            merges.add("commonMain/default/manifest")
            merges.add("nonJvmMain/default/manifest")
            merges.add("nativeMain/default/manifest")
        }
    }


}

tasks.withType<JavaCompile> {
    options.compilerArgs.add("-Xlint:deprecation")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.fromTarget("17"))
    }
}


// Code On The Go may expose an incomplete local Maven cache and fail to
// resolve androidx.profileinstaller:profileinstaller:1.3.0 remotely.
// Use the verified Google Maven AAR bundled in app/libs instead.
// Apply offline-artifact exclusions only to the app's resolved compile/runtime
// classpaths. Do NOT apply them to every Gradle configuration: Kotlin 2.x has
// its own kotlinCompilerClasspath, which also needs kotlinx-coroutines-core.
// A project-wide exclusion strips that compiler dependency and causes
// NoClassDefFoundError: kotlinx/coroutines/CoroutineScope before source analysis.
configurations.matching {
    it.name.endsWith("CompileClasspath") || it.name.endsWith("RuntimeClasspath")
}.configureEach {
    exclude(group = "androidx.profileinstaller", module = "profileinstaller")
    exclude(group = "androidx.lifecycle", module = "lifecycle-common")
    exclude(group = "androidx.annotation", module = "annotation-jvm")
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-android")
    // Matching artifacts are supplied as local files in app/libs below.
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-core")
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-core-jvm")
    exclude(group = "androidx.room", module = "room-common")
    exclude(group = "androidx.concurrent", module = "concurrent-futures-ktx")
    exclude(group = "net.lingala.zip4j", module = "zip4j")
}

dependencies {
    // Code On The Go local Maven cache may contain an incomplete core-ktx:1.2.0 artifact.
    implementation("androidx.core:core-ktx:1.12.0")
    // Persistent background queue for file operations.
    implementation("androidx.work:work-runtime-ktx:2.10.1")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    // Modern playback core and subtitle rendering. The app owns its player UI/controller,
    // while Media3 handles demuxing, buffering, track selection and platform codec dispatch.
    implementation("androidx.media3:media3-exoplayer:1.11.2")
    implementation("androidx.media3:media3-ui:1.11.2")
    implementation("androidx.media3:media3-exoplayer-hls:1.11.2")
    implementation("androidx.media3:media3-exoplayer-dash:1.11.2")
    implementation("androidx.documentfile:documentfile:1.0.1")
    // Shizuku API & Provider (Gradle automatically pulls aidl & shared transitive AARs).
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    // Mature media loader: pooled decoding, memory/disk caching, request cancellation, video frames.
    implementation("com.github.bumptech.glide:glide:4.16.0")
    // Registers the application Glide module so API 29+ can use ImageDecoder and
    // direct file-descriptor decoding without buffering whole media files.
    annotationProcessor("com.github.bumptech.glide:compiler:4.16.0")


    implementation(libs.androidx.appcompat)
    implementation(libs.android.material)
    // Local AAR replaces the excluded Maven module; avoids the missing local-cache artifact.
    implementation(files("libs/profileinstaller-1.3.0.aar"))
    // Local JARs avoid TLS failures in the embedded Gradle/JVM network stack.
    implementation(files("libs/lifecycle-common-2.6.2.jar"))
    implementation(files("libs/annotation-jvm-1.6.0.jar"))
    implementation(files("libs/kotlinx-coroutines-android-1.7.3.jar"))
    implementation(files("libs/kotlinx-coroutines-core-jvm-1.7.3.jar"))
    implementation(files("libs/room-common-2.6.1.jar"))
    implementation(files("libs/concurrent-futures-ktx-1.1.0.jar"))
    implementation(files("libs/zip4j-2.11.5.jar"))
    // Android PDF read/write support for future embedded-file carrier mode.
    // PDFBox-Android brings an older bcprov-jdk15to18 transitively. Exclude it
    // because Argon2id uses bcprov-jdk18on below; both artifacts contain the
    // same org.bouncycastle classes and cause Duplicate class build failures.
    implementation("com.tom-roush:pdfbox-android:2.0.27.0") {
        exclude(group = "org.bouncycastle", module = "bcprov-jdk15to18")
    }
    // Argon2id v1.3 password-based key derivation for new encrypted payloads.
    implementation("org.bouncycastle:bcprov-jdk18on:1.80")
    // Junrar is an extraction-only library (UnRAR license); it must never be used to create RAR archives.
    implementation("com.github.junrar:junrar:8.1.2")
    implementation("org.slf4j:slf4j-api:2.0.17")
    // TAR archive extraction; JDK GZIP handles .tar.gz, Commons Compress handles TAR/BZip2/XZ streams.
    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation("commons-io:commons-io:2.18.0")
    implementation("org.tukaani:xz:1.10")
    // ZIP AES-256 encryption and standard split-volume support is bundled locally above.
    testImplementation(libs.junit)
    // android.jar only ships stub org.json for JVM unit tests (every method throws
    // "not mocked"), so the persistence codecs cannot be decoded on the host without
    // a real implementation on the test runtime classpath.
    testImplementation("org.json:json:20240303")
}
