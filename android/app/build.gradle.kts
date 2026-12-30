plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "io.obddash.tablet"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "io.obddash.tablet"
        minSdk = 29                 // Android 10 (Lenovo Tab M10 FHD)
        targetSdk = 37
        versionCode = 1
        versionName = "0.1"
    }

    buildFeatures {
        compose = true
    }
    sourceSets {
        // the database files the dash uses (repo folder sd/ = SD card), bundled as assets
        getByName("main").assets.directories.add(layout.buildDirectory.dir("generated/dbassets").get().asFile.path)
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

val dbAssets = tasks.register<Sync>("dbAssets") {
    from(rootProject.file("../sd/db")) { include("diag/*.txt", "dbc/*.dbc") }
    into(layout.buildDirectory.dir("generated/dbassets/db"))
}
tasks.named("preBuild") { dependsOn(dbAssets) }

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.tooling.preview)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.coroutines.android)
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
}
