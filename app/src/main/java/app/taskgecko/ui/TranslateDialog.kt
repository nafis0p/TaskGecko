package app.taskgecko.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.taskgecko.browser.BrowserController
import app.taskgecko.browser.GeckoSettled
import app.taskgecko.browser.OnlineTranslation
import app.taskgecko.browser.awaitSettled
import app.taskgecko.data.AppPrefs
import kotlinx.coroutines.CancellationException
import org.mozilla.geckoview.TranslationsController
import java.util.Locale

private const val ENGINE_CHECK_TIMEOUT_MS = 15_000L
private const val LANGUAGE_LOAD_TIMEOUT_MS = 30_000L

private data class TranslateLanguage(val code: String, val label: String)

private fun findLanguage(list: List<TranslateLanguage>, code: String?): TranslateLanguage? {
    if (code.isNullOrBlank()) return null
    val wanted = code.lowercase()
    return list.firstOrNull { it.code.equals(wanted, ignoreCase = true) }
        ?: list.firstOrNull { it.code.substringBefore('-').equals(wanted.substringBefore('-'), ignoreCase = true) }
}

private fun languageName(list: List<TranslateLanguage>, code: String): String =
    findLanguage(list, code)?.label ?: code

/**
 * Translate the page. Firefox Translations (Mozilla Bergamot) runs on the phone when supported;
 * on devices where its engine is unavailable (or the user chooses online translation), an explicit
 * remote service translates the visible page text only after the user taps Translate.
 */
@Composable
internal fun TranslateDialog(browser: BrowserController, prefs: AppPrefs, onClose: () -> Unit) {
    val tab = browser.current
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf("") }
    var loadTry by remember { mutableStateOf(0) }
    var online by remember { mutableStateOf(false) }
    var fromLanguages by remember { mutableStateOf<List<TranslateLanguage>>(emptyList()) }
    var toLanguages by remember { mutableStateOf<List<TranslateLanguage>>(emptyList()) }
    var fromCode by remember { mutableStateOf("") }
    var toCode by remember { mutableStateOf("") }
    var providerId by remember { mutableStateOf(OnlineTranslation.provider(prefs.translateProvider).id) }
    var msKey by remember { mutableStateOf(prefs.translateMicrosoftKey) }
    var msRegion by remember { mutableStateOf(prefs.translateMicrosoftRegion) }
    val provider = OnlineTranslation.provider(providerId)

    fun useOnlineFallback() {
        online = true
        loading = false
        loadError = ""
        fromLanguages = OnlineTranslation.fromLanguages.map { TranslateLanguage(it.code, it.label) }
        toLanguages = OnlineTranslation.toLanguages.map { TranslateLanguage(it.code, it.label) }
    }

    LaunchedEffect(loadTry) {
        loading = true
        loadError = ""
        online = false
        val supported = try {
            TranslationsController.RuntimeTranslation.isTranslationsEngineSupported()
                .awaitSettled(ENGINE_CHECK_TIMEOUT_MS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            GeckoSettled.Failed(e)
        }
        when (supported) {
            is GeckoSettled.Value -> {
                if (supported.value != true) {
                    useOnlineFallback()
                    return@LaunchedEffect
                }
            }
            is GeckoSettled.Failed, GeckoSettled.Timeout -> {
                useOnlineFallback()
                return@LaunchedEffect
            }
        }

        val languages = try {
            TranslationsController.RuntimeTranslation.listSupportedLanguages()
                .awaitSettled(LANGUAGE_LOAD_TIMEOUT_MS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            GeckoSettled.Failed(e)
        }
        when (languages) {
            is GeckoSettled.Value -> {
                val froms = languages.value?.fromLanguages.orEmpty()
                    .map { TranslateLanguage(it.code, it.localizedDisplayName ?: it.code) }
                val tos = languages.value?.toLanguages.orEmpty()
                    .map { TranslateLanguage(it.code, it.localizedDisplayName ?: it.code) }
                fromLanguages = froms
                toLanguages = tos
                loading = false
                if (froms.isEmpty() || tos.isEmpty()) {
                    useOnlineFallback()
                }
            }
            is GeckoSettled.Failed, GeckoSettled.Timeout -> {
                useOnlineFallback()
            }
        }
    }

    // Pick sensible defaults: the language shown on the page, and the user's preferred target.
    LaunchedEffect(fromLanguages, toLanguages, tab.translationFrom, tab.translationTo, tab.translationDetected) {
        if (fromLanguages.isNotEmpty() && fromLanguages.none { it.code == fromCode }) {
            val wantedFrom = tab.translationFrom.ifBlank { tab.translationDetected }
            fromCode = if (online) {
                findLanguage(fromLanguages, wantedFrom)?.code ?: "auto"
            } else {
                findLanguage(fromLanguages, wantedFrom)?.code ?: fromLanguages.first().code
            }
        }
        if (toLanguages.isNotEmpty() && toLanguages.none { it.code == toCode }) {
            val wantedTo = tab.translationTo.ifBlank {
                prefs.translateTarget.ifBlank { Locale.getDefault().language }
            }
            val preferred = findLanguage(toLanguages, wantedTo)
            val fallback = findLanguage(toLanguages, "en")
            toCode = preferred?.code
                ?: fallback?.code
                ?: toLanguages.firstOrNull { it.code != fromCode }?.code
                ?: toLanguages.first().code
        }
    }

    fun startTranslation() {
        if (fromCode.isBlank() || toCode.isBlank() || fromCode == toCode) return
        prefs.chooseTranslateTarget(toCode)
        if (online) {
            prefs.chooseTranslateProvider(providerId)
            prefs.chooseTranslateMicrosoftKey(msKey)
            prefs.chooseTranslateMicrosoftRegion(msRegion)
            tab.translatePageOnline(fromCode, toCode, providerId, msKey, msRegion)
        } else {
            tab.translatePage(fromCode, toCode)
        }
    }

    AlertDialog(
        onDismissRequest = onClose,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppIcon("translate", size = 24.dp, tint = MaterialTheme.colorScheme.primary, fallback = "\ud83c\udf10")
                Spacer(Modifier.width(10.dp))
                Text("Translate page")
            }
        },
        text = {
            Column(
                Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    if (online) {
                        "Online translation. When you tap Translate, the page's visible text is sent to " +
                            provider.label + " and the translated text is shown on the page. Nothing is " +
                            "sent before you tap Translate."
                    } else {
                        "On-device translation by Firefox (Bergamot). The page text is not sent to Google " +
                            "or another translation service; a missing language model is downloaded once from Mozilla."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (tab.translationDetected.isNotBlank()) {
                    Text(
                        "Detected page language: " + languageName(fromLanguages, tab.translationDetected),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (loading) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        WorkingSpinner(color = MaterialTheme.colorScheme.primary, size = 22.dp, strokeWidth = 2.5.dp)
                        Spacer(Modifier.width(10.dp))
                        Text("Loading languages...", style = MaterialTheme.typography.bodyMedium)
                    }
                } else if (loadError.isNotBlank()) {
                    Text(
                        loadError,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                    TextButton(onClick = { useOnlineFallback() }) { Text("Use online translation") }
                    TextButton(onClick = { loadTry++ }) { Text("Try again") }
                } else {
                    if (online) {
                        ProviderPicker(
                            selectedId = providerId,
                            enabled = !tab.translationBusy,
                            onSelect = {
                                providerId = it
                                prefs.chooseTranslateProvider(it)
                            },
                        )
                        if (provider.needsKey) {
                            OutlinedTextField(
                                value = msKey,
                                onValueChange = {
                                    msKey = it
                                    prefs.chooseTranslateMicrosoftKey(it)
                                },
                                label = { Text("Microsoft Translator key") },
                                singleLine = true,
                                enabled = !tab.translationBusy,
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = msRegion,
                                onValueChange = {
                                    msRegion = it
                                    prefs.chooseTranslateMicrosoftRegion(it)
                                },
                                label = { Text("Region (optional)") },
                                singleLine = true,
                                enabled = !tab.translationBusy,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Text(
                                "Microsoft Translator uses the free F0 tier of Azure AI Translator " +
                                    "(no charge, 2 million characters a month). Enter its key from the Azure portal.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    LanguagePicker(
                        label = "From",
                        selectedCode = fromCode,
                        options = fromLanguages,
                        enabled = !tab.translationBusy,
                        onSelect = { fromCode = it },
                    )
                    LanguagePicker(
                        label = "To",
                        selectedCode = toCode,
                        options = toLanguages,
                        enabled = !tab.translationBusy,
                        onSelect = { toCode = it },
                    )

                    if (fromCode == toCode && fromCode.isNotBlank()) {
                        Text(
                            "Choose a different language to translate into.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }

                    if (tab.translationBusy) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            WorkingSpinner(color = MaterialTheme.colorScheme.primary, size = 22.dp, strokeWidth = 2.5.dp)
                            Spacer(Modifier.width(10.dp))
                            Text(
                                if (online) "Translating with " + provider.label + "..." else
                                    "Translating... the first use downloads the language model.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }

                    if (tab.translationError.isNotBlank()) {
                        Text(
                            tab.translationError,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }

                    if (tab.translationActive) {
                        Text(
                            "Translated from " + languageName(fromLanguages, tab.translationFrom) +
                                " to " + languageName(toLanguages, tab.translationTo) + ".",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        OutlinedButton(
                            onClick = { tab.restoreOriginalPage() },
                            enabled = !tab.translationBusy,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            AppIcon("refresh", size = 18.dp, fallback = "\u21bb")
                            Spacer(Modifier.width(8.dp))
                            Text("Show original page")
                        }
                    }

                    Button(
                        onClick = { startTranslation() },
                        enabled = !tab.translationBusy && fromCode.isNotBlank() && toCode.isNotBlank() && fromCode != toCode,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        AppIcon("translate", size = 18.dp, fallback = "\ud83c\udf10")
                        Spacer(Modifier.width(8.dp))
                        Text(
                            when {
                                tab.translationBusy -> "Translating..."
                                tab.translationActive -> "Translate to this language"
                                tab.translationError.isNotBlank() -> "Try again"
                                else -> "Translate"
                            },
                        )
                    }
                    if (!online) {
                        TextButton(
                            onClick = { useOnlineFallback() },
                            enabled = !tab.translationBusy,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Use online translation (Google, Microsoft, others)")
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } },
    )
}

@Composable
private fun ProviderPicker(
    selectedId: String,
    enabled: Boolean,
    onSelect: (String) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val options = OnlineTranslation.providers
    val selected = OnlineTranslation.provider(selectedId)
    Box(Modifier.fillMaxWidth()) {
        OutlinedButton(
            onClick = { open = true },
            enabled = enabled,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.weight(1f).padding(vertical = 2.dp)) {
                Text(
                    "Service",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    selected.label,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(8.dp))
            AppIcon("chevron-down", size = 18.dp, fallback = "\u25be")
        }
        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            modifier = Modifier.heightIn(max = 320.dp),
        ) {
            for (option in options) {
                DropdownMenuItem(
                    text = { Text(option.label) },
                    onClick = {
                        open = false
                        onSelect(option.id)
                    },
                )
            }
        }
    }
}

@Composable
private fun LanguagePicker(
    label: String,
    selectedCode: String,
    options: List<TranslateLanguage>,
    enabled: Boolean,
    onSelect: (String) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val selectedLabel = findLanguage(options, selectedCode)?.label ?: selectedCode.ifBlank { "Choose" }
    Box(Modifier.fillMaxWidth()) {
        OutlinedButton(
            onClick = { open = true },
            enabled = enabled,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.weight(1f).padding(vertical = 2.dp)) {
                Text(
                    label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    selectedLabel,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(8.dp))
            AppIcon("chevron-down", size = 18.dp, fallback = "\u25be")
        }
        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            modifier = Modifier.heightIn(max = 320.dp),
        ) {
            for (language in options) {
                DropdownMenuItem(
                    text = { Text(language.label) },
                    onClick = {
                        open = false
                        onSelect(language.code)
                    },
                )
            }
        }
    }
}
