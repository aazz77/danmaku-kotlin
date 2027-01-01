# API Danmaku Kotlin

从 PandaTv 移植的 Android/Kotlin 弹幕抓取库，内置 10 家平台弹幕源（腾讯视频、爱奇艺、优酷、芒果TV、哔哩哔哩、咪咕视频、人人视频、韩剧TV、乐视视频、埋堆堆），提供候选搜索、分集展开、弹幕抓取、规范化与缓存调度，**不含渲染**，可直接对接 DanmakuFlameMaster 等渲染引擎。

- 包名：`com.api.danmaku`
- minSdk 24 / compileSdk 34 / JVM 11
- 许可：**AGPL-3.0**（衍生自 [huangxd-/danmu_api](https://github.com/huangxd-/danmu_api)，见 `THIRD_PARTY_NOTICES.txt`）

## 模块

| 模块 | 产物 | 说明 |
| --- | --- | --- |
| `:danmaku-android` | AAR（`danmaku`） | Android 依赖，自包含全部类，`org.json` 由系统提供 |
| `:danmaku-core` | JAR（`danmaku-core`） | 纯 JVM 版本，含 sourcesJar，便于桌面端/KMP 侧复用 |

两个模块均配置 `maven-publish`，可发布到 JitPack、GitHub Packages 或 Maven Central。

---

## 一、在其他项目中使用

### 1. 通过 JitPack（推荐，无需申请账号）

在 `settings.gradle.kts` 的 `dependencyResolutionManagement.repositories` 加入 JitPack：

```kotlin
repositories {
    google()
    mavenCentral()
    maven("https://jitpack.io")
}
```

在 `app/build.gradle.kts`：

```kotlin
dependencies {
    // Android 项目
    implementation("com.github.<你的GitHub用户名>.<仓库名>:danmaku:v1.0.2")
    // 纯 JVM 项目
    // implementation("com.github.<你的GitHub用户名>.<仓库名>:danmaku-core:v1.0.2")
}
```

> 具体坐标以 JitPack 构建成功页显示的为准；多模块项目通常把 groupId 写为 `com.github.用户名.仓库名`。

### 2. 通过自托管 Maven / GitHub Packages

```kotlin
repositories {
    maven("https://maven.pkg.github.com/<你的GitHub用户名>/<仓库名>") {
        credentials {
            username = System.getenv("GITHUB_ACTOR")
            password = System.getenv("GITHUB_TOKEN")
        }
    }
}

dependencies {
    implementation("com.api:danmaku:1.0.2")
}
```

### 3. 直接引入本地 AAR

```kotlin
dependencies {
    implementation(files("libs/danmaku-1.0.2.aar"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.brotli:dec:0.1.2")
}
```

aar / jar 已放在 `dist/`，由 `./gradlew publishToMavenLocal` 之外的独立构建产出。

### 调用示例

```kotlin
import com.api.danmaku.DanmakuFetchRequest
import com.api.danmaku.DanmakuService
import com.api.danmaku.MediaType

val service = DanmakuService()

// 一次完成候选搜索、评分排序、按集数匹配、抓弹幕
val result = service.fetch(
    DanmakuFetchRequest(
        title = "现在就出发",
        episode = 1,
        episodeTitle = "第1期上",
        year = 2024,
        type = MediaType.VARIETY,
    )
)
// result.comments: List<DanmakuComment(time, mode, color, text)>
// result.candidates: 候选源摘要，result.platform 命中的平台

// 云搜：展开某作品的全部分集，再按精确分集链接抓取
val candidates = service.searchCandidates("现在就出发", type = MediaType.VARIETY)
val episodes = service.getEpisodes(candidates.first())
val one = service.fetch(DanmakuFetchRequest(
    title = candidates.first().title,
    episode = 1,
    candidateId = candidates.first().id,
    episodeUrl = episodes.first().url,
))

// 换集/退出播放时作废在途请求
service.cancel()
```

`DanmakuComment.mode` 与 DanmakuFlameMaster 一致（1=滚动、4=底部、5=顶部），`color` 为 `0xRRGGBB`。

---

## 二、怎么发布到 GitHub 让别人依赖

### 步骤 1：修改 POM 元数据

编辑 `gradle.properties`，把占位符换成你的真实 GitHub 信息：

```properties
GROUP=com.api
VERSION_NAME=1.0.2
POM_GITHUB_USER=你的GitHub用户名
POM_GITHUB_REPO=danmaku-kotlin
```

`GROUP` / `VERSION_NAME` 决定 Maven 坐标（如 `com.api:danmaku:1.0.2`），JitPack 会忽略它们并自动替换成自己的坐标，但本地发布和 GitHub Packages 会使用它们。

### 步骤 2：本地验证

```bash
./gradlew clean :danmaku-core:test :danmaku-android:assembleRelease publishToMavenLocal
```

成功后会在 `~/.m2/repository/com/api/danmaku/1.0.2/` 生成 `.aar`、`.pom`、`.module`。

### 步骤 3：推送到 GitHub 仓库

方式 A — 网页先建空仓库（不要勾选 README/LICENSE，避免首次 push 冲突），然后：

```bash
cd danmaku-kotlin
git init
git add .
git commit -m "Initial release of API Danmaku Kotlin"
git branch -M main
git remote add origin https://github.com/<你的用户名>/danmaku-kotlin.git
git push -u origin main
```

方式 B — 已安装 [GitHub CLI](https://cli.github.com/) 时一步创建并推送：

```bash
gh auth login
gh repo create danmaku-kotlin --public --source=. --remote=origin --push
```

> 仓库必须带 `gradlew`、`gradle/wrapper/`、`jitpack.yml`（已在本工程中准备好），JitPack 依赖 wrapper 构建，`jitpack.yml` 指定了 JDK 17。

### 步骤 4：打 tag 触发 JitPack 发布

```bash
git tag v1.0.2
git push origin v1.0.2
```

打开 <https://jitpack.io/#你的用户名/danmaku-kotlin>，选择 `v1.0.2` 点 **Look up**，JitPack 会克隆仓库并执行 `./gradlew publishToMavenLocal`（首次约 1～3 分钟）。出现绿色对勾即发布成功，页面上会直接给出可复制的 Gradle 依赖坐标。

验证产物是否可下载：

```bash
curl -I https://jitpack.io/com/github/<你的用户名>/<仓库名>/danmaku/v1.0.2/danmaku-v1.0.2.aar
```

### 步骤 5：以后发新版本

```bash
# 改代码、改 gradle.properties 里的 VERSION_NAME
git add . && git commit -m "Release v1.1.0"
git push origin main
git tag v1.1.0 && git push origin v1.1.0
```

再回 JitPack 页面 Look up 新 tag 即可。注意：GitHub Release 本身不会自动让 JitPack 构建，关键是 **git tag**。

### 可选：发布到 GitHub Packages

在 `danmaku-android/build.gradle.kts` 的 `publishing { repositories { ... } }` 中添加：

```kotlin
repositories {
    maven {
        name = "GitHubPackages"
        url = uri("https://maven.pkg.github.com/$githubUser/$githubRepo")
        credentials {
            username = System.getenv("GITHUB_ACTOR")
            password = System.getenv("GITHUB_TOKEN")
        }
    }
}
```

然后本地执行 `GITHUB_ACTOR=xxx GITHUB_TOKEN=ghp_xxx ./gradlew publish`，或在 GitHub Actions 中用 `GITHUB_TOKEN` 自动发布。GitHub Packages 的私有包需要消费方配置 token；公开下载仍推荐 JitPack。

### 可选：发布到 Maven Central

需要 Sonatype Central Portal 账号、域名核验、GPG 签名密钥，并在 `publishing` 中加 `signing` 插件对 publication 签名，再上传 bundle 到 Central Portal 审核。若只是给自己或团队项目用，JitPack 已足够。

---

## 三、合规提醒

本库改编自 AGPL-3.0 的 `huangxd-/danmu_api`。以任何形式（源码、AAR、JAR、集成后的 APK）对外分发时，都必须遵守 AGPL-3.0：随附完整对应源码与许可证文本。内置适配器依赖各平台第三方接口，不保证长期可用。
