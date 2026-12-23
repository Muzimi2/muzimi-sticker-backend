plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":shared"))
    implementation(compose.desktop.currentOs)
    testImplementation(kotlin("test"))
}

compose.desktop {
    application {
        mainClass = "io.muzimi.studio.desktop.MainKt"
        nativeDistributions {
            packageName = "Muzimi2 Studio"
            // Ktor/OkHttp, JNA/DPAPI, Compose/Skia and Windows TLS at runtime under jlink.
            modules(
                "java.base",
                "java.desktop",
                "java.logging",
                "java.management",
                "java.naming",
                "java.net.http",
                "java.prefs",
                "java.xml",
                "jdk.crypto.ec",
                "jdk.localedata",
                "jdk.unsupported",
            )
        }
    }
}

tasks.jar {
    manifest {
        attributes["Main-Class"] = "io.muzimi.studio.desktop.MainKt"
    }
}
