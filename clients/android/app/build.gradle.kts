import org.gradle.api.tasks.testing.Test

plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "run.freefall.android"
    compileSdk = 35
    defaultConfig {
        applicationId = "run.freefall.android"
        minSdk = 30
        targetSdk = 35
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        versionCode = 6
        versionName = "0.6.0-dev"
    }
    sourceSets.getByName("main").jniLibs.srcDir(layout.buildDirectory.dir("generated/freefallJniLibs"))
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}


// Cargo's own incremental cache tracks upstream source changes.
val buildRustAndroid by tasks.registering(Exec::class) {
    workingDir(rootProject.projectDir)
    commandLine("bash", "native/build.sh", "android")
}
val buildRustHost by tasks.registering(Exec::class) {
    workingDir(rootProject.projectDir)
    commandLine("bash", "native/build.sh", "host")
}
tasks.named("preBuild") { dependsOn(buildRustAndroid) }
tasks.withType<Test>().configureEach {
    dependsOn(buildRustHost)
    val extension = if (System.getProperty("os.name").startsWith("Mac")) "dylib" else "so"
    systemProperty("freefall.core.library", layout.buildDirectory.file("nativeTest/libfreefall_android.$extension").get().asFile.absolutePath)
}
