plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.android.kmp.library)
}

kotlin {
    jvmToolchain(21)

    jvm()

    android {
        namespace = "es.sebas1705.ilabs.npc"
        compileSdk = 36
        minSdk = 24

        withHostTest {}
    }

    sourceSets {
        commonMain.dependencies {
            // Provider, Message and ErrorKind are part of the public API.
            api(project(":modules:providers-kotlin"))
            // structured: the model call (repair loop) and strict JSON parsing of `validateSpec(String)` and fixtures.
            implementation(project(":modules:structured-kotlin"))
            // context: `estimateTokens` (memory budget); rag: `tokenize` (every phrase match).
            implementation(project(":modules:context-kotlin"))
            implementation(project(":modules:rag-kotlin"))
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.serialization.json)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}

// Gradle does not know the shared fixtures are test inputs: declare them so a fixture-only edit reruns the tests.
tasks.withType<Test>().configureEach {
    inputs.files(rootProject.fileTree("contracts/npc") { include("*.json") })
        .withPropertyName("contractFixtures")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}
