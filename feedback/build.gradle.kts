plugins {
    id("com.android.library")
    `maven-publish`
}

android {
    namespace = "io.github.opencampingdb.feedback"
    compileSdk = 37
    defaultConfig {
        minSdk = 24
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // The same tests run on the JVM, with Robolectric, and on a device, with the patterns, text and networking of its Android.
    sourceSets {
        for (name in listOf("test", "androidTest")) {
            getByName(name) {
                kotlin.directories += "src/sharedTest/kotlin"
                resources.directories += "src/sharedTest/resources"
            }
        }
    }
    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

kotlin {
    explicitApi()
    compilerOptions { allWarningsAsErrors = true }
}

// Robolectric downloads its Android itself, from Maven Central unless told: see settings.gradle.kts.
tasks.withType<Test>().configureEach {
    systemProperty("robolectric.dependency.repo.url", "https://maven-central.storage-download.googleapis.com/maven2")
}

dependencies {
    api(project(":places"))
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("androidx.test.ext:junit:1.3.0")
    testImplementation("org.robolectric:robolectric:4.18.1")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
}

publishing {
    publications {
        register<MavenPublication>("release") {
            artifactId = "feedback"
            afterEvaluate { from(components["release"]) }
            pom {
                name = "Open Camping DB feedback"
                description = "Send feedback about places to an Open Camping DB intake from Android."
                url = "https://github.com/opencampingdb/ocdb-kotlin"
                licenses {
                    license {
                        name = "Apache-2.0"
                        url = "https://www.apache.org/licenses/LICENSE-2.0"
                    }
                }
                developers { developer { name = "Open Camping DB" } }
                scm { url = "https://github.com/opencampingdb/ocdb-kotlin" }
            }
        }
    }
}
