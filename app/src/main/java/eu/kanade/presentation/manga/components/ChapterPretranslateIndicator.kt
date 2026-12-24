package eu.kanade.presentation.manga.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.WavyProgressIndicatorDefaults
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import eu.kanade.presentation.components.DropdownMenu
import mihon.feature.translation.data.pretranslate.ChapterPretranslateState
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Close
import mihon.icons.materialsymbols.rounded.SortByAlpha
import mihon.icons.materialsymbols.rounded.Verified
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.IconButtonTokens
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.secondaryItemAlpha

enum class ChapterPretranslateAction {
    START,
    CANCEL,
}

@Composable
fun ChapterPretranslateIndicator(
    enabled: Boolean,
    showWhenIdle: Boolean,
    stateProvider: () -> ChapterPretranslateState,
    onClick: (ChapterPretranslateAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    when (val state = stateProvider()) {
        ChapterPretranslateState.Idle -> {
            if (!showWhenIdle) return
            IdlePretranslateIndicator(
                enabled = enabled,
                modifier = modifier,
                onClick = onClick,
            )
        }
        ChapterPretranslateState.Queued -> QueuedPretranslateIndicator(
            enabled = enabled,
            modifier = modifier,
            onClick = onClick,
        )
        is ChapterPretranslateState.Running -> RunningPretranslateIndicator(
            enabled = enabled,
            state = state,
            modifier = modifier,
            onClick = onClick,
        )
        ChapterPretranslateState.Completed -> CompletedPretranslateIndicator(
            enabled = enabled,
            modifier = modifier,
            onClick = onClick,
        )
    }
}

@Composable
private fun IdlePretranslateIndicator(
    enabled: Boolean,
    onClick: (ChapterPretranslateAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .size(IconButtonTokens.StateLayerSize)
            .indicatorClickable(
                enabled = enabled,
                hapticFeedback = LocalHapticFeedback.current,
                onLongClick = { onClick(ChapterPretranslateAction.START) },
                onClick = { onClick(ChapterPretranslateAction.START) },
            )
            .secondaryItemAlpha(),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = MaterialSymbols.Rounded.SortByAlpha,
            contentDescription = stringResource(MR.strings.action_pretranslate_chapters),
            modifier = Modifier.size(IdleIconSize),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun QueuedPretranslateIndicator(
    enabled: Boolean,
    onClick: (ChapterPretranslateAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    val stroke = Stroke(
        width = with(LocalDensity.current) { IndicatorStrokeWidth.toPx() },
        cap = StrokeCap.Round,
    )
    Box(
        modifier = modifier
            .size(IconButtonTokens.StateLayerSize)
            .indicatorClickable(
                enabled = enabled,
                hapticFeedback = LocalHapticFeedback.current,
                onLongClick = { onClick(ChapterPretranslateAction.CANCEL) },
                onClick = { onClick(ChapterPretranslateAction.CANCEL) },
            ),
        contentAlignment = Alignment.Center,
    ) {
        CircularWavyProgressIndicator(
            modifier = IndicatorModifier,
            color = color,
            trackColor = Color.Transparent,
            stroke = stroke,
            trackStroke = stroke,
            amplitude = 0f,
            wavelength = IndicatorWavelength,
        )
        Icon(
            imageVector = MaterialSymbols.Rounded.Close,
            contentDescription = stringResource(MR.strings.action_cancel),
            modifier = Modifier.size(CenterCancelIconSize),
            tint = color,
        )
    }
}

@Composable
private fun RunningPretranslateIndicator(
    enabled: Boolean,
    state: ChapterPretranslateState.Running,
    onClick: (ChapterPretranslateAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val color = MaterialTheme.colorScheme.primary
    val trackColor = color.copy(alpha = TRACK_ALPHA)
    val stroke = Stroke(
        width = with(LocalDensity.current) { IndicatorStrokeWidth.toPx() },
        cap = StrokeCap.Round,
    )
    val fraction = state.progressFraction

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (state.totalPages > 0) {
            Text(
                text = "${state.completedPages}/${state.totalPages}",
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                color = color,
                maxLines = 1,
                modifier = Modifier.padding(start = 2.dp),
            )
        }
        Box(
            modifier = Modifier
                .size(IconButtonTokens.StateLayerSize)
                .indicatorClickable(
                    enabled = enabled,
                    hapticFeedback = LocalHapticFeedback.current,
                    onLongClick = { onClick(ChapterPretranslateAction.CANCEL) },
                    onClick = { onClick(ChapterPretranslateAction.CANCEL) },
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (fraction == null || state.completedPages == 0) {
                CircularWavyProgressIndicator(
                    modifier = IndicatorModifier,
                    color = color,
                    trackColor = Color.Transparent,
                    stroke = stroke,
                    trackStroke = stroke,
                    amplitude = INDICATOR_AMPLITUDE,
                    wavelength = IndicatorWavelength,
                )
            } else {
                val animatedProgress by animateFloatAsState(
                    targetValue = fraction,
                    animationSpec = WavyProgressIndicatorDefaults.ProgressAnimationSpec,
                    label = "pretranslate_progress",
                )
                CircularWavyProgressIndicator(
                    progress = { animatedProgress },
                    modifier = IndicatorModifier,
                    color = color,
                    trackColor = trackColor,
                    stroke = stroke,
                    trackStroke = stroke,
                    amplitude = { WavyProgressIndicatorDefaults.indicatorAmplitude(it) * INDICATOR_AMPLITUDE },
                    wavelength = IndicatorWavelength,
                )
            }
            Icon(
                imageVector = MaterialSymbols.Rounded.Close,
                contentDescription = stringResource(MR.strings.action_cancel),
                modifier = Modifier.size(CenterCancelIconSize),
                tint = color,
            )
        }
    }
}

@Composable
private fun CompletedPretranslateIndicator(
    enabled: Boolean,
    onClick: (ChapterPretranslateAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    var isMenuExpanded by remember { mutableStateOf(false) }
    Box(
        modifier = modifier
            .size(IconButtonTokens.StateLayerSize)
            .indicatorClickable(
                enabled = enabled,
                hapticFeedback = LocalHapticFeedback.current,
                onLongClick = { isMenuExpanded = true },
                onClick = { isMenuExpanded = true },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = MaterialSymbols.Rounded.Verified,
            contentDescription = stringResource(MR.strings.chapter_pretranslated_content_desc),
            modifier = Modifier.size(CompletedIconSize),
            tint = MaterialTheme.colorScheme.primary,
        )
        DropdownMenu(expanded = isMenuExpanded, onDismissRequest = { isMenuExpanded = false }) {
            DropdownMenuItem(
                text = { Text(text = stringResource(MR.strings.action_re_pretranslate_chapter)) },
                onClick = {
                    onClick(ChapterPretranslateAction.START)
                    isMenuExpanded = false
                },
            )
        }
    }
}

private fun Modifier.indicatorClickable(
    enabled: Boolean,
    hapticFeedback: HapticFeedback,
    onLongClick: () -> Unit,
    onClick: () -> Unit,
) = this.combinedClickable(
    enabled = enabled,
    onLongClick = {
        onLongClick()
        hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress)
    },
    onClick = onClick,
    role = Role.Button,
    interactionSource = null,
    indication = ripple(
        bounded = false,
        radius = IconButtonTokens.StateLayerSize / 2,
    ),
)

private val IndicatorSize = 26.dp
private val IdleIconSize = 20.dp
private val CompletedIconSize = 23.dp
private val CenterCancelIconSize = 13.dp
private val IndicatorPadding = 1.dp
private val IndicatorWavelength = 7.dp
private const val INDICATOR_AMPLITUDE = 0.6f
private const val TRACK_ALPHA = 0.25f
private val IndicatorStrokeWidth = 2.dp

private val IndicatorModifier = Modifier
    .size(IndicatorSize)
    .padding(IndicatorPadding)
