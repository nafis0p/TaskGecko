package app.taskgecko.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.taskgecko.browser.BrowserController
import kotlinx.coroutines.launch
import org.mozilla.geckoview.GeckoView
import java.net.URI

/**
 * Chrome-style live link preview. A long-pressed link loads in a separate GeckoView/GeckoSession
 * inside a native bottom sheet, using the browser's shared GeckoRuntime, so the page underneath
 * stays unchanged. Its header has incognito, new-tab and close icon actions on the right, plus
 * loading and error states.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LinkPreviewSheet(browser: BrowserController) {
    val preview = browser.linkPreview ?: return
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val cs = MaterialTheme.colorScheme
    val host = remember(preview.url) {
        runCatching { URI(preview.url).host }.getOrDefault(preview.url)
    }
    val sheetHeight = (LocalConfiguration.current.screenHeightDp * 0.8f).dp

    fun close() {
        scope.launch {
            runCatching { sheetState.hide() }
            browser.dismissLinkPreview()
        }
    }

    ModalBottomSheet(
        onDismissRequest = { browser.dismissLinkPreview() },
        sheetState = sheetState,
        containerColor = cs.surface,
        dragHandle = {
            Box(
                Modifier.size(width = 44.dp, height = 4.dp)
                    .clip(CircleShape)
                    .background(cs.onSurfaceVariant.copy(alpha = 0.38f)),
            )
        },
    ) {
        Column(Modifier.fillMaxWidth().height(sheetHeight)) {
            Row(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        preview.label,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        host + if (preview.inPrivate) " \u00b7 Incognito" else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(4.dp))
                IconButton(onClick = { browser.openLinkPreviewInTab(true) }) {
                    AppIcon(
                        "incognito",
                        size = 20.dp,
                        fallback = "\ud83d\udd76",
                        contentDescription = "Open in incognito tab",
                    )
                }
                IconButton(onClick = { browser.openLinkPreviewInTab(false) }) {
                    AppIcon(
                        "new_tab",
                        size = 20.dp,
                        fallback = "+",
                        contentDescription = "Open in new tab",
                    )
                }
                IconButton(onClick = { close() }) {
                    AppIcon(
                        "close",
                        size = 20.dp,
                        fallback = "\u2715",
                        contentDescription = "Close preview",
                    )
                }
            }

            if (browser.linkPreviewLoading) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            val error = browser.linkPreviewError
            if (error.isNotBlank()) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Text(error, style = MaterialTheme.typography.bodyMedium, color = cs.error)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(onClick = { browser.reloadLinkPreview() }) { Text("Retry") }
                        Spacer(Modifier.width(8.dp))
                        TextButton(onClick = { browser.openLinkPreviewInTab(preview.inPrivate) }) {
                            Text("Open in tab instead")
                        }
                    }
                }
            }

            Box(Modifier.weight(1f).fillMaxWidth()) {
                val session = browser.linkPreviewSession
                if (session != null) {
                    key(session) {
                        AndroidView(
                            factory = { ctx ->
                                GeckoView(ctx).also { it.setSession(session) }
                            },
                            onRelease = { view -> runCatching { view.releaseSession() } },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }

        }
    }
}
