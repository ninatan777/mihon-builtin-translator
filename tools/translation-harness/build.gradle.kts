import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.5.0"
    kotlin("plugin.serialization") version "2.5.0"
    application
}

group = "app.mihon.translator"
version = "0.21.3.4"

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
    }
}

sourceSets {
    main {
        kotlin {
            srcDir("../../app/src/main/java")
            include(
                "mihon/feature/translation/harness/**",
                "mihon/feature/translation/domain/model/TextBlock.kt",
                "mihon/feature/translation/domain/model/SfxTranslationMode.kt",
                "mihon/feature/translation/domain/model/TranslationStyle.kt",
                "mihon/feature/translation/domain/model/TranslationContext.kt",
                "mihon/feature/translation/domain/model/TranslationBatchResult.kt",
                "mihon/feature/translation/domain/model/TranslationFailure.kt",
                "mihon/feature/translation/data/model/TranslationModelId.kt",
                "mihon/feature/translation/data/translator/CloudTranslationProtocol.kt",
                "mihon/feature/translation/data/vision/DetectorPostProcessor.kt",
                "mihon/feature/translation/data/vision/MangaReadingOrderSorter.kt",
                "mihon/feature/translation/data/vision/MangaOcrPostProcessor.kt",
                "mihon/feature/translation/data/vision/MangaOcrColumnSplitter.kt",
                "mihon/feature/translation/data/vision/SfxTextClassifier.kt",
                "mihon/feature/translation/data/vision/ChineseContentDetector.kt",
                "mihon/feature/translation/data/vision/TypesetterLayout.kt",
                "mihon/feature/translation/data/vision/TypesetterInpainter.kt",
            )
        }
    }
}

dependencies {
    implementation("com.microsoft.onnxruntime:onnxruntime:1.32.0")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
}

application {
    mainClass.set("mihon.feature.translation.harness.TranslationHarnessMainKt")
    applicationDefaultJvmArgs = listOf(
        "-Djava.awt.headless=true",
        "-Dfile.encoding=UTF-8",
        "-Dsun.stdout.encoding=UTF-8",
        "-Dsun.stderr.encoding=UTF-8",
    )
}
