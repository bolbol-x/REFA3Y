plugins {
    kotlin("jvm") version "2.4.10"
    kotlin("plugin.serialization") version "2.4.10"
    application
}

group = "com.cloudstreampc"
version = "1.0.0"

repositories { mavenCentral() }

val ktorVersion = "2.3.12"
val exposedVersion = "0.50.1"

dependencies {
    // Web server + client
    implementation("io.ktor:ktor-server-core:$ktorVersion")
    implementation("io.ktor:ktor-server-netty:$ktorVersion")
    implementation("io.ktor:ktor-server-content-negotiation:$ktorVersion")
    implementation("io.ktor:ktor-server-status-pages:$ktorVersion")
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
    applicationDefaultJvmArgs = listOf("-Xmx512m", "-Dfile.encoding=UTF-8", "-Djava.awt.headless=false")
}
