import java.util.Properties
import java.util.zip.ZipFile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Ключ релизной подписи — в local.properties (не в git): release.storeFile/storePassword/keyAlias/keyPassword.
val localProps = Properties().apply { rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) } }

android {
    namespace = "ru.kost.ruvoice"
    compileSdk = 35
    defaultConfig {
        applicationId = "ru.kost.ruvoice"
        minSdk = 23
        targetSdk = 35
        versionCode = 10211   // 10201 была 1.2.0-rc1, 10204 и 10205 - 1.2.2-rc, 10207 - 1.2.3-rc1, 10211 - 1.2.6-rc1: по номеру обновляются магазины и сбрасывается кэш готовых фраз
        versionName = "1.2.6-rc1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += listOf("arm64-v8a") }
    }
    // full — модель v5_5_ru в APK (app/src/full/assets/silero), lite — без неё: штатные голоса ставятся
    // паком ruvoice-pack-ru.zip, обновление приложения не тянет 85 МБ модели. applicationId и versionCode
    // одни — ставятся друг поверх друга, паки и настройки сохраняются.
    flavorDimensions += "model"
    productFlavors {
        create("full") { dimension = "model"; buildConfigField("boolean", "BUILTIN_MODEL", "true") }
        create("lite") { dimension = "model"; buildConfigField("boolean", "BUILTIN_MODEL", "false"); versionNameSuffix = "-lite" }
    }
    buildFeatures { buildConfig = true }
    signingConfigs {
        localProps.getProperty("release.storeFile")?.let { path ->
            create("release") {
                storeFile = file(path)
                storePassword = localProps.getProperty("release.storePassword")
                keyAlias = localProps.getProperty("release.keyAlias")
                keyPassword = localProps.getProperty("release.keyPassword")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
        // debug тем же ключом: ставится поверх релиза с телефона без удаления настроек и словарей
        // -Pbench: то же без отладки, для замеров времени: отладочный процесс рисует и считает в разы медленнее
        debug { signingConfigs.findByName("release")?.let { signingConfig = it }; isDebuggable = !project.hasProperty("bench") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    androidResources {
        noCompress += listOf("ptl", "pte", "json", "bin")
        // silero_ru.json и eyo_safe.txt в APK не нужны: приложение читает собранный из них stress.bin (задача stressBin)
        ignoreAssetsPattern = "!.svn:!.git:!.ds_store:!*.scc:.*:<dir>_*:!CVS:!thumbs.db:!picasa.ini:!*~:!silero_ru.json:!eyo_safe.txt"
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
        // перезапись эталона RuPathSnapshotTest: ./gradlew … -Druvoice.snapshot.write=true
        // ruvoice.library, ruvoice.library.out: прогон разбора по папке с книгами (LibraryProbeTest)
        // все тесты в одном процессе: на 512 МБ по умолчанию OfficeLimitTest.rtfSolidBytes в полном прогоне не хватало кучи
        unitTests.all { t -> t.maxHeapSize = "1g"; for (k in listOf("ruvoice.snapshot.write", "ruvoice.library", "ruvoice.library.out")) System.getProperty(k)?.let { t.systemProperty(k, it) }
            // временные файлы тестов - в папке сборки, а не россыпью в /tmp; прошлые убираются
            val tmp = layout.buildDirectory.dir("test-tmp/${t.name}").get().asFile
            t.systemProperty("java.io.tmpdir", tmp.path); t.doFirst { tmp.deleteRecursively(); tmp.mkdirs() } }
    }
    // libfbjni/libc++_shared есть и в pytorch_android_lite, и в executorch; из lite годятся обоим
    packaging { jniLibs.useLegacyPackaging = false; jniLibs.pickFirsts += listOf("lib/*/libfbjni.so", "lib/*/libc++_shared.so") }
}

// Словари ударений и «ё» одним бинарным файлом: mmap вместо разбора json при запуске процесса (StressBin)
val stressBin = tasks.register<StressBinTask>("stressBin") {
    json.set(file("src/main/assets/silero/silero_ru.json"))
    eyo.set(file("src/main/assets/eyo_safe.txt"))
    outDir.set(layout.buildDirectory.dir("generated/stressBin"))
}
androidComponents { onVariants { it.sources.assets?.addGeneratedSourceDirectory(stressBin, StressBinTask::outDir) } }

dependencies {
    implementation("org.pytorch:pytorch_android_lite:2.1.0")
    // ExecuTorch 1.5.0 + XNNPACK для бэкбона вокодера (backbone.pte): в Maven Central только 0.6.0. AAR собран
    // tools/build_executorch_aar.sh — готовый с ossci-android.s3.amazonaws.com падает SIGILL на ARMv8.0 (см. скрипт).
    // Файла нет в git: со старым (без tools/executorch-1.5.0.patch) сборка прошла бы молча, а чтец ждал бы книгу плеера.
    val et = file("libs/executorch-1.5.0-xnnpack.aar")
    val etPatch = ZipFile(et).use { z -> z.getEntry("executorch-1.5.0.patch")?.let { z.getInputStream(it).readBytes() } }
    check(etPatch != null && etPatch.contentEquals(rootProject.file("tools/executorch-1.5.0.patch").readBytes())) {
        "libs/${et.name} собран без нынешнего tools/executorch-1.5.0.patch, см. tools/build_executorch_aar.sh"
    }
    implementation(files(et))
    implementation("com.facebook.soloader:soloader:0.10.5")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.viewpager2:viewpager2:1.1.0")
    // Плеер книг: медиасессия, уведомление, кнопки гарнитуры (player/PlayerService). 1.10 и новее просят compileSdk 36, а с ним и новый AGP
    implementation("androidx.media3:media3-session:1.9.5")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    // Espresso с проверками доступности (AccessibilityChecksTest)
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
    androidTestImplementation("androidx.test.espresso:espresso-accessibility:3.6.1")
}
