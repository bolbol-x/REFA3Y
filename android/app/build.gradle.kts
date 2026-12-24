plugins {
    id("com.android.application")
    kotlin("android")
    kotlin("plugin.serialization")
}

val ktorVersion = "2.3.12"
val exposedVersion = "0.50.1"
val shared = rootDir.resolve("../src/main")

// The server code is shared with the Windows build (../src/main). Desktop-only files are left out and replaced by
// Android versions from app/src/main/java (Gfx, DexLoader, BrowserSniffer).
val syncShared by tasks.registering(Sync::class) {
    from(shared.resolve("kotlin")) {
        exclude("android/**", "androidx/**", "com/google/android/**")
        exclude("com/cloudstreampc/tray/**", "com/cloudstreampc/Main.kt")
        exclude("com/cloudstreampc/server/Gfx.kt", "com/cloudstreampc/dex/DexLoader.kt", "com/cloudstreampc/media/BrowserSniffer.kt")
    }
    into(layout.buildDirectory.dir("shared/kotlin"))
}
val syncSharedRes by tasks.registering(Sync::class) {
    from(shared.resolve("resources")) { exclude("ffmpeg/**", "logback.xml") }
    into(layout.buildDirectory.dir("shared/resources"))
}

// Android Gradle strips *.so files out of Java resources, so the sqlite-jdbc natives for Android are pulled out of the jar
// and shipped as normal native libraries (loaded through org.sqlite.lib.path, see ServerService).
val sqliteJar = configurations.detachedConfiguration(dependencies.create("org.xerial:sqlite-jdbc:3.46.1.3")).apply { isTransitive = false }
val sqliteNative by tasks.registering(Sync::class) {
    from({ zipTree(sqliteJar.singleFile) }) {
        include("org/sqlite/native/Linux-Android/**/*.so")
        eachFile {
            val arch = relativePath.segments[relativePath.segments.size - 2]
            val abi = mapOf("arm" to "armeabi-v7a", "aarch64" to "arm64-v8a", "x86" to "x86", "x86_64" to "x86_64")[arch] ?: "unknown"
            relativePath = RelativePath(true, abi, name)
        }
        includeEmptyDirs = false
    }
    into(layout.buildDirectory.dir("sqlite-jni"))
}

// The web UI is also shipped as a zip so it can be unpacked to the phone's storage (see WebAssets.kt)
val webZip by tasks.registering(Zip::class) {
    from(shared.resolve("resources/web"))
    archiveFileName.set("web.zip")
    destinationDirectory.set(layout.buildDirectory.dir("gen-assets"))
}

android {
    namespace = "com.refa3y.app"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.refa3y.app"
        minSdk = 29
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets["main"].resources.srcDir(syncSharedRes.map { it.destinationDir })
    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("gen-assets"))
    sourceSets["main"].jniLibs.srcDir(sqliteNative.map { it.destinationDir })
    packaging {
        resources {
            excludes += setOf("META-INF/INDEX.LIST", "META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/io.netty.versions.properties",
                "META-INF/*.kotlin_module.bak", "META-INF/AL2.0", "META-INF/LGPL2.1", "**/*.kotlin_builtins", "DebugProbesKt.bin", "META-INF/versions/9/module-info.class", "module-info.class")
            merges += setOf("META-INF/services/**")
            pickFirsts += setOf("META-INF/MANIFEST.MF")
        }
        jniLibs { useLegacyPackaging = true }
    }
    buildTypes {
        debug { isDebuggable = true }
        release { isMinifyEnabled = false; signingConfig = signingConfigs.getByName("debug") }
    }
    lint { abortOnError = false; checkReleaseBuilds = false }
}
kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
    sourceSets["main"].kotlin.srcDir(syncShared.map { it.destinationDir })
}
tasks.matching { it.name.startsWith("compile") && it.name.endsWith("Kotlin") }.configureEach { dependsOn(syncShared) }
tasks.matching { it.name.contains("JavaRes") }.configureEach { dependsOn(syncSharedRes) }
tasks.matching { it.name.contains("Assets") }.configureEach { dependsOn(webZip) }
tasks.named("preBuild") { dependsOn(webZip, syncShared, syncSharedRes, sqliteNative) }

configurations.all {
    exclude(group = "ch.qos.logback", module = "logback-classic")
    exclude(group = "ch.qos.logback", module = "logback-core")
    exclude(group = "de.femtopedia.dex2jar")
}

dependencies {
    implementation("io.ktor:ktor-server-core:$ktorVersion")
    implementation("io.ktor:ktor-server-netty:$ktorVersion")
    implementation("io.ktor:ktor-server-content-negotiation:$ktorVersion")
    implementation("io.ktor:ktor-server-status-pages:$ktorVersion")
    implementation("io.ktor:ktor-server-websockets:$ktorVersion")
    implementation("io.ktor:ktor-serialization-kotlinx-json:$ktorVersion")
    implementation("io.ktor:ktor-client-core:$ktorVersion")
    implementation("io.ktor:ktor-client-cio:$ktorVersion")

    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")

    implementation("org.jetbrains.exposed:exposed-core:$exposedVersion")
    implementation("org.jetbrains.exposed:exposed-jdbc:$exposedVersion")
    implementation("org.xerial:sqlite-jdbc:3.46.1.3")

    implementation("io.github.dokar3:quickjs-kt:1.0.15")

    implementation("com.github.recloudstream.cloudstream:library-jvm:4.7.0")
    implementation("com.github.Blatzar:NiceHttp:0.4.17")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.13.1")
    implementation("com.github.teamnewpipe:NewPipeExtractor:v0.25.2")
    implementation("com.squareup.okhttp3:okhttp:5.3.2")

    implementation("org.jsoup:jsoup:1.17.2")
    implementation("org.jmdns:jmdns:3.5.9")
    implementation("com.github.tony19:logback-android:3.0.0")
}

// quickjs-kt-android declares "compile against SDK 36"; it only uses old APIs, so build against 34 (what AGP 8.5 supports).
tasks.matching { it.name.startsWith("check") && it.name.endsWith("AarMetadata") }.configureEach { enabled = false }
