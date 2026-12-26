package eu.kanade.presentation.reader.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.surfaceColorAtElevation
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.ContentCopy
import mihon.icons.materialsymbols.rounded.EditNote
import mihon.icons.materialsymbols.rounded.Refresh
import mihon.icons.materialsymbols.rounded.Security
import mihon.icons.materialsymbols.rounded.Verified
import mihon.icons.materialsymbols.roundedfilled.Visibility
import mihon.icons.materialsymbols.roundedfilled.VisibilityOff
import mihon.presentation.core.util.isTabletUi
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

/**
 * Compact pill bar shown above [eu.kanade.presentation.reader.appbars.ReaderBottomBar] whenever
 * reader menus are visible and manga translation is active, giving one-tap access to original/translated
 * comparison, per-manga AI glossary, page retranslation, and cache whitelist protection.
 */
@Composable
fun TranslationQuickActionsBar(
    showingOriginal: Boolean,
    hasTranslatedImage: Boolean,
    isCacheProtected: Boolean,
    onToggleShowOriginal: () -> Unit,
    onOpenMangaGlossary: () -> Unit,
    onRetranslatePage: () -> Unit,
    onToggleCacheProtection: () -> Unit,
    modifier: Modifier = Modifier,
    onCopyCurrentPageLog: (() -> Unit)? = null,
) {
    val horizontalPadding = if (isTabletUi()) 24.dp else 8.dp
    val backgroundColor = MaterialTheme.colorScheme
        .surfaceColorAtElevation(3.dp)
        .copy(alpha = if (isSystemInDarkTheme()) 0.9f else 0.95f)

    Surface(
        shape = CircleShape,
        color = backgroundColor,
        modifier = modifier
            .padding(horizontal = horizontalPadding)
            .pointerInput(Unit) {},
    ) {
        Row(
            modifier = Modifier
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            QuickActionChip(
                icon = if (showingOriginal) {
                    MaterialSymbols.RoundedFilled.Visibility
                } else {
                    MaterialSymbols.RoundedFilled.VisibilityOff
                },
                label = stringResource(
                    if (showingOriginal) {
                        MR.strings.reader_translation_quick_show_translated
                    } else {
                        MR.strings.reader_translation_quick_show_original
                    },
                ),
                highlighted = showingOriginal && hasTranslatedImage,
                enabled = hasTranslatedImage,
                onClick = onToggleShowOriginal,
            )

            QuickActionDivider()

            QuickActionChip(
                icon = MaterialSymbols.Rounded.EditNote,
                label = stringResource(MR.strings.reader_translation_quick_glossary),
                onClick = onOpenMangaGlossary,
            )

            QuickActionDivider()

            QuickActionChip(
                icon = MaterialSymbols.Rounded.Refresh,
                label = stringResource(MR.strings.reader_translation_quick_retranslate),
                onClick = onRetranslatePage,
            )

            QuickActionDivider()

            QuickActionChip(
                icon = if (isCacheProtected) {
                    MaterialSymbols.Rounded.Verified
                } else {
                    MaterialSymbols.Rounded.Security
                },
                label = stringResource(
                    if (isCacheProtected) {
                        MR.strings.reader_translation_quick_whitelisted
                    } else {
                        MR.strings.reader_translation_quick_whitelist
                    },
                ),
                highlighted = isCacheProtected,
                onClick = onToggleCacheProtection,
            )

            if (onCopyCurrentPageLog != null) {
                QuickActionDivider()

                QuickActionChip(
                    icon = MaterialSymbols.Rounded.ContentCopy,
                    label = stringResource(MR.strings.reader_translation_quick_copy_page_log),
                    onClick = onCopyCurrentPageLog,
                )
            }
        }
    }
}

@Composable
private fun QuickActionDivider() {
    VerticalDivider(
        modifier = Modifier
            .padding(horizontal = 2.dp)
            .size(width = 1.dp, height = 16.dp),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
    )
}

@Composable
private fun QuickActionChip(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    highlighted: Boolean = false,
) {
    val contentColor = when {
        !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
        highlighted -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurface
    }

    Row(
        modifier = Modifier
            .clip(CircleShape)
            .then(
                if (enabled) {
                    Modifier.clickable(onClick = onClick)
                } else {
                    Modifier
                },
            )
            .padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = contentColor,
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = contentColor,
            maxLines = 1,
        )
    }
}
