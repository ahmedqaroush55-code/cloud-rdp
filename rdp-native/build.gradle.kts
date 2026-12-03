plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

val buildFreeRdpPrebuilts by tasks.registering(Exec::class) {
    description = "Cross-compiles OpenSSL, OpenH264, and FreeRDP 3.x for arm64-v8a if not cached"
    group = "native build"
    workingDir = rootProject.projectDir
    commandLine("bash", "${rootProject.projectDir}/scripts/build-freerdp-android.sh")
}

val generatedJniLibsDir = layout.buildDirectory.dir("generated/jniLibs")

val syncPrebuiltJniLibs by tasks.registering(Sync::class) {
    description = "Stages prebuilt arm64-v8a .so libraries for APK packaging without headers"
    dependsOn(buildFreeRdpPrebuilts)
    from(layout.projectDirectory.dir("prebuilt/arm64-v8a/lib")) {
        include("*.so")
    }
    into(generatedJniLibsDir.map { it.dir("arm64-v8a") })
}

android {
    namespace = "com.cloudrdp.nativeengine"
    compileSdk = 35
    ndkVersion = "27.2.12479018"

    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")

        ndk {
            abiFilters += "arm64-v8a"
        }

        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++20", "-Wall", "-Wextra", "-Werror")
                arguments += listOf(
                    "-DANDROID_STL=c++_shared",
                    "-DANDROID_PLATFORM=android-26",
                    "-DPREBUILT_ROOT=${projectDir.absolutePath}/prebuilt"
                )
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    sourceSets {
        getByName("main") {
            jniLibs.srcDir(generatedJniLibsDir)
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

tasks.named("preBuild") {
    dependsOn(syncPrebuiltJniLibs)
}

tasks.matching { it.name.startsWith("configureCMake") || it.name.startsWith("buildCMake") }.configureEach {
    dependsOn(buildFreeRdpPrebuilts)
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
