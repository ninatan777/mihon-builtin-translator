package mihon.feature.translation.data.model

import mihon.feature.translation.data.TranslationPreferences

enum class TranslationModelId(
    val repo: String,
    val remoteFileName: String,
    val localFileName: String,
    val expectedBytes: Long,
    val sha256: String?,
) {
    DETECTOR(
        repo = "ogkalu/comic-text-and-bubble-detector",
        remoteFileName = "detector_int8.onnx",
        localFileName = "detector_int8.onnx",
        expectedBytes = 43_838_857L,
        sha256 = "b5022ad46416b6fe4f88b0cc082cfd2ff5b1cfc624088c2f19879485493f5913",
    ),
    OCR_ENCODER(
        repo = "l0wgear/manga-ocr-2025-onnx",
        remoteFileName = "encoder_model.onnx",
        localFileName = "encoder_model.onnx",
        expectedBytes = 22_356_885L,
        sha256 = "f87668ae0f62d6f032dac6b213e8c0fea84cd15895ac8cab624cc9a2f49d4a27",
    ),
    OCR_DECODER(
        repo = "l0wgear/manga-ocr-2025-onnx",
        remoteFileName = "decoder_model.onnx",
        localFileName = "decoder_model.onnx",
        expectedBytes = 118_053_454L,
        sha256 = "6b1fb216d542c4b2a4fa5b9d7ae3522081eb85fb959d2cecd28055af956a8a5e",
    ),
    OCR_VOCAB(
        repo = "l0wgear/manga-ocr-2025-onnx",
        remoteFileName = "vocab.txt",
        localFileName = "vocab.txt",
        expectedBytes = 24_072L,
        sha256 = null,
    ),
    ;

    fun resolveDownloadUrl(mirrorBaseUrl: String): String {
        val normalizedBase = mirrorBaseUrl.trim().trimEnd('/')
            .ifEmpty { TranslationPreferences.DEFAULT_MODEL_MIRROR_URL }
        return "$normalizedBase/$repo/resolve/main/$remoteFileName"
    }

    companion object {
        val TOTAL_M2_SUITE_BYTES: Long = entries.sumOf { it.expectedBytes }
    }
}
