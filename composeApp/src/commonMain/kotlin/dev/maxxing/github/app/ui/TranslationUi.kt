package dev.maxxing.github.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Languages
import com.composables.icons.lucide.Lucide
import dev.maxxing.github.app.AppContainer
import dev.maxxing.github.ui.i18n.appStrings
import kotlinx.coroutines.launch

@Stable
internal class ContentTranslationState(
    val enabled: Boolean,
    val isTranslating: Boolean,
    val showTranslated: Boolean,
    val translatedText: String?,
    val onToggle: () -> Unit
) {
    fun displayText(original: String): String =
        if (showTranslated && !translatedText.isNullOrBlank()) translatedText else original
}

/**
 * Manages on-demand local PLaMo-Translate state for a single text/Markdown block.
 * Resets automatically when [sourceText] or the active translation settings change.
 */
@Composable
internal fun rememberContentTranslationState(
    container: AppContainer,
    sourceText: String,
    onMessage: (String) -> Unit
): ContentTranslationState {
    val prefs by container.sessionManager.translationPreferences.collectAsState()
    val strings = appStrings()
    val scope = rememberCoroutineScope()

    var translated by remember(sourceText, prefs.backend, prefs.baseUrl, prefs.modelName, prefs.targetLanguage) {
        mutableStateOf<String?>(null)
    }
    var showTranslated by remember(sourceText, prefs.backend, prefs.baseUrl, prefs.modelName, prefs.targetLanguage) {
        mutableStateOf(false)
    }
    var isTranslating by remember(sourceText, prefs.backend, prefs.baseUrl, prefs.modelName, prefs.targetLanguage) {
        mutableStateOf(false)
    }

    val toggle: () -> Unit = {
        if (!isTranslating && sourceText.isNotBlank()) {
            if (showTranslated) {
                showTranslated = false
            } else if (translated != null) {
                showTranslated = true
            } else {
                isTranslating = true
                scope.launch {
                    container.translationService.translateMarkdown(
                        content = sourceText,
                        prefs = prefs,
                        onPartialResult = { partial ->
                            translated = partial
                            showTranslated = true
                        }
                    )
                        .onSuccess { result ->
                            translated = result
                            showTranslated = true
                        }
                        .onFailure { err ->
                            onMessage(strings.errorMessage(err, strings.translationFailed))
                        }
                    isTranslating = false
                }
            }
        }
    }

    return ContentTranslationState(
        enabled = prefs.enabled && sourceText.isNotBlank(),
        isTranslating = isTranslating,
        showTranslated = showTranslated,
        translatedText = translated,
        onToggle = toggle
    )
}

@Composable
internal fun TranslateToggleButton(
    state: ContentTranslationState,
    modifier: Modifier = Modifier
) {
    if (!state.enabled) return
    val strings = appStrings()
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        TextButton(
            onClick = state.onToggle,
            enabled = !state.isTranslating,
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
            modifier = Modifier.height(30.dp)
        ) {
            if (state.isTranslating) {
                CircularProgressIndicator(
                    modifier = Modifier.size(13.dp),
                    strokeWidth = 1.8.dp
                )
            } else {
                Icon(
                    Lucide.Languages,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp)
                )
            }
            Spacer(Modifier.width(4.dp))
            Text(
                text = when {
                    state.isTranslating -> strings.translatingAction
                    state.showTranslated -> strings.showOriginalAction
                    else -> strings.translateAction
                },
                style = MaterialTheme.typography.labelMedium
            )
        }
        if (state.showTranslated && !state.isTranslating) {
            Text(
                text = strings.translatedBadge,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
