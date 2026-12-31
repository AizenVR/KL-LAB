plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// O agente é construído junto e embutido no gerador como template.
val syncAgentTemplate = tasks.register<Copy>("syncAgentTemplate") {
    dependsOn(":agent:assembleDebug")
    from(rootProject.file("agent/build/outputs/apk/debug/agent-debug.apk"))
    into(layout.projectDirectory.dir("src/main/assets"))
    rename("agent-debug.apk", "agent_template.apk")
}

tasks.named("preBuild") {
    dependsOn(syncAgentTemplate)
}

android {
    namespace = "com.kllab.remote"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.kllab.remote"
        minSdk = 29
        targetSdk = 34
        versionCode = 1
        versionName = "0.3.0"

        // Servidor/token públicos embutidos no app (android/gradle.properties).
        val defaultServer = (project.findProperty("kl.defaultServer") as String?) ?: ""
        val defaultToken = (project.findProperty("kl.defaultToken") as String?) ?: ""
        buildConfigField("String", "DEFAULT_SERVER", "\"$defaultServer\"")
        buildConfigField("String", "DEFAULT_TOKEN", "\"$defaultToken\"")
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("com.android.tools.build:apksig:8.5.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
