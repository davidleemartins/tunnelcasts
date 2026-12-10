plugins {
    kotlin("jvm") version "2.3.20"
    application
}

// The tunnel sources live in the tool module. They're plain JVM Kotlin with no
// Android imports, so the same files compile here unchanged.
val toolRoot = rootDir.resolve("../../tool/src")

sourceSets {
    main {
        kotlin.srcDir(toolRoot.resolve("main/kotlin/com/jomurgel/pocketcasts/tunnel"))
        kotlin.srcDir("src/main/kotlin")
    }
    test {
        kotlin.srcDir(toolRoot.resolve("test/kotlin/com/jomurgel/pocketcasts/tunnel"))
    }
}

// Target Java 17 like the tool, whatever JDK runs the build.
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    // Same versions as tool/build.gradle.kts.
    implementation("org.bouncycastle:bcprov-jdk18on:1.86")
    implementation("com.squareup.okhttp3:okhttp:5.3.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
    testImplementation(kotlin("test"))
}

application {
    mainClass.set("com.jomurgel.pocketcasts.tunnel.harness.HarnessKt")
}

tasks.test {
    useJUnit()
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
