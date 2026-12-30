package app.taskgecko.browser

/**
 * An optional plugin made by TaskGecko. It is bundled with the app, marked "Official" in
 * Extensions, and only added when the user taps Download; nothing is installed by default.
 *
 * [asset] is a folder under assets/official/ holding the WebExtension files. It is added as a
 * built-in extension only when the user taps Download, so it needs no Mozilla signature and no
 * network connection.
 */
class OfficialPlugin(
    val id: String,
    val name: String,
    val description: String,
    val version: String,
    val asset: String,
    val icon: String,
    val iconFallback: String,
    /** Short lines describing what the plugin does, shown on its detail page. */
    val features: List<String> = emptyList(),
    /** Plain-language explanations of what it may access. */
    val permissionLabels: List<String> = emptyList(),
    /** Captions of the locally drawn preview cards on its detail page. */
    val previewCaptions: List<String> = emptyList(),
)

/** The official plugins that come with TaskGecko. All of them are optional. */
object OfficialPlugins {
    /** The add-on id of the Ask AI RAG plugin. */
    const val RAG_ID: String = "rag-search@taskgecko.app"

    val all: List<OfficialPlugin> = listOf(
        OfficialPlugin(
            id = "back-to-top@taskgecko.app",
            name = "Back to top",
            description = "Adds a small button when you scroll down a page so one tap takes you back to the top.",
            version = "1.1",
            asset = "back-to-top",
            icon = "arrow_up_left",
            iconFallback = "\u2191",
            features = listOf(
                "Shows a floating up-arrow after you scroll down a long page",
                "One tap smoothly returns the page to the top",
                "Also works for pages that scroll their own content panel",
                "Reappears after sites replace or redraw their content",
            ),
            permissionLabels = listOf(
                "Read and change your data on all websites",
                "Add the button to the page you are viewing",
            ),
            previewCaptions = listOf("A small button appears after scrolling down", "Tap it to glide back to the top"),
        ),
        OfficialPlugin(
            id = "video-speed@taskgecko.app",
            name = "Video speed",
            description = "Adds a small button on pages with video to cycle the playback speed: 1x, 1.25x, 1.5x and 2x.",
            version = "1.1",
            asset = "video-speed",
            icon = "video",
            iconFallback = "\u25b6",
            features = listOf(
                "Adds a compact speed button only when the page has a video",
                "Cycles 1x, 1.25x, 1.5x and 2x with one tap",
                "Keeps your chosen speed when a site starts another video",
                "Finds videos inside shadow-root custom players",
            ),
            permissionLabels = listOf(
                "Read and change your data on all websites",
                "Adjust playback speed on videos in the page",
            ),
            previewCaptions = listOf("Speed button beside a video", "1.25\u00d7, 1.5\u00d7 and 2\u00d7 with one tap"),
        ),
        OfficialPlugin(
            id = "dark-pages@taskgecko.app",
            name = "Dark pages",
            description = "Turns light pages dark with a colour inversion that keeps photos and videos looking normal. Turn it off or remove it at any time.",
            version = "1.0",
            asset = "dark-pages",
            icon = "eye-slashed",
            iconFallback = "\ud83c\udf19",
            features = listOf(
                "Turns light websites into comfortable dark pages",
                "Keeps photos, videos and images true to their original colours",
                "Applies as pages open, with no flash of bright content",
                "Turn it off or remove it at any time",
            ),
            permissionLabels = listOf(
                "Read and change your data on all websites",
                "Apply the dark theme to pages you open",
            ),
            previewCaptions = listOf("Bright pages become dark", "Photos and videos keep their colours"),
        ),
        OfficialPlugin(
            id = "media-player@taskgecko.app",
            name = "Video & audio",
            description = "Compact inline video controls: a small strip on every video with Add to playlist, Download and a player-switch button, plus a long-press menu for Copy link, Copy title and Get captions. The full custom player replaces the browser's controls by default, with 10-second skip, control lock, background playback and support for YouTube, Facebook and X/Twitter.",
            version = "1.5",
            asset = "media-player",
            icon = "video",
            iconFallback = "\ud83c\udfac",
            features = listOf(
                "Compact strip on every video: Add to playlist, Download and Switch player (native controls or full custom player)",
                "Long-press a video for Copy link, Copy title and Get captions",
                "Local named playlists saved in the plugin, with add, open and remove actions",
                "Full custom player replaces the browser's native video controls by default",
                "Play/pause, 10-second rewind/forward, seek bar with buffered progress, time, volume/mute, brightness and repeat",
                "Playback speed presets (0.25\u00d7 to 3\u00d7) plus a custom slider from 0.25\u00d7 to 4\u00d7",
                "Lock controls to prevent accidental taps while watching",
                "Background playback button beside fullscreen keeps audio/video playing while browsing other tabs or after leaving the app",
                "Fullscreen and Android picture-in-picture",
                "Copy the shareable video/post link (with timestamp on YouTube) or download the direct media file",
                "Special link and stream extraction for YouTube, Facebook and X/Twitter, plus media links from the page and network requests",
                "Settings to hide distracting elements on YouTube (Shorts, recommended, comments, autoplay countdown) and Facebook (Reels, suggested posts, comments, right sidebar)",
                "Settings button can switch back to the browser's default player; your choice is remembered",
                "Works with videos inside shadow DOM and cross-site frames",
            ),
            permissionLabels = listOf(
                "Read and change your data on all websites",
                "Control video and audio elements in the page",
                "Save videos and audio to your downloads",
                "See media requests on pages to list stream links",
                "Remember your player mode, speed, volume, brightness and repeat settings",
            ),
            previewCaptions = listOf(
                "Compact strip on every video for playlist, download and player switch",
                "Long-press for copy link, copy title and captions",
                "Custom player with speed, volume, brightness, repeat, 10s skip, lock and background playback",
            ),
        ),
        OfficialPlugin(
            id = "rag-search@taskgecko.app",
            name = "Ask AI RAG",
            description = "Adds three search modes to Ask AI on videos and PDFs: Auto, Normal text search and Vector search RAG.",
            version = "1.0",
            asset = "rag-search",
            icon = "sparkles",
            iconFallback = "\u2728",
            features = listOf(
                "Choose Auto, Normal text search or Vector search RAG when you tap Ask AI on a video or Ask about PDF",
                "Auto uses vector search when an embedding model is ready and otherwise falls back to normal text search",
                "Normal text search ranks page text and video captions by matching words, with no extra network calls",
                "Vector search RAG embeds chunks of the PDF or video captions and finds the closest passages",
                "Uses the embedding models you add under Settings > AI settings > Providers & models",
                "Shows a clear message when an embedding model is missing or a provider fails, and keeps an in-memory index only",
            ),
            permissionLabels = listOf(
                "No access to websites, pages or your files",
                "Adds the Ask AI RAG mode choices to the app's video and PDF dialogs",
                "Vector search sends document chunks and your question to the embedding provider you configure",
            ),
            previewCaptions = listOf(
                "Three modes for PDF and video questions",
                "Vector search finds passages by meaning",
                "Uses your own embedding provider",
            ),
        ),
    )

    /** True when the add-on id is one of the official TaskGecko plugins. */
    fun isOfficial(id: String): Boolean = all.any { it.id == id }

    /** The official plugin with this add-on id, or null for an add-on from somewhere else. */
    fun byId(id: String): OfficialPlugin? = all.firstOrNull { it.id == id }
}
