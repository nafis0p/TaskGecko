package app.taskgecko.ui

import android.text.Html
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.taskgecko.browser.Amo
import app.taskgecko.browser.AmoAddon
import app.taskgecko.browser.BrowserController
import app.taskgecko.browser.ExtItem
import app.taskgecko.browser.OfficialPlugin
import app.taskgecko.browser.OfficialPlugins
import kotlinx.coroutines.delay
import org.mozilla.geckoview.GeckoView
import java.util.Locale
import kotlin.math.roundToInt

private fun usersText(n: Long): String = when {
    n >= 1_000_000L -> String.format(java.util.Locale.US, "%.1fM users", n / 1_000_000.0)
    n >= 1_000L -> (n / 1_000L).toString() + "k users"
    n > 0L -> n.toString() + " users"
    else -> ""
}

/** A permission in plain words. */
private fun describePermission(p: String): String = when (p) {
    "webRequest" -> "See the requests that pages make"
    "webRequestBlocking" -> "Block or change the requests that pages make"
    "declarativeNetRequest", "declarativeNetRequestWithHostAccess" -> "Block requests with rules"
    "tabs" -> "See the addresses and titles of your tabs"
    "activeTab" -> "Use the page you are on when you tap it"
    "storage", "unlimitedStorage" -> "Keep its own data on your device"
    "cookies" -> "Read and change cookies"
    "history" -> "Read your browsing history"
    "bookmarks" -> "Read and change your bookmarks"
    "downloads" -> "Download files"
    "notifications" -> "Show notifications"
    "contextMenus" -> "Add entries to the long-press menu"
    "clipboardRead" -> "Read what you copied"
    "clipboardWrite" -> "Copy text for you"
    "webNavigation" -> "See how you move between pages"
    "management" -> "Manage other add-ons"
    "proxy" -> "Control how the browser connects"
    "privacy" -> "Change privacy settings"
    "nativeMessaging" -> "Talk to other apps on your device"
    "scripting" -> "Run scripts in pages"
    "alarms" -> "Run in the background on a timer"
    else -> p
}

private fun describeOrigin(o: String): String =
    if (o == "<all_urls>" || o == "*://*/*" || o == "http://*/*" || o == "https://*/*") {
        "Read and change your data on all websites"
    } else {
        "Read and change your data on " + o.substringAfter("://").substringBefore('/').removePrefix("*.")
    }

private fun cleanAddonHtml(raw: String): String =
    runCatching { Html.fromHtml(raw, Html.FROM_HTML_MODE_LEGACY).toString() }
        .getOrDefault(raw)
        .replace(Regex("\\n{3,}"), "\n\n")
        .trim()

private fun slugFromAmoUrl(url: String?): String? {
    if (url.isNullOrBlank()) return null
    return url.substringBefore('?').trimEnd('/').substringAfterLast('/')
        .takeIf { it.isNotBlank() && it != "addon" }
}

@Composable
private fun AddonRemoteImage(
    url: String,
    contentDescription: String?,
    modifier: Modifier = Modifier,
) {
    val bitmap by produceState<ImageBitmap?>(initialValue = null, key1 = url) {
        value = Amo.loadImage(url)?.asImageBitmap()
    }
    val cs = MaterialTheme.colorScheme
    val loaded = bitmap
    if (loaded != null) {
        Image(
            bitmap = loaded,
            contentDescription = contentDescription,
            contentScale = ContentScale.Crop,
            modifier = modifier,
        )
    } else {
        Box(modifier.background(cs.surfaceContainerHigh))
    }
}

/** Ratings, full description and preview screenshots from Mozilla's add-on site. */
@Composable
private fun AddonAmoDetails(
    addon: AmoAddon?,
    loading: Boolean,
    failed: Boolean,
    fallbackDescription: String,
    fallbackSummary: String = "",
) {
    val cs = MaterialTheme.colorScheme
    if (loading) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(8.dp))
            Text(
                "Loading description, previews and ratings...",
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant,
            )
        }
    }
    if (addon != null) {
        if (addon.rating > 0.0 || addon.ratingCount > 0) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val stars = addon.rating.roundToInt().coerceIn(0, 5)
                for (i in 1..5) {
                    AppIcon(
                        if (i <= stars) "star_filled" else "star",
                        size = 16.dp,
                        tint = if (i <= stars) cs.primary else cs.outline,
                        fallback = if (i <= stars) "\u2605" else "\u2606",
                    )
                }
                Spacer(Modifier.width(6.dp))
                Text(
                    String.format(Locale.US, "%.1f", addon.rating),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    "(" + String.format(Locale.US, "%,d", addon.ratingCount) + " ratings)",
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                )
            }
        }
        val meta = listOf(
            if (addon.users > 0L) usersText(addon.users) else "",
            if (addon.authors.isNotBlank()) "by " + addon.authors else "",
        ).filter { it.isNotBlank() }.joinToString("  \u00b7  ")
        if (meta.isNotBlank()) {
            Text(meta, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
        }
        val summary = cleanAddonHtml(addon.summary.ifBlank { fallbackSummary })
        val description = cleanAddonHtml(addon.description.ifBlank { fallbackDescription })
        if (summary.isNotBlank() && summary != description) {
            Text(summary, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
        }
        if (description.isNotBlank()) {
            Text(description, style = MaterialTheme.typography.bodySmall)
        }
        if (addon.previews.isNotEmpty()) {
            Text(
                "Previews",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(top = 4.dp),
            )
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                for (preview in addon.previews.take(12)) {
                    Column(Modifier.width(220.dp)) {
                        AddonRemoteImage(
                            preview.thumbnailUrl.ifBlank { preview.imageUrl },
                            preview.caption.ifBlank { "Extension preview" },
                            Modifier.fillMaxWidth().height(145.dp).clip(RoundedCornerShape(10.dp)),
                        )
                        if (preview.caption.isNotBlank()) {
                            Text(
                                cleanAddonHtml(preview.caption),
                                style = MaterialTheme.typography.labelSmall,
                                color = cs.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                    }
                }
            }
        }
    } else {
        val fallback = cleanAddonHtml(fallbackDescription.ifBlank { fallbackSummary })
        if (fallback.isNotBlank()) {
            Text(fallback, style = MaterialTheme.typography.bodySmall)
        }
        if (failed) {
            Text(
                "Could not load extra details (description, previews and ratings) from Mozilla Add-ons. " +
                    "Check your connection and try again.",
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant,
            )
        }
    }
}

/** The badge that marks a plugin made by TaskGecko in Extensions. */
@Composable
private fun OfficialBadge() {
    val cs = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(50),
        color = cs.primary.copy(alpha = 0.15f),
        contentColor = cs.primary,
    ) {
        Row(
            Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppIcon("check", size = 12.dp, fallback = "\u2713")
            Spacer(Modifier.width(3.dp))
            Text(
                "Official",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

/** A locally drawn preview for an official plugin (there is no network artwork). */
@Composable
private fun OfficialPreviewArt(plugin: OfficialPlugin, index: Int, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    Box(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .background(cs.surfaceContainerHigh)
            .padding(12.dp),
    ) {
        when {
            plugin.id.startsWith("media-player@") && index == 0 -> {
                Column(Modifier.fillMaxSize()) {
                    Box(
                        Modifier.fillMaxWidth().weight(1f).clip(RoundedCornerShape(8.dp))
                            .background(cs.inverseSurface),
                        contentAlignment = Alignment.Center,
                    ) {
                        Surface(shape = RoundedCornerShape(50), color = cs.primary) {
                            Box(Modifier.size(34.dp), contentAlignment = Alignment.Center) {
                                AppIcon("video", size = 18.dp, tint = cs.onPrimary, fallback = "\u25b6")
                            }
                        }
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = cs.inverseSurface,
                            border = BorderStroke(1.dp, cs.onPrimary.copy(alpha = 0.3f)),
                            modifier = Modifier.align(Alignment.TopEnd).padding(6.dp).size(26.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    "\u2699",
                                    color = cs.inverseOnSurface,
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("\u25b6", color = cs.primary, style = MaterialTheme.typography.labelMedium)
                        Spacer(Modifier.width(8.dp))
                        Box(
                            Modifier.weight(1f).height(4.dp).clip(RoundedCornerShape(2.dp))
                                .background(cs.primary.copy(alpha = 0.35f)),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("1:24 / 3:10", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                    }
                    Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("\ud83d\udd0a", style = MaterialTheme.typography.labelSmall)
                        Text("1\u00d7", style = MaterialTheme.typography.labelSmall, color = cs.primary)
                        Text("\u2b07", style = MaterialTheme.typography.labelSmall)
                        Text("\u21f2", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            plugin.id.startsWith("media-player@") && index == 1 -> {
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Surface(shape = RoundedCornerShape(50), color = cs.primary.copy(alpha = 0.16f)) {
                            Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) {
                                AppIcon("video", size = 18.dp, tint = cs.primary, fallback = "\u266b")
                            }
                        }
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Audio track", style = MaterialTheme.typography.labelMedium)
                            Text("0:42 / 4:05", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        val heights = listOf(10, 24, 16, 30, 18, 26, 12, 22, 15, 28, 13, 20)
                        for (h in heights) {
                            Box(
                                Modifier.width(5.dp).height(h.dp).clip(RoundedCornerShape(3.dp))
                                    .background(cs.primary.copy(alpha = 0.55f)),
                            )
                        }
                    }
                }
            }
            plugin.id.startsWith("media-player@") && index == 2 -> {
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val rows = listOf("video.mp4" to "Download", "stream.m3u8" to "Copy link", "audio.m4a" to "Download")
                    for ((name, action) in rows) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            AppIcon("video", size = 16.dp, tint = cs.primary, fallback = "\u25b6")
                            Spacer(Modifier.width(8.dp))
                            Text(name, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                            Text(action, style = MaterialTheme.typography.labelSmall, color = cs.primary)
                        }
                    }
                }
            }
            plugin.id == OfficialPlugins.RAG_ID && index == 0 -> {
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        AppIcon("sparkles", size = 16.dp, tint = cs.primary, fallback = "\u2728")
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "Ask AI \u00b7 PDF & video",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    for (row in listOf(
                        listOf("Auto", "Normal text search"),
                        listOf("Vector search RAG"),
                    )) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            for (label in row) {
                                val selected = label == "Vector search RAG"
                                Surface(
                                    shape = RoundedCornerShape(50),
                                    color = if (selected) cs.primary else cs.surface,
                                    contentColor = if (selected) cs.onPrimary else cs.onSurface,
                                    border = if (selected) null else BorderStroke(1.dp, cs.outlineVariant),
                                ) {
                                    Text(
                                        label,
                                        style = MaterialTheme.typography.labelSmall,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
            plugin.id == OfficialPlugins.RAG_ID && index == 1 -> {
                Column(
                    Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = cs.surface,
                            border = BorderStroke(1.dp, cs.outlineVariant),
                        ) {
                            Column(Modifier.padding(horizontal = 10.dp, vertical = 7.dp)) {
                                Text("PDF page 4", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                                Text("Related passage", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        Text("  \u2192  ", color = cs.primary, style = MaterialTheme.typography.labelLarge)
                        Surface(shape = RoundedCornerShape(50), color = cs.primary) {
                            Box(Modifier.size(34.dp), contentAlignment = Alignment.Center) {
                                AppIcon("sparkles", size = 18.dp, tint = cs.onPrimary, fallback = "\u2728")
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Vector search finds passages by meaning",
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                    )
                }
            }
            plugin.id == OfficialPlugins.RAG_ID && index == 2 -> {
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center) {
                    Text(
                        "Embeddings from your provider",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(8.dp))
                    for (name in listOf("OpenAI \u00b7 text-embedding-3-small", "Google \u00b7 gemini-embedding-001", "Ollama \u00b7 nomic-embed-text")) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 3.dp)) {
                            Box(Modifier.size(8.dp).clip(RoundedCornerShape(50)).background(cs.primary))
                            Spacer(Modifier.width(8.dp))
                            Text(name, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
            plugin.id == "back-to-top@taskgecko.app" -> {
                Box(Modifier.fillMaxSize()) {
                    Column(Modifier.padding(end = 46.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        repeat(4) {
                            Box(
                                Modifier.fillMaxWidth().height(10.dp).clip(RoundedCornerShape(5.dp))
                                    .background(cs.onSurface.copy(alpha = 0.14f)),
                            )
                        }
                    }
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = cs.primary,
                        modifier = Modifier.align(Alignment.BottomEnd).size(38.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            AppIcon("arrow_up_left", size = 18.dp, tint = cs.onPrimary, fallback = "\u2191")
                        }
                    }
                }
            }
            plugin.id == "dark-pages@taskgecko.app" -> {
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(
                        Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(8.dp))
                            .background(cs.surface).padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text("Light", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                        repeat(3) {
                            Box(
                                Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp))
                                    .background(cs.onSurface.copy(alpha = 0.15f)),
                            )
                        }
                    }
                    Column(
                        Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(8.dp))
                            .background(cs.inverseSurface).padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text("Dark", style = MaterialTheme.typography.labelSmall, color = cs.inverseOnSurface)
                        repeat(3) {
                            Box(
                                Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp))
                                    .background(cs.inverseOnSurface.copy(alpha = 0.24f)),
                            )
                        }
                    }
                }
            }
            else -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier.size(42.dp).clip(RoundedCornerShape(8.dp))
                                .background(cs.inverseSurface),
                        )
                        Spacer(Modifier.width(10.dp))
                        Surface(shape = RoundedCornerShape(16.dp), color = cs.primary) {
                            Text(
                                "1.5\u00d7",
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                color = cs.onPrimary,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** The shared detail body of a browser-owned official plugin. */
@Composable
private fun OfficialPluginDetailsBody(
    plugin: OfficialPlugin,
    showHeader: Boolean = true,
    showPermissions: Boolean = true,
) {
    val cs = MaterialTheme.colorScheme
    if (showHeader) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OfficialBadge()
            Spacer(Modifier.width(8.dp))
            Text(
                "Version " + plugin.version + "  \u00b7  Made by TaskGecko",
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant,
            )
        }
    }
    Text(plugin.description.ifBlank { "Optional plugin made by TaskGecko." })
    if (plugin.features.isNotEmpty()) {
        Text(
            "Features",
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(top = 4.dp),
        )
        for (feature in plugin.features) {
            Text("\u2022 " + feature, style = MaterialTheme.typography.bodySmall)
        }
    }
    if (plugin.previewCaptions.isNotEmpty()) {
        Text(
            "Previews",
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(top = 4.dp),
        )
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            plugin.previewCaptions.forEachIndexed { index, caption ->
                Column(Modifier.width(230.dp)) {
                    OfficialPreviewArt(plugin, index, Modifier.fillMaxWidth().height(132.dp))
                    Text(
                        cleanAddonHtml(caption),
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        }
    }
    if (showPermissions && plugin.permissionLabels.isNotEmpty()) {
        Text(
            "Permissions",
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(top = 4.dp),
        )
        for (line in plugin.permissionLabels) {
            Text("\u2022 " + line, style = MaterialTheme.typography.bodySmall)
        }
    }
    Text(
        "Official plugins are bundled with the app, reviewed by TaskGecko, and work offline. " +
            "They have no third-party ratings or reviews and do not come from Mozilla Add-ons.",
        style = MaterialTheme.typography.bodySmall,
        color = cs.onSurfaceVariant,
        modifier = Modifier.padding(top = 4.dp),
    )
}

/** The full detail page for an official TaskGecko plugin. */
@Composable
private fun OfficialPluginDetailsDialog(
    plugin: OfficialPlugin,
    installed: Boolean,
    busy: Boolean,
    onInstall: () -> Unit,
    onClose: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onClose,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = cs.primary.copy(alpha = 0.14f),
                    modifier = Modifier.size(40.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        AppIcon(plugin.icon, size = 22.dp, tint = cs.primary, fallback = plugin.iconFallback)
                    }
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(plugin.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(
                        "Official plugin  \u00b7  Version " + plugin.version,
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                    )
                }
            }
        },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OfficialPluginDetailsBody(plugin, showHeader = false)
            }
        },
        confirmButton = {
            if (installed) {
                OutlinedButton(onClick = {}, enabled = false) {
                    AppIcon("check", size = 18.dp, fallback = "\u2713")
                    Spacer(Modifier.width(6.dp))
                    Text("Added")
                }
            } else {
                Button(enabled = !busy, onClick = onInstall) {
                    AppIcon("download", size = 18.dp, fallback = "\u2b07")
                    Spacer(Modifier.width(6.dp))
                    Text(if (busy) "Adding..." else "Download")
                }
            }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("Close") } },
    )
}

/** One optional official plugin in Extensions: what it does, and a Download button. */
@Composable
private fun OfficialPluginRow(
    plugin: OfficialPlugin,
    installed: Boolean,
    busy: Boolean,
    onInstall: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    var info by remember { mutableStateOf(false) }
    Card(modifier.fillMaxWidth().clickable { info = true }) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = cs.primary.copy(alpha = 0.14f),
                    modifier = Modifier.size(42.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        AppIcon(
                            plugin.icon,
                            size = 22.dp,
                            tint = cs.primary,
                            fallback = plugin.iconFallback,
                        )
                    }
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            plugin.name,
                            fontWeight = FontWeight.Medium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Spacer(Modifier.width(6.dp))
                        OfficialBadge()
                    }
                    Text(
                        "Version " + plugin.version + "  \u00b7  Optional",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(8.dp))
                if (installed) {
                    OutlinedButton(onClick = {}, enabled = false) {
                        AppIcon("check", size = 18.dp, fallback = "\u2713")
                        Spacer(Modifier.width(6.dp))
                        Text("Added")
                    }
                } else {
                    Button(enabled = !busy, onClick = onInstall) {
                        AppIcon("download", size = 18.dp, fallback = "\u2b07")
                        Spacer(Modifier.width(6.dp))
                        Text("Download")
                    }
                }
            }
            if (plugin.description.isNotBlank()) {
                Text(
                    plugin.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }
    }
    if (info) {
        OfficialPluginDetailsDialog(
            plugin = plugin,
            installed = installed,
            busy = busy,
            onInstall = {
                info = false
                onInstall()
            },
            onClose = { info = false },
        )
    }
}

/** Firefox asks before an add-on is installed. This is where the user decides. */
@Composable
internal fun ExtensionPromptDialog(browser: BrowserController) {
    val p = browser.extensions.prompt ?: return
    val lines = (p.origins.map { describeOrigin(it) } + p.permissions.map { describePermission(it) }).distinct()
    AlertDialog(
        onDismissRequest = { browser.extensions.answerPrompt(false) },
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ExtensionIcon(p.icon, 32.dp)
                Spacer(Modifier.width(10.dp))
                Text(p.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (p.official) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OfficialBadge()
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "Made by TaskGecko",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (lines.isEmpty()) {
                    Text("It asks for no special permissions.")
                } else {
                    Text("It will be able to:")
                    for (l in lines) Text("\u2022 " + l, style = MaterialTheme.typography.bodyMedium)
                }
                Text(
                    "Only add extensions you trust.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { browser.extensions.answerPrompt(true) }) { Text(p.allowLabel) }
        },
        dismissButton = { TextButton(onClick = { browser.extensions.answerPrompt(false) }) { Text("Cancel") } },
    )
}

/**
 * The panel of an extension's button, full screen (for uBlock Origin: the power button for this
 * site, the blocked counters, the element picker). The page behind it is hidden meanwhile.
 */
@Composable
internal fun ExtensionPopupScreen(browser: BrowserController) {
    val popup = browser.extensions.popup ?: return
    BackHandler { browser.extensions.closePopup() }
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            // The whole header closes the panel, so the close target is large and reliable. The
            // extension page itself sits below it and cannot cover it.
            Row(
                Modifier.fillMaxWidth()
                    .clickable { browser.extensions.closePopup() }
                    .padding(horizontal = 4.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = { browser.extensions.closePopup() }) {
                    AppIcon("close", size = 16.dp, fallback = "\u2715")
                    Spacer(Modifier.width(4.dp))
                    Text("Close")
                }
                ExtensionIcon(popup.icon, 24.dp)
                Spacer(Modifier.width(8.dp))
                Text(
                    popup.name,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            key(popup.session) {
                AndroidView(
                    factory = { ctx ->
                        GeckoView(ctx).also { it.setSession(popup.session) }
                    },
                    onRelease = { runCatching { it.releaseSession() } },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

@Composable
private fun InstalledRow(item: ExtItem, browser: BrowserController, onOpenTab: () -> Unit) {
    var confirmRemove by remember { mutableStateOf(false) }
    var details by remember { mutableStateOf(false) }
    val ctx = LocalContext.current
    val action = browser.extensions.actionFor(browser.current.id, item.id)
    val actionTitle = action?.title?.trim()?.takeIf { it.isNotEmpty() }
    val privateOn = browser.extensions.allowsInPrivate(item.id)
    Card(Modifier.fillMaxWidth().clickable { details = true }) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ExtensionActionIcon(action?.icon ?: item.icon, action, 42.dp)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            item.name,
                            fontWeight = FontWeight.Medium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (item.official) {
                            Spacer(Modifier.width(6.dp))
                            OfficialBadge()
                        }
                    }
                    val meta = listOf(
                        if (item.version.isNotBlank()) "Version " + item.version else "",
                        if (item.official) "TaskGecko" else item.creator,
                    ).filter { it.isNotBlank() }.joinToString("  \u00b7  ")
                    if (meta.isNotBlank()) {
                        Text(
                            meta,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (actionTitle != null && actionTitle != item.name) {
                        Text(
                            actionTitle,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Switch(checked = item.enabled, onCheckedChange = { browser.extensions.setEnabled(item, it) })
            }
            if (item.blocklisted) {
                Text(
                    "Mozilla has blocked this add-on. Remove it.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            if (item.description.isNotBlank()) {
                Text(
                    item.description,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            Row(
                Modifier.fillMaxWidth().padding(top = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Allow in private tabs", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        if (item.official) {
                            "Official plugins run in normal tabs only."
                        } else if (privateOn) {
                            "Runs in private tabs."
                        } else {
                            "Off in private tabs."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = privateOn,
                    enabled = !item.official,
                    onCheckedChange = { browser.extensions.setAllowedInPrivate(item, it) },
                )
            }
            Row(
                Modifier.fillMaxWidth().padding(top = 6.dp).horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val options = item.optionsUrl
                if (options != null && options.isNotBlank()) {
                    TextButton(
                        onClick = {
                            if (browser.openExtensionSettings(item.ext)) onOpenTab()
                        },
                    ) {
                        AppIcon("setting", size = 18.dp, fallback = "\u2699\ufe0f")
                        Spacer(Modifier.width(6.dp))
                        Text("Settings")
                    }
                }
                TextButton(onClick = { details = true }) {
                    AppIcon("info", size = 18.dp, fallback = "i")
                    Spacer(Modifier.width(6.dp))
                    Text("Details")
                }
                if (!item.official) {
                    TextButton(
                        enabled = browser.extensions.busy == null,
                        onClick = {
                            browser.extensions.update(item) { message ->
                                Toast.makeText(ctx, message, Toast.LENGTH_LONG).show()
                            }
                        },
                    ) {
                        AppIcon("refresh", size = 18.dp, fallback = "\u21bb")
                        Spacer(Modifier.width(6.dp))
                        Text("Update")
                    }
                }
                TextButton(onClick = { confirmRemove = true }) {
                    AppIcon("delete_bin", size = 18.dp, fallback = "\ud83d\uddd1")
                    Spacer(Modifier.width(6.dp))
                    Text("Remove")
                }
            }
        }
    }
    if (confirmRemove) {
        AlertDialog(
            onDismissRequest = { confirmRemove = false },
            title = { Text("Remove " + item.name + "?") },
            text = { Text("The extension and its data are deleted from this browser.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmRemove = false
                        browser.extensions.uninstall(item)
                    },
                ) { Text("Remove") }
            },
            dismissButton = { TextButton(onClick = { confirmRemove = false }) { Text("Cancel") } },
        )
    }
    if (details) {
        ExtensionDetailsDialog(item, browser, onOpenTab) { details = false }
    }
}

/** The version, who made it, what it may do, plus description, previews and ratings. */
@Composable
private fun ExtensionDetailsDialog(
    item: ExtItem,
    browser: BrowserController,
    onOpenTab: () -> Unit,
    onClose: () -> Unit,
) {
    val lines = (item.origins.map { describeOrigin(it) } + item.permissions.map { describePermission(it) })
        .distinct()
    val privateOn = browser.extensions.allowsInPrivate(item.id)
    val slug = remember(item.amoUrl) { slugFromAmoUrl(item.amoUrl) }
    val remoteState by produceState<Pair<Boolean, AmoAddon?>>(
        initialValue = (slug != null) to null,
        key1 = slug,
    ) {
        if (slug == null) {
            value = false to null
            return@produceState
        }
        value = true to null
        val loaded = runCatching { Amo.bySlug(slug) }.getOrNull()
        value = false to loaded
    }
    val loading = remoteState.first
    val remote = remoteState.second
    val failed = !loading && remote == null && slug != null
    AlertDialog(
        onDismissRequest = onClose,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ExtensionIcon(item.icon, 34.dp)
                Spacer(Modifier.width(10.dp))
                Text(item.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val meta = listOf(
                    if (item.version.isNotBlank()) "Version " + item.version else "",
                    if (item.official) "TaskGecko" else item.creator,
                ).filter { it.isNotBlank() }.joinToString("  \u00b7  ")
                if (meta.isNotBlank()) {
                    Text(
                        meta,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (item.official) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OfficialBadge()
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "Made by TaskGecko",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                val officialPlugin = OfficialPlugins.byId(item.id)
                if (officialPlugin != null) {
                    OfficialPluginDetailsBody(
                        plugin = officialPlugin,
                        showHeader = false,
                        showPermissions = false,
                    )
                } else {
                    AddonAmoDetails(
                        addon = remote,
                        loading = loading,
                        failed = failed,
                        fallbackDescription = item.description,
                    )
                }
                if (lines.isNotEmpty()) {
                    Text(
                        "Permissions",
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                    for (line in lines) {
                        Text("\u2022 " + line, style = MaterialTheme.typography.bodySmall)
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Allow in private tabs",
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Switch(
                        checked = privateOn,
                        enabled = !item.official,
                        onCheckedChange = { browser.extensions.setAllowedInPrivate(item, it) },
                    )
                }
                val home = remote?.homepageUrl?.takeIf { it.isNotBlank() } ?: item.homepageUrl
                if (!home.isNullOrBlank()) {
                    TextButton(onClick = { onClose(); browser.newTab(home); onOpenTab() }) {
                        AppIcon("open_in_app", size = 18.dp, fallback = "\u2197")
                        Spacer(Modifier.width(6.dp))
                        Text("Open homepage")
                    }
                }
                val amo = item.amoUrl?.takeIf { it.isNotBlank() } ?: remote?.slug?.takeIf { it.isNotBlank() }
                    ?.let { "https://addons.mozilla.org/android/addon/" + it + "/" }
                if (!amo.isNullOrBlank()) {
                    TextButton(onClick = { onClose(); browser.newTab(amo); onOpenTab() }) {
                        AppIcon("open_in_app", size = 18.dp, fallback = "\u2197")
                        Spacer(Modifier.width(6.dp))
                        Text("Open add-on page")
                    }
                }
                val reviews = remote?.reviewsUrl.orEmpty()
                if (reviews.isNotBlank()) {
                    TextButton(onClick = { onClose(); browser.newTab(reviews); onOpenTab() }) {
                        AppIcon("open_in_app", size = 18.dp, fallback = "\u2197")
                        Spacer(Modifier.width(6.dp))
                        Text("Read reviews on Mozilla Add-ons")
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } },
    )
}

/** Details of an add-on in Mozilla's store, with description, previews, ratings and Add. */
@Composable
private fun StoreAddonDetailsDialog(
    addon: AmoAddon,
    installed: Boolean,
    busy: Boolean,
    onInstall: () -> Unit,
    onOpenUrl: (String) -> Unit,
    onClose: () -> Unit,
) {
    val slug = remember(addon.slug) { addon.slug.takeIf { it.isNotBlank() } }
    val remoteState by produceState<Pair<Boolean, AmoAddon?>>(
        initialValue = (slug != null) to null,
        key1 = slug,
    ) {
        if (slug == null) {
            value = false to null
            return@produceState
        }
        value = true to null
        val loaded = runCatching { Amo.bySlug(slug) }.getOrNull()
        value = false to loaded
    }
    val loading = remoteState.first
    val remote = remoteState.second
    val failed = !loading && remote == null && slug != null
    AlertDialog(
        onDismissRequest = onClose,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (addon.iconUrl.isNotBlank()) {
                    AddonRemoteImage(
                        addon.iconUrl,
                        null,
                        Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)),
                    )
                } else {
                    Box(
                        Modifier.size(40.dp).clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.primaryContainer),
                        contentAlignment = Alignment.Center,
                    ) {
                        AppIcon("extension", size = 22.dp, fallback = "\ud83e\udde9")
                    }
                }
                Spacer(Modifier.width(10.dp))
                Text(addon.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val meta = listOf(
                    if (addon.version.isNotBlank()) "Version " + addon.version else "",
                    if (addon.users > 0L) usersText(addon.users) else "",
                ).filter { it.isNotBlank() }.joinToString("  \u00b7  ")
                if (meta.isNotBlank()) {
                    Text(
                        meta,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                AddonAmoDetails(
                    addon = remote,
                    loading = loading,
                    failed = failed,
                    fallbackDescription = addon.description,
                    fallbackSummary = addon.summary,
                )
                val home = remote?.homepageUrl?.takeIf { it.isNotBlank() } ?: addon.homepageUrl
                if (home.isNotBlank()) {
                    TextButton(onClick = { onOpenUrl(home) }) {
                        AppIcon("open_in_app", size = 18.dp, fallback = "\u2197")
                        Spacer(Modifier.width(6.dp))
                        Text("Open homepage")
                    }
                }
                val amo = addon.slug.takeIf { it.isNotBlank() }?.let {
                    "https://addons.mozilla.org/android/addon/" + it + "/"
                }
                if (!amo.isNullOrBlank()) {
                    TextButton(onClick = { onOpenUrl(amo) }) {
                        AppIcon("open_in_app", size = 18.dp, fallback = "\u2197")
                        Spacer(Modifier.width(6.dp))
                        Text("Open add-on page")
                    }
                }
                val reviews = remote?.reviewsUrl.orEmpty()
                if (reviews.isNotBlank()) {
                    TextButton(onClick = { onOpenUrl(reviews) }) {
                        AppIcon("open_in_app", size = 18.dp, fallback = "\u2197")
                        Spacer(Modifier.width(6.dp))
                        Text("Read reviews on Mozilla Add-ons")
                    }
                }
            }
        },
        confirmButton = {
            if (installed) {
                OutlinedButton(onClick = {}, enabled = false) {
                    AppIcon("check", size = 18.dp, fallback = "\u2713")
                    Spacer(Modifier.width(6.dp))
                    Text("Added")
                }
            } else {
                Button(enabled = !busy, onClick = onInstall) {
                    AppIcon("new_tab", size = 18.dp, fallback = "+")
                    Spacer(Modifier.width(6.dp))
                    Text(if (busy) "Adding..." else "Add")
                }
            }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("Close") } },
    )
}

/** Manage extensions: the installed ones, and two ways to add more. */
@Composable
internal fun ExtensionsScreen(browser: BrowserController, onGetMore: () -> Unit, onOpenTab: () -> Unit) {
    val ctx = LocalContext.current
    val ext = browser.extensions
    LaunchedEffect(Unit) { ext.refresh() }

    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = onGetMore, modifier = Modifier.fillMaxWidth()) {
            AppIcon("search", size = 18.dp)
            Spacer(Modifier.width(6.dp))
            Text("Find extensions for Android")
        }
        OutlinedButton(
            onClick = {
                browser.newTab("https://addons.mozilla.org/android/")
                onOpenTab()
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            AppIcon("open_in_app", size = 18.dp, fallback = "\u2197")
            Spacer(Modifier.width(6.dp))
            Text("Open addons.mozilla.org")
        }
        val busy = ext.busy
        if (busy != null) {
            Text(busy, color = MaterialTheme.colorScheme.primary)
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item(key = "official-title") {
                Column(Modifier.padding(top = 4.dp)) {
                    Text(
                        "Official plugins",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "Optional add-ons made by TaskGecko. Nothing is added until you tap Download.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(OfficialPlugins.all, key = { "official-" + it.id }) { plugin ->
                OfficialPluginRow(
                    plugin = plugin,
                    installed = ext.isInstalled(plugin.id),
                    busy = busy != null,
                    onInstall = {
                        ext.installOfficial(plugin) { err ->
                            Toast.makeText(
                                ctx,
                                if (err == null) plugin.name + " added" else "Could not add: " + err,
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                    },
                )
            }
            item(key = "installed-title") {
                Text(
                    "Installed extensions",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
            if (ext.installed.isEmpty()) {
                item {
                    EmptyState(
                        icon = "extension",
                        title = "No extensions installed yet",
                        message = "Pick an official plugin above, or add an ad blocker such as uBlock Origin.",
                    )
                }
            }
            items(ext.installed, key = { "installed-" + it.id }) { item -> InstalledRow(item, browser, onOpenTab) }
        }
    }
}

/** Add-ons from Mozilla's add-on site that work on Android. */
@Composable
internal fun ExtensionStoreScreen(browser: BrowserController, onOpenTab: () -> Unit) {
    val ctx = LocalContext.current
    val ext = browser.extensions
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<AmoAddon>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var selected by remember { mutableStateOf<AmoAddon?>(null) }

    LaunchedEffect(Unit) { ext.refresh() }
    LaunchedEffect(query) {
        loading = true
        if (query.isBlank()) {
            val blocker = Amo.bySlug("ublock-origin")
            val popular = Amo.popular()
            results = listOfNotNull(blocker) + popular.filter { it.slug != "ublock-origin" }
        } else {
            delay(400)
            results = Amo.search(query.trim())
        }
        loading = false
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            singleLine = true,
            placeholder = { Text("Search extensions for Android") },
            leadingIcon = { AppIcon("search", size = 20.dp) },
            trailingIcon = if (query.isNotEmpty()) {
                {
                    IconButton(onClick = { query = "" }) {
                        AppIcon("close", size = 16.dp, fallback = "\u2715", contentDescription = "Clear search")
                    }
                }
            } else {
                null
            },
            shape = RoundedCornerShape(24.dp),
            modifier = Modifier.fillMaxWidth(),
        )
        val busy = ext.busy
        if (busy != null) {
            Text(busy, Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.primary)
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        if (loading) {
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
        } else if (results.isEmpty() && query.isNotBlank()) {
            EmptyState(
                icon = "search",
                title = "No extensions found",
                message = "Check your connection or try another word.",
            )
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            if (query.isBlank()) {
                item(key = "store-official-title") {
                    Column(Modifier.padding(top = 10.dp, bottom = 4.dp)) {
                        Text(
                            "Official plugins",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            "Optional add-ons made by TaskGecko, bundled with the app.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                items(OfficialPlugins.all, key = { "store-official-" + it.id }) { plugin ->
                    OfficialPluginRow(
                        plugin = plugin,
                        installed = ext.isInstalled(plugin.id),
                        busy = busy != null,
                        onInstall = {
                            ext.installOfficial(plugin) { err ->
                                Toast.makeText(
                                    ctx,
                                    if (err == null) plugin.name + " added" else "Could not add: " + err,
                                    Toast.LENGTH_LONG,
                                ).show()
                            }
                        },
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                }
                item(key = "store-amo-title") {
                    Text(
                        "From Mozilla Add-ons",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(top = 4.dp, bottom = 2.dp),
                    )
                }
            }
            items(results, key = { "amo-" + it.slug }) { a ->
                val have = ext.isInstalled(a.guid)
                Column(
                    Modifier.fillMaxWidth()
                        .clickable { selected = a }
                        .padding(vertical = 10.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(a.name, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            val meta = listOf(usersText(a.users), if (a.slug == "ublock-origin") "Recommended ad blocker" else "")
                                .filter { it.isNotBlank() }
                                .joinToString("  \u00b7  ")
                            if (meta.isNotBlank()) {
                                Text(
                                    meta,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                        Spacer(Modifier.width(8.dp))
                        if (have) {
                            OutlinedButton(onClick = {}, enabled = false) {
                                AppIcon("star_filled", size = 18.dp, fallback = "\u2713")
                                Spacer(Modifier.width(6.dp))
                                Text("Added")
                            }
                        } else {
                            Button(
                                enabled = busy == null,
                                onClick = {
                                    ext.install(a.xpiUrl, a.name) { err ->
                                        Toast.makeText(
                                            ctx,
                                            if (err == null) a.name + " added" else "Could not add: " + err,
                                            Toast.LENGTH_LONG,
                                        ).show()
                                    }
                                },
                            ) {
                                AppIcon("new_tab", size = 18.dp, fallback = "+")
                                Spacer(Modifier.width(6.dp))
                                Text("Add")
                            }
                        }
                    }
                    if (a.summary.isNotBlank()) {
                        Text(
                            a.summary,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                }
                HorizontalDivider()
            }
        }
    }
    selected?.let { a ->
        val have = ext.isInstalled(a.guid)
        val currentBusy = ext.busy != null
        StoreAddonDetailsDialog(
            addon = a,
            installed = have,
            busy = currentBusy,
            onInstall = {
                ext.install(a.xpiUrl, a.name) { err ->
                    Toast.makeText(
                        ctx,
                        if (err == null) a.name + " added" else "Could not add: " + err,
                        Toast.LENGTH_LONG,
                    ).show()
                }
                selected = null
            },
            onOpenUrl = { url ->
                selected = null
                browser.newTab(url)
                onOpenTab()
            },
            onClose = { selected = null },
        )
    }
}
