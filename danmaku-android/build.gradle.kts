plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("maven-publish")
}

val pomGroup = providers.gradleProperty("GROUP").get()
val pomVersion = providers.gradleProperty("VERSION_NAME").get()
val githubUser = providers.gradleProperty("POM_GITHUB_USER").get()
val githubRepo = providers.gradleProperty("POM_GITHUB_REPO").get()
val repoUrl = "https://github.com/$githubUser/$githubRepo"

android {
    namespace = "com.api.danmaku"
    compileSdk = 34

    defaultConfig {
        minSdk = 24
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    kotlinOptions {
        jvmTarget = "11"
    }

    sourceSets {
        getByName("main") {
            java.srcDir("../danmaku-core/src/main/kotlin")
        }
    }
}

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    api("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.brotli:dec:0.1.2")
    // Android framework provides org.json since API 1; avoid packaging a duplicate jar.
    compileOnly("org.json:json:20240303")
}

afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("release") {
                groupId = pomGroup
                artifactId = "danmaku"
                version = pomVersion
                from(components["release"])
                pom {
                    name.set("API Danmaku Android")
                    description.set("Android Kotlin library for fetching danmaku from Tencent, iQiyi, Youku, Mango TV, Bilibili, Migu, Renren, HanjuTV, LeTV and Maiduidui.")
                    url.set(repoUrl)
                    licenses {
                        license {
                            name.set("GNU Affero General Public License v3.0")
                            url.set("https://www.gnu.org/licenses/agpl-3.0.txt")
                        }
                    }
                    developers {
                        developer {
                            id.set("api-danmaku")
                            name.set("API Danmaku Contributors")
                        }
                    }
                    scm {
                        connection.set("scm:git:git://github.com/$githubUser/$githubRepo.git")
                        developerConnection.set("scm:git:ssh://github.com/$githubUser/$githubRepo.git")
                        url.set(repoUrl)
                    }
                }
            }
        }
    }
}
