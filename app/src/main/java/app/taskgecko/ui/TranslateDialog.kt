package app.taskgecko.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.clip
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
private const val PROVIDER_FIREFOX = OnlineTranslation.PROVIDER_ON_DEVICE

private data class TranslateLanguage(val code: String, val label: String)

private data class ServiceChoice(val id: String, val label: String)

private val remoteFromLanguages: List<TranslateLanguage> =
    OnlineTranslation.fromLanguages.map { TranslateLanguage(it.code, it.label) }

private val remoteToLanguages: List<TranslateLanguage> =
    OnlineTranslation.toLanguages.map { TranslateLanguage(it.code, it.label) }

private fun findLanguage(list: List<TranslateLanguage>, code: String?): TranslateLanguage? {
    if (code.isNullOrBlank()) return null
    val wanted = code.lowercase()
    return list.firstOrNull { it.code.equals(wanted, ignoreCase = true) }
        ?: list.firstOrNull { it.code.substringBefore('-').equals(wanted.substringBefore('-'), ignoreCase = true) }
}

private fun languageName(list: List<TranslateLanguage>, code: String): String =
    findLanguage(list, code)?.label ?: code

private fun validProvider(id: String?): String =
    if (id == PROVIDER_FIREFOX || OnlineTranslation.providers.any { it.id == id }) {
        id ?: OnlineTranslation.Provider.GOOGLE.id
    } else {
        OnlineTranslation.Provider.GOOGLE.id
    }

private fun serviceLabel(id: String): String =
    if (id == PROVIDER_FIREFOX) "On-device (Firefox)" else OnlineTranslation.provider(id).label

/**
 * Translation settings. Google is the default online service; Microsoft, MyMemory and Mozhi are
 * also available without an API key, and on-device Firefox translation can still be picked here.
 * When an online service is used, the page's visible text is sent only after the user taps
 * Translate.
 */
@Composable
internal fun TranslateDialog(browser: BrowserController, prefs: AppPrefs, onClose: () -> Unit) {
    val tab = browser.current
    var providerId by remember { mutableStateOf(validProvider(prefs.translateProvider)) }
    val online = providerId != PROVIDER_FIREFOX
    val provider = OnlineTranslation.provider(providerId)
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf("") }
    var loadTry by remember { mutableStateOf(0) }
    var fromLanguages by remember { mutableStateOf<List<TranslateLanguage>>(emptyList()) }
    var toLanguages by remember { mutableStateOf<List<TranslateLanguage>>(emptyList()) }
    var fromCode by remember { mutableStateOf("") }
    var toCode by remember { mutableStateOf("") }
    var msKey by remember { mutableStateOf(prefs.translateMicrosoftKey) }
    var msRegion by remember { mutableStateOf(prefs.translateMicrosoftRegion) }

    // Online service languages are built in and show at once; only the on-device engine needs
    // a check and a list of installed-supported languages from Firefox.
    LaunchedEffect(providerId, loadTry) {
        loadError = ""
        if (providerId != PROVIDER_FIREFOX) {
            fromLanguages = remoteFromLanguages
            toLanguages = remoteToLanguages
            loading = false
            return@LaunchedEffect
        }
        loading = true
        fromLanguages = emptyList()
        toLanguages = emptyList()
        val supported = try {
            TranslationsController.RuntimeTranslation.isTranslationsEngineSupported()
                .awaitSettled(ENGINE_CHECK_TIMEOUT_MS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            GeckoSettled.Failed(e)
        }
        val available = when (supported) {
            is GeckoSettled.Value -> supported.value == true
            is GeckoSettled.Failed, GeckoSettled.Timeout -> false
        }
        if (!available) {
            loading = false
            loadError = "On-device translation is not available on this phone. Choose an online service above."
            return@LaunchedEffect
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
                if (froms.isEmpty() || tos.isEmpty()) {
                    loading = false
                    loadError = "Could not load the on-device translation languages. Choose an online service above."
                } else {
                    fromLanguages = froms
                    toLanguages = tos
                    loading = false
                }
            }
            is GeckoSettled.Failed, GeckoSettled.Timeout -> {
                loading = false
                loadError = "Could not load the on-device translation languages. Check your connection or choose an online service above."
            }
        }
    }

    // Pick sensible defaults: the language shown on the page, and the user's preferred target.
    LaunchedEffect(providerId, fromLanguages, toLanguages, tab.translationFrom, tab.translationTo, tab.translationDetected) {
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
        prefs.chooseTranslateProvider(providerId)
        if (online) {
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
                ProviderPicker(
                    selectedId = providerId,
                    enabled = !tab.translationBusy,
                    onSelect = {
                        providerId = it
                        prefs.chooseTranslateProvider(it)
                        loadError = ""
                    },
                )

                Text(
                    if (online) {
                        "Online translation with " + provider.label + ". When you tap Translate, the " +
                            "page's visible text is sent to " + provider.label + " and the translated text " +
                            "is shown on the page. Nothing is sent before you tap Translate."
                    } else {
                        "On-device translation by Firefox (Bergamot). The page text is not sent to Google " +
                            "or another translation service; a missing language model is downloaded once from Mozilla."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (online && provider.keyOptional) {
                    OutlinedTextField(
                        value = msKey,
                        onValueChange = {
                            msKey = it
                            prefs.chooseTranslateMicrosoftKey(it)
                        },
                        label = { Text("Microsoft key (optional)") },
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
                        "Microsoft works without a key through the same free endpoint as the Edge " +
                            "browser. If that is unavailable, paste a free Azure Translator key (F0 tier).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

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
                    TextButton(onClick = { loadTry++ }) { Text("Try again") }
                } else {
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
                        onClick = {
                            startTranslation()
                            onClose()
                        },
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
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } },
    )
}

/**
 * The compact translate prompt at the top of the page. Like the password-save banner it leaves the
 * page usable, and has just two buttons: settings (service, languages, options) and translate
 * (translate the page with the current choices).
 */
@Composable
internal fun TranslatePromptBar(browser: BrowserController, prefs: AppPrefs) {
    if (!browser.translatePromptOpen) return
    val tab = browser.current
    if (tab.isHome || browser.pageError != null) {
        LaunchedEffect(tab.isHome, browser.pageError) { browser.closeTranslatePrompt() }
        return
    }
    var settingsOpen by remember { mutableStateOf(false) }
    // Close the prompt after a translation that started from here succeeds, so the page is clear.
    var sawBusy by remember { mutableStateOf(false) }
    LaunchedEffect(tab.translationBusy, tab.translationActive, tab.translationError) {
        if (tab.translationBusy) {
            sawBusy = true
        } else if (sawBusy) {
            sawBusy = false
            if (tab.translationActive && tab.translationError.isBlank()) browser.closeTranslatePrompt()
        }
    }
    BackHandler(enabled = !settingsOpen) { browser.closeTranslatePrompt() }
    val cs = MaterialTheme.colorScheme
    val providerId = validProvider(prefs.translateProvider)
    val onDevice = providerId == PROVIDER_FIREFOX
    val wantedTarget = tab.translationTo.ifBlank {
        prefs.translateTarget.ifBlank { Locale.getDefault().language }
    }
    val targetCode = findLanguage(remoteToLanguages, wantedTarget)?.code ?: "en"
    val targetLabel = languageName(remoteToLanguages, targetCode)
    val knownFrom = tab.translationFrom.ifBlank { tab.translationDetected }
    val sourceLabel = if (knownFrom.isBlank()) "Detected" else languageName(remoteFromLanguages, knownFrom)
    val providerLabel = serviceLabel(providerId)

    fun translateNow() {
        if (tab.translationBusy) return
        val to = targetCode
        if (onDevice) {
            val from = findLanguage(remoteFromLanguages, knownFrom)?.code ?: knownFrom
            if (from.isBlank() || from == to) {
                settingsOpen = true
                return
            }
            prefs.chooseTranslateTarget(to)
            prefs.chooseTranslateProvider(providerId)
            tab.translatePage(from, to)
            return
        }
        val from = if (knownFrom.isBlank()) {
            "auto"
        } else {
            findLanguage(remoteFromLanguages, knownFrom)?.code ?: "auto"
        }
        if (from != "auto" && from == to) {
            settingsOpen = true
            return
        }
        prefs.chooseTranslateTarget(to)
        prefs.chooseTranslateProvider(providerId)
        tab.translatePageOnline(
            from,
            to,
            providerId,
            prefs.translateMicrosoftKey,
            prefs.translateMicrosoftRegion,
        )
    }

    Box(Modifier.fillMaxSize().padding(10.dp), contentAlignment = Alignment.TopCenter) {
        Surface(
            Modifier.fillMaxWidth().blockPointerLeaks(),
            shape = RoundedCornerShape(22.dp),
            color = cs.surfaceContainerHigh,
            tonalElevation = 6.dp,
            shadowElevation = 10.dp,
        ) {
            Row(
                Modifier.padding(start = 14.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier.size(38.dp).clip(CircleShape).background(cs.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    AppIcon("translate", size = 19.dp, tint = cs.onPrimaryContainer, fallback = "\ud83c\udf10")
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        when {
                            tab.translationBusy -> "Translating page..."
                            tab.translationActive -> "Translated to " + targetLabel
                            else -> "Translate this page?"
                        },
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        providerLabel + " \u00b7 " + sourceLabel + " \u2192 " + targetLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (tab.translationError.isNotBlank()) {
                        Text(
                            tab.translationError,
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.error,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Box(
                    Modifier.size(40.dp).clip(CircleShape).clickable { settingsOpen = true },
                    contentAlignment = Alignment.Center,
                ) {
                    AppIcon(
                        "setting",
                        size = 20.dp,
                        tint = cs.onSurfaceVariant,
                        fallback = "\u2699\ufe0f",
                        contentDescription = "Translation settings",
                    )
                }
                Box(
                    Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(if (tab.translationBusy) cs.surfaceVariant else cs.primaryContainer)
                        .clickable(enabled = !tab.translationBusy) { translateNow() },
                    contentAlignment = Alignment.Center,
                ) {
                    if (tab.translationBusy) {
                        WorkingSpinner(color = cs.primary, size = 18.dp, strokeWidth = 2.dp)
                    } else {
                        AppIcon(
                            "translate",
                            size = 20.dp,
                            tint = cs.onPrimaryContainer,
                            fallback = "\ud83c\udf10",
                            contentDescription = "Translate page",
                        )
                    }
                }
            }
        }
    }

    if (settingsOpen) TranslateDialog(browser, prefs) { settingsOpen = false }
}

@Composable
private fun ProviderPicker(
    selectedId: String,
    enabled: Boolean,
    onSelect: (String) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val options = OnlineTranslation.providers.map { ServiceChoice(it.id, it.label) } +
        ServiceChoice(PROVIDER_FIREFOX, "On-device (Firefox)")
    val selected = options.firstOrNull { it.id == selectedId } ?: options.first()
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
