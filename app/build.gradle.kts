import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 署名情報: keystore/keystore.properties（git 管理外）または環境変数から読む。
// 鍵が無い環境（GitHub Actions や他の人の clone）でもテストとデバッグ APK のビルドが通るように、
// 鍵がそろっているときだけリリース署名を設定する。
val ksProps = Properties().apply {
    val f = rootProject.file("keystore/keystore.properties")
    if (f.isFile) f.inputStream().use { load(it) }
}
fun ks(key: String, env: String, default: String? = null): String? =
    ksProps.getProperty(key)?.takeIf { it.isNotBlank() }
        ?: System.getenv(env)?.takeIf { it.isNotBlank() }
        ?: default

val releaseStoreFile = ks("storeFile", "ALBUM_STORE_FILE", "keystore/imageviewer.jks")
    ?.let { rootProject.file(it) }
val releaseStorePassword = ks("storePassword", "ALBUM_STORE_PASSWORD")
val releaseKeyAlias = ks("keyAlias", "ALBUM_KEY_ALIAS")
val releaseKeyPassword = ks("keyPassword", "ALBUM_KEY_PASSWORD")
val hasReleaseKeystore = releaseStoreFile?.isFile == true &&
    !releaseStorePassword.isNullOrBlank() &&
    !releaseKeyAlias.isNullOrBlank() &&
    !releaseKeyPassword.isNullOrBlank()

android {
    namespace = "com.tanaka.imageviewer"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.tanaka.imageviewer"
        minSdk = 24
        targetSdk = 35
        versionCode = 5
        versionName = "1.2.1"
    }

    if (hasReleaseKeystore) {
        signingConfigs {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            // 鍵が無い場合は署名なしの APK（app-release-unsigned.apk）になる
            if (hasReleaseKeystore) signingConfig = signingConfigs.getByName("release")
        }
        debug {
            // 鍵があるときは従来どおりリリース鍵で署名（上書きインストール互換のため）
            if (hasReleaseKeystore) signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    lint { checkReleaseBuilds = false; abortOnError = false }
    testOptions { unitTests.isReturnDefaultValues = true }

    // Web アプリ本体（リポジトリ内の web/）をビルド時に assets/www へ同梱
    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/webassets"))
}

val syncWeb by tasks.registering(Sync::class) {
    from(rootProject.file("web")) {
        include("index.html", "manifest.webmanifest", "sw.js", "icon-*.png")
    }
    into(layout.buildDirectory.dir("generated/webassets/www"))
}
tasks.matching { it.name.matches(Regex("merge.*Assets")) }.configureEach { dependsOn(syncWeb) }

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    testImplementation("junit:junit:4.13.2")
}
