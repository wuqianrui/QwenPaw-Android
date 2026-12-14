import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.kapt")
}

configurations.all {
    exclude(group = "org.jetbrains", module = "annotations-java5")
}

// release 签名：keystore 与口令都不入库(local.properties / *.jks 均在 .gitignore 里)。
// 换机器时只需在 local.properties 补 4 个键并把 keystore 放到工程根目录，
// 缺任意一项就跳过签名(release 包会退化为 unsigned，不会静默用 debug 签名)。
// 注意：这里必须用 import 进来的 Properties，写成 java.util.Properties 会解析到
// android{} 里的 `java` 扩展(JavaPluginExtension)，报 Unresolved reference: util
val keystoreProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val releaseStore: File? = keystoreProps.getProperty("STORE_FILE_NAME")
    ?.takeIf { it.isNotBlank() }
    ?.let { rootProject.file(it) }
    ?.takeIf { it.exists() }
val releaseAlias: String? = keystoreProps.getProperty("KEY_ALIAS")?.takeIf { it.isNotBlank() }
val releaseStorePwd: String? = keystoreProps.getProperty("STORE_PWD")?.takeIf { it.isNotBlank() }
val releaseKeyPwd: String? = keystoreProps.getProperty("KEY_PWD")?.takeIf { it.isNotBlank() } ?: releaseStorePwd

android {
    namespace = "com.qwenpaw.chat"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.qwenpaw.chat"
        minSdk = 24
        targetSdk = 34
        versionCode = 7
        versionName = "1.6"
    }

    signingConfigs {
        if (releaseStore != null && releaseAlias != null && releaseStorePwd != null) {
            create("release") {
                storeFile = releaseStore
                storePassword = releaseStorePwd
                keyAlias = releaseAlias
                keyPassword = releaseKeyPwd
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("androidx.activity:activity-ktx:1.8.2")
    implementation("com.google.code.gson:gson:2.10.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.3")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.room:room-runtime:2.6.1")
    implementation(project(":library:core"))
    implementation("androidx.room:room-ktx:2.6.1")
    implementation("androidx.drawerlayout:drawerlayout:1.2.0")
    kapt("androidx.room:room-compiler:2.6.1")

    // Markdown 渲染
    implementation("io.noties.markwon:core:4.6.2")
    implementation("io.noties.markwon:ext-tables:4.6.2")
    implementation("io.noties.markwon:ext-strikethrough:4.6.2")
    implementation("io.noties.markwon:ext-tasklist:4.6.2")
    implementation("io.noties.markwon:syntax-highlight:4.6.2")
}