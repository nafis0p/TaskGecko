package app.browseragent.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.text.Html
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.browseragent.browser.BrowserController
import app.browseragent.browser.PreviewKind
import app.browseragent.browser.fetchPreviewResource
import app.browseragent.browser.isPreviewWebUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI

private const val MAX_HTML_BYTES = 512 * 1024
private const val MAX_IMAGE_BYTES = 12 * 1024 * 1024
private const val MAX_IMAGE_SIDE = 2048

private val previewTitleRegex = Regex(
    """<title[^>]*>(.*?)</title>""",
    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
)
private val previewMetaRegex = Regex("""<meta\b[^>]*>""", RegexOption.IGNORE_CASE)
private val previewAttrRegex = Regex(
    """([a-zA-Z_:][-a-zA-Z0-9_:.]*)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""",
)
private val previewSpaceRegex = Regex("""\s+""")

private data class LinkPreview(
    val title: String = "",
    val description: String = "",
    val imageUrl: String = "",
    val siteName: String = "",
)

private fun isWebUrl(url: String): Boolean = isPreviewWebUrl(url)

private fun previewHost(url: String): String = when {
    url.startsWith("data:", ignoreCase = true) || url.startsWith("blob:", ignoreCase = true) ->
        "Embedded image"
    else -> hostOf(url).takeIf { it.isNotBlank() } ?: shortUrl(url)
}

private fun cleanPreviewText(raw: String, max: Int): String {
    val decoded = try {
        Html.fromHtml(raw, Html.FROM_HTML_MODE_LEGACY).toString()
    } catch (e: Exception) {
        raw
    }
    return decoded.replace(previewSpaceRegex, " ").trim().take(max)
}

private fun resolvePreviewUrl(base: String, raw: String): String? {
    val ref = raw.trim()
    if (ref.isEmpty()) return null
    if (ref.startsWith("data:", ignoreCase = true) || ref.startsWith("javascript:", ignoreCase = true)) {
        return null
    }
    return try {
        val resolved = URI(base).resolve(ref).toString()
        resolved.takeIf { isWebUrl(it) }
    } catch (e: Exception) {
        ref.takeIf { isWebUrl(it) }
    }
}

private fun parseLinkPreview(html: String, baseUrl: String): LinkPreview {
    val titleTag = previewTitleRegex.find(html)?.groupValues?.getOrNull(1)
        ?.let { cleanPreviewText(it, 200) }
        .orEmpty()
    var metaTitle = ""
    var description = ""
    var image = ""
    var site = ""

    for (match in previewMetaRegex.findAll(html)) {
        val attrs = HashMap<String, String>()
        for (attr in previewAttrRegex.findAll(match.value)) {
            val name = attr.groupValues[1].lowercase()
            val value = attr.groupValues[2].ifEmpty {
                attr.groupValues[3].ifEmpty { attr.groupValues[4] }
            }
            attrs[name] = value
        }
        val content = attrs["content"].orEmpty().trim()
        if (content.isEmpty()) continue
        val key = (attrs["property"] ?: attrs["name"] ?: attrs["itemprop"] ?: "")
            .trim()
            .lowercase()
        when (key) {
            "og:title" -> if (metaTitle.isBlank()) metaTitle = cleanPreviewText(content, 200)
            "twitter:title" -> if (metaTitle.isBlank()) metaTitle = cleanPreviewText(content, 200)
            "description", "og:description", "twitter:description" ->
                if (description.isBlank()) description = cleanPreviewText(content, 500)
            "og:image", "og:image:url", "og:image:secure_url", "twitter:image", "twitter:image:src" ->
                if (image.isBlank()) image = content
            "og:site_name" -> if (site.isBlank()) site = cleanPreviewText(content, 100)
        }
    }
    return LinkPreview(
        title = metaTitle.ifBlank { titleTag },
        description = description,
        imageUrl = resolvePreviewUrl(baseUrl, image).orEmpty(),
        siteName = site,
    )
}

private suspend fun fetchLinkPreview(
    browser: BrowserController,
    url: String,
    inPrivate: Boolean,
): LinkPreview? {
    if (!isWebUrl(url)) return null
    val res = fetchPreviewResource(
        browser = browser,
        url = url,
        accept = "text/html,application/xhtml+xml;q=0.9,*/*;q=0.5",
        maxBytes = MAX_HTML_BYTES,
        inPrivate = inPrivate,
    ) ?: return null
    val type = res.contentType
    if (type.isNotBlank() &&
        !type.contains("html", ignoreCase = true) &&
        !type.contains("xml", ignoreCase = true)
    ) {
        return LinkPreview()
    }
    return parseLinkPreview(String(res.bytes, Charsets.UTF_8), res.url.ifBlank { url })
}

private fun decodePreviewBitmap(bytes: ByteArray): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (bounds.outWidth / sample > MAX_IMAGE_SIDE || bounds.outHeight / sample > MAX_IMAGE_SIDE) {
        sample *= 2
    }
    val options = BitmapFactory.Options().apply { inSampleSize = sample }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
}

private suspend fun fetchPreviewImage(
    browser: BrowserController,
    url: String,
    inPrivate: Boolean,
): ImageBitmap? {
    if (!isWebUrl(url)) return null
    val res = fetchPreviewResource(
        browser = browser,
        url = url,
        accept = "image/*,*/*;q=0.8",
        maxBytes = MAX_IMAGE_BYTES,
        inPrivate = inPrivate,
    ) ?: return null
    val type = res.contentType
    if (type.isNotBlank() && !type.startsWith("image/", ignoreCase = true)) return null
    return withContext(Dispatchers.IO) {
        runCatching { decodePreviewBitmap(res.bytes) }.getOrNull()?.asImageBitmap()
    }
}

/**
 * A Chrome-like floating preview window for a link, an image or a web search of selected text.
 * It sits above the page with a scrim, can be dragged by its header and resized from its lower
 * right corner, and keeps the page underneath untouched. Each can be opened in a new tab (private
 * when started from a private tab), this tab, or, from a normal tab, a private tab.
 */
@Composable
internal fun PreviewPage(browser: BrowserController) {
    val preview = browser.preview ?: return
    val ctx = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val cs = MaterialTheme.colorScheme
    val density = LocalDensity.current

    BackHandler { browser.dismissPreview() }

    var meta by remember(preview.id) { mutableStateOf<LinkPreview?>(null) }
    var metaLoading by remember(preview.id) {
        mutableStateOf(preview.kind == PreviewKind.LINK && isWebUrl(preview.url))
    }
    var image by remember(preview.id) { mutableStateOf<ImageBitmap?>(null) }
    var imageLoading by remember(preview.id) {
        mutableStateOf(preview.kind == PreviewKind.IMAGE)
    }

    LaunchedEffect(preview.id) {
        when (preview.kind) {
            PreviewKind.LINK -> {
                if (isWebUrl(preview.url)) {
                    val loaded = fetchLinkPreview(browser, preview.url, preview.inPrivate)
                    meta = loaded
                    metaLoading = false
                    val img = loaded?.imageUrl.orEmpty()
                    if (img.isNotBlank()) {
                        imageLoading = true
                        image = fetchPreviewImage(browser, img, preview.inPrivate)
                        imageLoading = false
                    }
                }
            }
            PreviewKind.IMAGE -> {
                imageLoading = true
                image = fetchPreviewImage(browser, preview.url, preview.inPrivate)
                imageLoading = false
            }
            PreviewKind.SEARCH -> {}
        }
    }

    fun openHere() {
        browser.dismissPreview()
        browser.load(preview.url)
    }

    fun openNewTab(privateTab: Boolean) {
        if (browser.newTab(preview.url, privateTab)) {
            browser.dismissPreview()
        } else {
            Toast.makeText(ctx, "Tab limit reached", Toast.LENGTH_SHORT).show()
        }
    }

    fun copy(text: String, what: String) {
        clipboard.setText(AnnotatedString(text))
        Toast.makeText(ctx, "$what copied", Toast.LENGTH_SHORT).show()
    }

    val title = when (preview.kind) {
        PreviewKind.LINK -> "Link preview"
        PreviewKind.IMAGE -> "Image preview"
        PreviewKind.SEARCH -> "Search preview"
    }
    val copyLabel = when (preview.kind) {
        PreviewKind.IMAGE -> "Copy image address"
        PreviewKind.SEARCH -> "Copy search link"
        PreviewKind.LINK -> "Copy link"
    }
    val copyWhat = when (preview.kind) {
        PreviewKind.IMAGE -> "Image address"
        PreviewKind.SEARCH -> "Search link"
        PreviewKind.LINK -> "Link"
    }
    val newTabDescription = when {
        preview.inPrivate -> if (preview.kind == PreviewKind.IMAGE) {
            "Open image in new private tab"
        } else {
            "Open in new private tab"
        }
        else -> if (preview.kind == PreviewKind.IMAGE) {
            "Open image in new tab"
        } else {
            "Open in new tab"
        }
    }
    val privateTabDescription = if (preview.kind == PreviewKind.IMAGE) {
        "Open image in private tab"
    } else {
        "Open in private tab"
    }
    val leadingIcon = when {
        preview.inPrivate -> "incognito"
        preview.kind == PreviewKind.SEARCH -> "search"
        else -> "globe"
    }
    val leadingFallback = when {
        preview.inPrivate -> "\ud83d\udd76"
        preview.kind == PreviewKind.SEARCH -> "\ud83d\udd0d"
        else -> "\ud83c\udf10"
    }
    val loading = metaLoading || imageLoading

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val containerW = maxWidth
        val containerH = maxHeight
        val sideMargin = 12.dp
        val verticalMargin = 12.dp
        val availableW = (containerW - sideMargin * 2).coerceAtLeast(1.dp)
        val availableH = (containerH - verticalMargin * 2).coerceAtLeast(1.dp)
        val minWindowW = minOf(280.dp, availableW)
        val minWindowH = minOf(240.dp, availableH)
        val defaultW = minOf(availableW, 420.dp).coerceAtLeast(minWindowW)
        val defaultH = minOf(availableH, containerH * 0.78f).coerceAtLeast(minWindowH)

        var windowW by remember(preview.id) { mutableStateOf(defaultW) }
        var windowH by remember(preview.id) { mutableStateOf(defaultH) }
        var offsetX by remember(preview.id) { mutableStateOf((containerW - defaultW) / 2f) }
        var offsetY by remember(preview.id) { mutableStateOf((containerH - defaultH) / 2f) }

        LaunchedEffect(preview.id, containerW, containerH) {
            val maxWindowW = (containerW - sideMargin * 2).coerceAtLeast(1.dp)
            val maxWindowH = (containerH - verticalMargin * 2).coerceAtLeast(1.dp)
            val minW = minOf(280.dp, maxWindowW)
            val minH = minOf(240.dp, maxWindowH)
            windowW = windowW.coerceIn(minW, maxWindowW)
            windowH = windowH.coerceIn(minH, maxWindowH)
            offsetX = offsetX.coerceIn(0.dp, (containerW - windowW).coerceAtLeast(0.dp))
            offsetY = offsetY.coerceIn(0.dp, (containerH - windowH).coerceAtLeast(0.dp))
        }

        // Dims the page underneath and dismisses the preview when tapped outside the window.
        Box(
            Modifier
                .matchParentSize()
                .background(Color.Black.copy(alpha = 0.48f))
                .pointerInput(Unit) {
                    detectTapGestures { browser.dismissPreview() }
                },
        )

        Surface(
            modifier = Modifier
                .offset(x = offsetX, y = offsetY)
                .size(width = windowW, height = windowH),
            shape = RoundedCornerShape(18.dp),
            color = cs.surface,
            tonalElevation = 3.dp,
            shadowElevation = 18.dp,
            border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.65f)),
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) { detectTapGestures { } },
            ) {
                Column(Modifier.fillMaxSize()) {
                    // Draggable floating-window header.
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .pointerInput(preview.id, containerW, containerH) {
                                detectDragGestures { change, dragAmount ->
                                    change.consume()
                                    val dx = with(density) { dragAmount.x.toDp() }
                                    val dy = with(density) { dragAmount.y.toDp() }
                                    val maxX = (containerW - windowW).coerceAtLeast(0.dp)
                                    val maxY = (containerH - windowH).coerceAtLeast(0.dp)
                                    offsetX = (offsetX + dx).coerceIn(0.dp, maxX)
                                    offsetY = (offsetY + dy).coerceIn(0.dp, maxY)
                                }
                            },
                    ) {
                        Box(
                            Modifier.fillMaxWidth().padding(top = 6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                Modifier
                                    .size(width = 34.dp, height = 4.dp)
                                    .clip(CircleShape)
                                    .background(cs.outlineVariant),
                            )
                        }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                Modifier
                                    .size(32.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (preview.inPrivate) cs.tertiaryContainer else cs.primaryContainer,
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                AppIcon(
                                    leadingIcon,
                                    size = 18.dp,
                                    tint = if (preview.inPrivate) cs.onTertiaryContainer else cs.onPrimaryContainer,
                                    fallback = leadingFallback,
                                )
                            }
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    title,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    when {
                                        preview.inPrivate -> "Private tab"
                                        preview.kind == PreviewKind.SEARCH -> "Search preview"
                                        else -> previewHost(preview.url)
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (preview.inPrivate) cs.primary else cs.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            IconButton(onClick = { openNewTab(preview.inPrivate) }) {
                                AppIcon(
                                    "new_tab",
                                    size = 20.dp,
                                    tint = cs.primary,
                                    fallback = "+",
                                    contentDescription = newTabDescription,
                                )
                            }
                            if (!preview.inPrivate) {
                                IconButton(onClick = { openNewTab(true) }) {
                                    AppIcon(
                                        "incognito",
                                        size = 20.dp,
                                        fallback = "\ud83d\udd76",
                                        contentDescription = privateTabDescription,
                                    )
                                }
                            }
                            IconButton(onClick = { browser.dismissPreview() }) {
                                AppIcon(
                                    "close",
                                    size = 20.dp,
                                    fallback = "\u2715",
                                    contentDescription = "Close preview",
                                )
                            }
                        }
                    }
                    HorizontalDivider()

                    // Thin load progress line under the header (height is kept so nothing jumps).
                    Box(Modifier.fillMaxWidth().height(2.dp)) {
                        if (loading) {
                            LinearProgressIndicator(Modifier.fillMaxSize())
                        }
                    }

                    Column(
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        when (preview.kind) {
                            PreviewKind.LINK -> {
                                if (imageLoading) {
                                    Box(
                                        Modifier
                                            .fillMaxWidth()
                                            .height(150.dp)
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(cs.surfaceContainerHigh),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        CircularProgressIndicator(
                                            Modifier.size(28.dp),
                                            strokeWidth = 2.dp,
                                        )
                                    }
                                } else if (image != null) {
                                    Image(
                                        bitmap = image!!,
                                        contentDescription = "Link preview image",
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .aspectRatio(16f / 9f)
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(cs.surfaceContainerHigh),
                                    )
                                }

                                val loaded = meta
                                val heading = loaded?.title?.takeIf { it.isNotBlank() }
                                    ?: preview.label.takeIf { it.isNotBlank() && it != preview.url }
                                    ?: previewHost(preview.url)
                                Text(
                                    heading,
                                    style = MaterialTheme.typography.headlineSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 4,
                                    overflow = TextOverflow.Ellipsis,
                                )

                                if (metaLoading) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                        Text(
                                            "Loading preview...",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = cs.onSurfaceVariant,
                                        )
                                    }
                                } else if (!isWebUrl(preview.url)) {
                                    Text(
                                        "This link cannot be previewed here. You can still open it.",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = cs.onSurfaceVariant,
                                    )
                                } else if (loaded == null) {
                                    Text(
                                        "Couldn't load preview details. You can still open the link.",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = cs.onSurfaceVariant,
                                    )
                                } else {
                                    if (loaded.description.isNotBlank()) {
                                        Text(
                                            loaded.description,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = cs.onSurfaceVariant,
                                        )
                                    }
                                    if (loaded.siteName.isNotBlank()) {
                                        Text(
                                            loaded.siteName,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = cs.primary,
                                        )
                                    }
                                    if (loaded.title.isBlank() && loaded.description.isBlank() &&
                                        loaded.imageUrl.isBlank() && loaded.siteName.isBlank()
                                    ) {
                                        Text(
                                            "No preview details are available. You can still open the link.",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = cs.onSurfaceVariant,
                                        )
                                    }
                                }

                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    AppIcon(
                                        "globe",
                                        size = 16.dp,
                                        tint = cs.onSurfaceVariant,
                                        fallback = "\ud83c\udf10",
                                    )
                                    Text(
                                        previewHost(preview.url),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = cs.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                PreviewUrlCard(preview.url)
                            }

                            PreviewKind.IMAGE -> {
                                val imageTitle = preview.label
                                    .takeIf { it.isNotBlank() && it != preview.url && !isWebUrl(it) }
                                    ?: previewHost(preview.url)
                                Box(
                                    Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 180.dp, max = 280.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(cs.surfaceContainerHigh),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (imageLoading) {
                                        CircularProgressIndicator(Modifier.size(32.dp), strokeWidth = 2.dp)
                                    } else if (image != null) {
                                        Image(
                                            bitmap = image!!,
                                            contentDescription = imageTitle,
                                            contentScale = ContentScale.Fit,
                                            modifier = Modifier.fillMaxSize(),
                                        )
                                    } else {
                                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                            AppIcon(
                                                "eye-slashed",
                                                size = 32.dp,
                                                tint = cs.onSurfaceVariant,
                                                fallback = "\ud83d\udc41",
                                            )
                                            Spacer(Modifier.height(8.dp))
                                            Text(
                                                "Could not load this image",
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = cs.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                                Text(
                                    imageTitle,
                                    style = MaterialTheme.typography.headlineSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    AppIcon(
                                        "globe",
                                        size = 16.dp,
                                        tint = cs.onSurfaceVariant,
                                        fallback = "\ud83c\udf10",
                                    )
                                    Text(
                                        previewHost(preview.url),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = cs.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                PreviewUrlCard(preview.url)
                            }

                            PreviewKind.SEARCH -> {
                                Box(
                                    Modifier.fillMaxWidth().padding(top = 6.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Box(
                                        Modifier
                                            .size(56.dp)
                                            .clip(CircleShape)
                                            .background(cs.primaryContainer),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        AppIcon(
                                            "search",
                                            size = 26.dp,
                                            tint = cs.onPrimaryContainer,
                                            fallback = "\ud83d\udd0d",
                                        )
                                    }
                                }
                                Text(
                                    "Search the web",
                                    style = MaterialTheme.typography.headlineSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = cs.surfaceContainerHigh,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(Modifier.padding(14.dp)) {
                                        Text(
                                            "Search query",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = cs.onSurfaceVariant,
                                        )
                                        Spacer(Modifier.height(4.dp))
                                        Text(
                                            preview.query,
                                            style = MaterialTheme.typography.bodyLarge,
                                            fontWeight = FontWeight.Medium,
                                        )
                                    }
                                }
                                Text(
                                    "Search with " + previewHost(preview.url),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = cs.onSurfaceVariant,
                                )
                                PreviewUrlCard(preview.url)
                            }
                        }
                    }

                    HorizontalDivider()
                    // Labeled actions: open here, copy and (for images) save.
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Button(
                            onClick = { openHere() },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            AppIcon("open_in_app", size = 18.dp, fallback = "\u2197")
                            Spacer(Modifier.width(8.dp))
                            Text(
                                if (preview.kind == PreviewKind.IMAGE) "View image in this tab"
                                else "Open in this tab",
                            )
                        }
                        Row(
                            Modifier.fillMaxWidth().padding(end = 26.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            TextButton(
                                onClick = { copy(preview.url, copyWhat) },
                                modifier = Modifier.weight(1f),
                            ) {
                                AppIcon("copy", size = 16.dp, fallback = "\ud83d\udccb")
                                Spacer(Modifier.width(6.dp))
                                Text(copyLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            if (preview.kind == PreviewKind.IMAGE) {
                                TextButton(
                                    onClick = {
                                        saveImage(ctx, browser, preview.url)
                                        Toast.makeText(ctx, "Saving the image", Toast.LENGTH_SHORT).show()
                                    },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    AppIcon("download", size = 16.dp, fallback = "\u2193")
                                    Spacer(Modifier.width(6.dp))
                                    Text("Save image", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }

                // Lower-right resize handle.
                Box(
                    Modifier
                        .align(Alignment.BottomEnd)
                        .size(34.dp)
                        .semantics { contentDescription = "Resize preview" }
                        .pointerInput(preview.id, containerW, containerH) {
                            detectDragGestures { change, dragAmount ->
                                change.consume()
                                val dx = with(density) { dragAmount.x.toDp() }
                                val dy = with(density) { dragAmount.y.toDp() }
                                val maxWindowW = (containerW - sideMargin * 2).coerceAtLeast(1.dp)
                                val maxWindowH = (containerH - verticalMargin * 2).coerceAtLeast(1.dp)
                                val minW = minOf(280.dp, maxWindowW)
                                val minH = minOf(240.dp, maxWindowH)
                                windowW = (windowW + dx).coerceIn(minW, maxWindowW)
                                windowH = (windowH + dy).coerceIn(minH, maxWindowH)
                                val maxX = (containerW - windowW).coerceAtLeast(0.dp)
                                val maxY = (containerH - windowH).coerceAtLeast(0.dp)
                                offsetX = offsetX.coerceIn(0.dp, maxX)
                                offsetY = offsetY.coerceIn(0.dp, maxY)
                            }
                        },
                ) {
                    val gripColor = cs.outline
                    Canvas(
                        Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = 5.dp, bottom = 5.dp)
                            .size(16.dp),
                    ) {
                        val stroke = 1.5.dp.toPx()
                        val w = size.width
                        val h = size.height
                        for (i in 1..3) {
                            val step = w * (i / 4f)
                            drawLine(
                                color = gripColor,
                                start = Offset(w - step, h),
                                end = Offset(w, h - step),
                                strokeWidth = stroke,
                                cap = StrokeCap.Round,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PreviewUrlCard(url: String) {
    val cs = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = cs.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            url,
            style = MaterialTheme.typography.bodySmall,
            color = cs.onSurfaceVariant,
            maxLines = 4,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(12.dp).fillMaxWidth(),
        )
    }
}
