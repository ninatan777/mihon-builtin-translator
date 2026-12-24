package eu.kanade.tachiyomi.extension.util

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import mihon.domain.extension.model.ContentWarning
import org.junit.jupiter.api.Test

class ExtensionLoaderCompatTest {

    @Test
    fun `supports both legacy 1_4 and modern 1_6 extension libraries`() {
        ExtensionLoader.SUPPORTED_LIB_VERSIONS.shouldContainExactly(1.4, 1.6)
        (1.4 in ExtensionLoader.SUPPORTED_LIB_VERSIONS) shouldBe true
        (1.6 in ExtensionLoader.SUPPORTED_LIB_VERSIONS) shouldBe true
        (1.3 in ExtensionLoader.SUPPORTED_LIB_VERSIONS) shouldBe false
        (2.0 in ExtensionLoader.SUPPORTED_LIB_VERSIONS) shouldBe false
    }

    @Test
    fun `resolves libVersion from tachiyomix metadata or falls back to legacy versionName prefix`() {
        // Modern 1.6 extension declaring tachiyomix.extensionLib
        ExtensionLoader.resolveLibVersion(
            metadataExtensionLib = 1.6f,
            versionName = "1.6.14",
        ) shouldBe 1.6

        // Legacy 1.4 extension without tachiyomix.extensionLib (Bundle.getFloat returns 0.0f)
        ExtensionLoader.resolveLibVersion(
            metadataExtensionLib = 0.0f,
            versionName = "1.4.48",
        ) shouldBe 1.4

        // Malformed versionName without metadata returns null
        ExtensionLoader.resolveLibVersion(
            metadataExtensionLib = 0.0f,
            versionName = "malformed",
        ) shouldBe null
    }

    @Test
    fun `resolves extension name from tachiyomix metadata legacy Tachiyomi application label or package name`() {
        ExtensionLoader.resolveExtensionName(
            metadataName = "MangaDex",
            applicationLabel = "Tachiyomi: IgnoredLabel",
            pkgName = "eu.kanade.tachiyomi.extension.all.mangadex",
        ) shouldBe "MangaDex"

        ExtensionLoader.resolveExtensionName(
            metadataName = null,
            applicationLabel = "Tachiyomi: CopyManga",
            pkgName = "eu.kanade.tachiyomi.extension.zh.copymanga",
        ) shouldBe "CopyManga"

        ExtensionLoader.resolveExtensionName(
            metadataName = null,
            applicationLabel = "PlainLabelWithoutPrefix",
            pkgName = "eu.kanade.tachiyomi.extension.ja.sample",
        ) shouldBe "PlainLabelWithoutPrefix"

        ExtensionLoader.resolveExtensionName(
            metadataName = null,
            applicationLabel = null,
            pkgName = "eu.kanade.tachiyomi.extension.ja.fallback",
        ) shouldBe "eu.kanade.tachiyomi.extension.ja.fallback"
    }

    @Test
    fun `resolves content warning prioritizing tachiyomix contentWarning and falling back to legacy nsfw flag`() {
        // Modern 1.6 contentWarning key takes precedence when present
        ExtensionLoader.resolveContentWarning(
            hasContentWarningKey = true,
            contentWarningValue = 0,
            legacyNsfwValue = 1,
        ) shouldBe ContentWarning.SAFE

        ExtensionLoader.resolveContentWarning(
            hasContentWarningKey = true,
            contentWarningValue = 1,
            legacyNsfwValue = 0,
        ) shouldBe ContentWarning.MIXED

        ExtensionLoader.resolveContentWarning(
            hasContentWarningKey = true,
            contentWarningValue = 2,
            legacyNsfwValue = 0,
        ) shouldBe ContentWarning.NSFW

        // Legacy 1.4 extension without tachiyomix.contentWarning falls back to tachiyomi.extension.nsfw == 1
        ExtensionLoader.resolveContentWarning(
            hasContentWarningKey = false,
            contentWarningValue = 0,
            legacyNsfwValue = 1,
        ) shouldBe ContentWarning.NSFW

        ExtensionLoader.resolveContentWarning(
            hasContentWarningKey = false,
            contentWarningValue = 0,
            legacyNsfwValue = 0,
        ) shouldBe ContentWarning.SAFE
    }
}
