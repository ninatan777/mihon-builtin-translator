package mihon.feature.translation.ui

import androidx.compose.runtime.Composable
import mihon.feature.translation.domain.model.TranslationFailure
import mihon.feature.translation.domain.model.TranslationStatus
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

@Composable
fun formatTranslationFailure(error: Throwable): String {
    return when (error) {
        is TranslationFailure.AuthError -> if (error.isMissingApiKey) {
            stringResource(MR.strings.translation_error_api_key_missing)
        } else {
            stringResource(MR.strings.translation_error_auth_failed)
        }
        is TranslationFailure.RateLimited -> stringResource(MR.strings.translation_error_rate_limited)
        is TranslationFailure.ContentFiltered -> stringResource(MR.strings.translation_error_content_filtered)
        is TranslationFailure.NetworkError -> {
            val code = error.statusCode
            if (code != null) {
                stringResource(MR.strings.translation_error_server_http, code)
            } else {
                stringResource(MR.strings.translation_error_network)
            }
        }
        is TranslationFailure.ParseError -> stringResource(MR.strings.translation_error_parse)
        is TranslationFailure.LocalModelUnavailable ->
            stringResource(MR.strings.translation_error_local_model_unavailable)
        is TranslationFailure.Unknown -> when {
            error.isInvalidBaseUrl -> stringResource(MR.strings.pref_translation_cloud_base_url_invalid)
            error.statusCode != null -> stringResource(MR.strings.translation_error_http, error.statusCode)
            else -> stringResource(MR.strings.translation_error_unknown)
        }
        else -> stringResource(MR.strings.translation_error_unknown)
    }
}

@Composable
fun formatStatusPillUnavailable(status: TranslationStatus.Unavailable): String {
    return when (status.kind) {
        TranslationStatus.UnavailableReason.OCR_MODELS_PENDING ->
            stringResource(MR.strings.translation_status_ocr_pending)
        TranslationStatus.UnavailableReason.LOCAL_MODEL_PENDING ->
            stringResource(MR.strings.translation_status_local_model_pending)
    }
}

@Composable
fun formatStatusPillError(status: TranslationStatus.Error): String {
    if (status.isContentFiltered || status.failure is TranslationFailure.ContentFiltered) {
        return stringResource(MR.strings.translation_status_content_filtered)
    }
    return when (status.failure) {
        is TranslationFailure.AuthError -> stringResource(MR.strings.translation_status_auth_error)
        is TranslationFailure.RateLimited -> stringResource(MR.strings.translation_status_rate_limited)
        is TranslationFailure.NetworkError -> stringResource(MR.strings.translation_status_network_error)
        else -> stringResource(MR.strings.translation_status_error)
    }
}
