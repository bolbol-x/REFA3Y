package com.cloudstreampc.util

import java.io.File

/** Things that differ between the Windows/PC build and the Android build. The Android app sets these before starting the server. */
object Platform {
    @Volatile var android = false
    @Volatile var dataDirOverride: File? = null
    /** android.content.Context on Android (typed Any so the shared code does not depend on Android). */
    @Volatile var appContext: Any? = null
    @Volatile var hostName: String? = null
    /** Android: the web UI unpacked from the APK (Ktor's resource serving is not used there). */
    @Volatile var webDir: File? = null
}
