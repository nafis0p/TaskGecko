package app.browseragent.browser

/**
 * An optional plugin made by Browser Agent. It is bundled with the app, marked "Official" in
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

/** The official plugins that come with Browser Agent. All of them are optional. */
object OfficialPlugins {
    val all: List<OfficialPlugin> = listOf(
        OfficialPlugin(
            id = "back-to-top@browseragent.app",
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
            id = "video-speed@browseragent.app",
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
            id = "dark-pages@browseragent.app",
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
            id = "media-player@browseragent.app",
            name = "Video & audio",
            description = "Replaces the default video and audio controls with a full player, finds media links on any page, and downloads videos and audio.",
            version = "1.0",
            asset = "media-player",
            icon = "video",
            iconFallback = "\ud83c\udfac",
            features = listOf(
                "Custom play, pause, seek, volume and mute controls for video and audio",
                "Playback speed from 0.25\u00d7 to 3\u00d7, loop, picture-in-picture and immersive fullscreen",
                "Downloads the video or audio you are watching through the browser's download manager",
                "Extracts and lists media links from the page, network requests, HLS (.m3u8) and DASH (.mpd) streams",
                "Copy any media link, or pick from every source found on the page",
                "Works with videos inside shadow DOM and cross-site frames",
            ),
            permissionLabels = listOf(
                "Read and change your data on all websites",
                "Control video and audio elements in the page",
                "Save videos and audio to your downloads",
                "See media requests on pages to list stream links",
                "Remember your player speed and loop settings",
            ),
            previewCaptions = listOf(
                "Full player controls on every video",
                "Audio gets the same custom player",
                "Media links with copy and download actions",
            ),
        ),
    )

    /** True when the add-on id is one of the official Browser Agent plugins. */
    fun isOfficial(id: String): Boolean = all.any { it.id == id }

    /** The official plugin with this add-on id, or null for an add-on from somewhere else. */
    fun byId(id: String): OfficialPlugin? = all.firstOrNull { it.id == id }
}
