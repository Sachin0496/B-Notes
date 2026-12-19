import java.security.MessageDigest
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val noticeAssetsDir = layout.buildDirectory.dir("generated/diarization-notices")
val diarizationNotices = tasks.register<Sync>("diarizationNotices") {
    from("src/main/java/com/lenskart/bnotes/speech/nemotron") {
        include("LICENSE", "NOTICE")
        into("licenses/nemotron-diarization")
    }
    into(noticeAssetsDir)
}

tasks.named("preBuild") { dependsOn(diarizationNotices) }

// A debug rebuild can change the extraction rules without changing versionName.
val qualitySources = fileTree("src/main/java/com/lenskart/bnotes") {
    listOf("guard", "verifier", "quality", "llm", "speech").forEach { include("$it/**/*.kt") }
}
val qualityRevision = MessageDigest.getInstance("SHA-256").run {
    qualitySources.files.sortedBy { it.relativeTo(projectDir).path }.forEach {
        update(it.relativeTo(projectDir).path.toByteArray())
        update(it.readBytes())
    }
    digest().take(8).joinToString("") { "%02x".format(it) }
}

android {
    sourceSets["main"].assets.srcDir(noticeAssetsDir)
    namespace = "com.lenskart.bnotes"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.lenskart.bnotes"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
        buildConfigField("String", "QUALITY_REVISION", "\"$qualityRevision\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("com.google.code.gson:gson:2.11.0")
    // Local sherpa-onnx v2.0.4 AAR (VAD + Nemotron streaming ASR + Pyannote/ERes2Net diarization)
    implementation(files("libs/sherpa-onnx-2.0.4.aar"))

    // Nemotron diarization runs on the phone GPU alongside the CPU speech recognizer.
    implementation("com.google.ai.edge.litert:litert:2.5.0")
    implementation("com.google.ai.edge.litert:litert-gpu:2.5.0")

    // Google LiteRT-LM on-device LLM runtime (Qwen3-1.7B .litertlm)
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.19.1")

    // Core AndroidX & Lifecycle
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Jetpack Compose Material 3
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    debugImplementation("androidx.compose.ui:ui-tooling")

    // JVM Unit Tests + 30-case offline meeting eval suite
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("org.json:json:20240303")
}
