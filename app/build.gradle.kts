plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "app.iptvtest"
    compileSdk = 34

    defaultConfig {
        applicationId = "app.iptvtest"
        minSdk = 21
        targetSdk = 34
        // versionCode sobe a cada build do GitHub Actions, assim o Android aceita atualizar por cima.
        versionCode = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1
        versionName = "0.7.0"
        // token de leitura do TMDB (vem do segredo TMDB_TOKEN do GitHub; vazio = recurso desligado)
        buildConfigField("String", "TMDB_TOKEN", "\"" + (System.getenv("TMDB_TOKEN") ?: "") + "\"")
        // OpenSubtitles (legendas baixadas): chave e conta vêm dos segredos do GitHub; vazio = botão escondido
        buildConfigField("String", "OS_KEY", "\"" + (System.getenv("OPENSUBTITLES_KEY") ?: "") + "\"")
        buildConfigField("String", "OS_USER", "\"" + (System.getenv("OPENSUBTITLES_USER") ?: "").replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
        buildConfigField("String", "OS_PASS", "\"" + (System.getenv("OPENSUBTITLES_PASS") ?: "").replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
    }

    // a tabela "onde costuma passar" fica em data/ (o app também baixa a versão nova do GitHub todo dia)
    sourceSets {
        getByName("main") {
            assets.srcDirs("../data")
        }
    }

    signingConfigs {
        // Chave fixa (a mesma em todo build) para o app poder ser atualizado sem desinstalar.
        // Serve para testes entre amigos; antes de distribuir de verdade trocamos por uma chave privada.
        create("shared") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            // R8: tira o que não é usado e otimiza o resto (telas mais lisas em caixinhas fracas, APK menor).
            // Sem embaralhar nomes: os relatórios de erro continuam legíveis.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("shared")
        }
        debug {
            signingConfig = signingConfigs.getByName("shared")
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
        compose = true
        buildConfig = true
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    // QR code do login pelo celular
    implementation("com.google.zxing:core:3.5.3")

    implementation(platform("androidx.compose:compose-bom:2024.09.03"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")

    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    implementation("io.coil-kt:coil-compose:2.7.0")

    val media3 = "1.4.1"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    // modo jogo: cor e contraste aplicados pela placa de vídeo, dentro do próprio player
    implementation("androidx.media3:media3-effect:$media3")
}

// teste da sincronia de legenda (app/src/test): mostra o resultado de cada caso no log do CI
tasks.withType<Test> {
    testLogging { showStandardStreams = true }
    maxHeapSize = "2g"
}
