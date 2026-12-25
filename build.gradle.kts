plugins {
    kotlin("jvm") version "2.4.10"
    kotlin("plugin.serialization") version "2.4.10"
    application
}

group = "com.cloudstreampc"
version = "1.2.0"

repositories {
    mavenCentral()
    maven("https://jitpack.io")   // CloudStream library + NiceHttp + NewPipeExtractor (for Android .cs3 plugins)
}

val ktorVersion = "2.3.12"
val exposedVersion = "0.50.1"

dependencies {
    // Web server + client
    implementation("io.ktor:ktor-server-core:$ktorVersion")
    implementation("io.ktor:ktor-server-netty:$ktorVersion")
    implementation("io.ktor:ktor-server-content-negotiation:$ktorVersion")
    implementation("io.ktor:ktor-server-status-pages:$ktorVersion")
    implementation("io.ktor:ktor-server-compression:$ktorVersion")   // gzip for the web UI files and JSON answers
    implementation("io.ktor:ktor-server-conditional-headers:$ktorVersion")   // 304 Not Modified for unchanged web files
    implementation("io.ktor:ktor-server-websockets:$ktorVersion")
    implementation("io.ktor:ktor-serialization-kotlinx-json:$ktorVersion")
    implementation("io.ktor:ktor-client-core:$ktorVersion")
    implementation("io.ktor:ktor-client-cio:$ktorVersion")

    // JSON
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")

    // DB
    implementation("org.jetbrains.exposed:exposed-core:$exposedVersion")
    implementation("org.jetbrains.exposed:exposed-jdbc:$exposedVersion")
    implementation("org.xerial:sqlite-jdbc:3.46.1.3")

    // JS engine: QuickJS with bundled Windows/Linux/macOS natives (see ext/JsEngine.kt)
    implementation("io.github.dokar3:quickjs-kt-jvm:1.0.15")

    // Android .cs3 plugins: DEX -> JVM bytecode (dex2jar) running against the real CloudStream library (see dex/DexRuntime.kt)
    implementation("de.femtopedia.dex2jar:dex-translator:2.4.38")
    implementation("com.github.recloudstream.cloudstream:library-jvm:4.7.0")
    implementation("com.github.Blatzar:NiceHttp:0.4.17")   // compile-time access for our GMPlayer stand-in
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.13.1")
    implementation("com.github.teamnewpipe:NewPipeExtractor:v0.25.2")   // plugins using it need a Downloader (dex/NewPipeSupport.kt)
    implementation("com.squareup.okhttp3:okhttp:5.3.2")   // used by the CloudflareKiller stand-in

    // HTML parsing for the extension bridge, mDNS, logging
    implementation("org.jsoup:jsoup:1.17.2")
    implementation("org.jmdns:jmdns:3.5.9")
    implementation("ch.qos.logback:logback-classic:1.4.14")
}

// Needs JDK 17 or newer to build/run (bytecode target is 17). No toolchain download magic required.
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

application {
    mainClass.set("com.cloudstreampc.MainKt")
    applicationName = "CloudStreamPC"
    applicationDefaultJvmArgs = listOf("-Xmx1024m", "-Dfile.encoding=UTF-8", "-Djava.awt.headless=false")
}

// Windows has an 8191-char command-line limit. The default start script lists every jar by full path, which
// overflows when the install folder path is long ("The input line is too long"). Use a classpath wildcard instead.
tasks.startScripts {
    doLast {
        unixScript.writeText(unixScript.readText().replace(Regex("(?m)^CLASSPATH=.*$"), "CLASSPATH=\\\$APP_HOME/lib/*"))
        windowsScript.writeText(windowsScript.readText().replace(Regex("(?m)^set CLASSPATH=.*$"), "set CLASSPATH=%APP_HOME%\\\\lib\\\\*"))
    }
}
