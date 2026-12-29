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
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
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
 * stays unchanged. The sheet offers loading and error states, a close action, and "Open in tab"
 * with a choice of a normal tab or an incognito tab.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LinkPreviewSheet(browser: BrowserController) {
    val preview = browser.linkPreview ?: return
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    var chooserOpen by remember { mutableStateOf(false) }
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
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, bottom = 8.dp),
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
                Spacer(Modifier.width(8.dp))
                TextButton(onClick = { close() }) { Text("Close") }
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

            HorizontalDivider()
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f)) {
                    Button(onClick = { chooserOpen = true }, modifier = Modifier.fillMaxWidth()) {
                        AppIcon("open_in_app", size = 18.dp, fallback = "\u2197")
                        Spacer(Modifier.width(8.dp))
                        Text("Open in tab")
                    }
                    DropdownMenu(
                        expanded = chooserOpen,
                        onDismissRequest = { chooserOpen = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text("Normal tab") },
                            onClick = {
                                chooserOpen = false
                                browser.openLinkPreviewInTab(false)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Incognito tab") },
                            onClick = {
                                chooserOpen = false
                                browser.openLinkPreviewInTab(true)
                            },
                        )
                    }
                }
            }
        }
    }
}
