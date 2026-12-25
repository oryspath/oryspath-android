plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    `maven-publish`
}

android {
    namespace = "com.oryspath.inapp"
    compileSdk = 34
    defaultConfig {
        minSdk = 21
        consumerProguardFiles("consumer-rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    testOptions { unitTests.isReturnDefaultValues = true }
    // ORY-157: published from the public repo oryspath/oryspath-android through JitPack.
    publishing { singleVariant("release") { withSourcesJar() } }
}

dependencies {
    // No runtime dependencies: Android's own org.json, HttpURLConnection and views.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303") // the real org.json for JVM unit tests (Android's is a stub there)
}

afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("release") {
                from(components["release"])
                groupId = "com.github.oryspath"
                artifactId = "oryspath-android"
                version = (project.findProperty("version") as String?)?.takeIf { it != "unspecified" } ?: "0.1.1"
            }
        }
    }
}
