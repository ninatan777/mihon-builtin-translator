package mihon.feature.translation.domain.model

sealed class TranslationFailure(
    override val message: String,
    override val cause: Throwable? = null,
) : Exception(message, cause) {

    data class AuthError(
        override val message: String = "Authentication failed",
        override val cause: Throwable? = null,
        val isMissingApiKey: Boolean = false,
    ) : TranslationFailure(message, cause)

    data class RateLimited(
        override val message: String = "Rate limit exceeded",
        override val cause: Throwable? = null,
    ) : TranslationFailure(message, cause)

    data class ContentFiltered(
        override val message: String = "Content filtered by provider",
        override val cause: Throwable? = null,
    ) : TranslationFailure(message, cause)

    data class NetworkError(
        override val message: String = "Network error",
        override val cause: Throwable? = null,
        val statusCode: Int? = null,
    ) : TranslationFailure(message, cause)

    data class ParseError(
        override val message: String = "Failed to parse translation response",
        override val cause: Throwable? = null,
    ) : TranslationFailure(message, cause)

    data class LocalModelUnavailable(
        override val message: String = "Local translation model is not installed",
        override val cause: Throwable? = null,
    ) : TranslationFailure(message, cause)

    data class Unknown(
        override val message: String = "Translation failed",
        override val cause: Throwable? = null,
        val isInvalidBaseUrl: Boolean = false,
        val statusCode: Int? = null,
    ) : TranslationFailure(message, cause)
}
