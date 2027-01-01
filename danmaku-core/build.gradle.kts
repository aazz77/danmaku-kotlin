plugins {
    `java-library`
    id("org.jetbrains.kotlin.jvm")
    `maven-publish`
}

val pomGroup = providers.gradleProperty("GROUP").get()
val pomVersion = providers.gradleProperty("VERSION_NAME").get()
val githubUser = providers.gradleProperty("POM_GITHUB_USER").get()
val githubRepo = providers.gradleProperty("POM_GITHUB_REPO").get()
val repoUrl = "https://github.com/$githubUser/$githubRepo"

group = pomGroup
version = pomVersion

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
    withSourcesJar()
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
    }
}

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    api("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.brotli:dec:0.1.2")
    implementation("org.json:json:20240303")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}

tasks.test {
    useJUnit()
    testLogging {
        events("passed", "failed", "skipped")
    }
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            groupId = pomGroup
            artifactId = "danmaku-core"
            version = pomVersion
            from(components["java"])
            pom {
                name.set("API Danmaku Core (JVM)")
                description.set("Pure JVM Kotlin library for fetching danmaku from Tencent, iQiyi, Youku, Mango TV, Bilibili, Migu, Renren, HanjuTV, LeTV and Maiduidui.")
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
