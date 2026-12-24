package mihon.feature.translation.data.model

import androidx.compose.runtime.Immutable

enum class ModelErrorKind {
    NETWORK,
    HTTP,
    HASH_MISMATCH,
    INVALID_FILE,
    IO,
}

@Immutable
sealed interface ModelInstallState {
    data object NotInstalled : ModelInstallState

    data class Downloading(
        val downloadedBytes: Long,
        val totalBytes: Long,
    ) : ModelInstallState {
        val progress: Float?
            get() = if (totalBytes > 0L) {
                (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
            } else {
                null
            }
    }

    data object Verifying : ModelInstallState

    data class Installed(
        val fileSizeBytes: Long,
        val importedManually: Boolean = false,
    ) : ModelInstallState

    data class Error(
        val kind: ModelErrorKind,
        val detail: String = "",
        val httpCode: Int? = null,
    ) : ModelInstallState
}
