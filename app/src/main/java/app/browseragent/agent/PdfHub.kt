package app.browseragent.agent

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.browseragent.browser.BrowserTab
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Questions about PDFs. The browser shows an Ask about PDF action while a PDF is on screen; tapping
 * it opens a dialog, the original bytes are read through Firefox's PDF viewer and their text is
 * extracted into a PdfDoc. current is the PDF the AI answers about; it stays set after the dialog
 * closes (so the AI panel can keep showing which document the conversation is about) until cleared.
 * The extracted text stays in memory only and lives only while the chat does.
 */
object PdfHub {
    private const val LOAD_TIMEOUT_MS = 35_000L

    /** The PDF the user tapped Ask about PDF on. */
    class Target(
        val tab: BrowserTab,
        val url: String,
        val title: String,
    )

    var asking by mutableStateOf<Target?>(null)
        private set

    /** The PDF the AI is asked about (observable, so the AI panel can show it). */
    var current by mutableStateOf<PdfDoc?>(null)
        private set

    /** Called by the browser when the user taps Ask about PDF on a PDF page. */
    fun ask(tab: BrowserTab) {
        if (tab.isHome || tab.pageError != null) return
        asking = Target(tab, tab.url, tab.title)
    }

    fun dismiss() {
        asking = null
    }

    /** Makes the document the AI answers about from now on. */
    fun show(doc: PdfDoc) {
        current = doc
    }

    /** Forgets the chosen PDF (new chat, another chat, private-context switch or the user clears it). */
    fun clear() {
        current = null
        RagEngine.clear()
    }

    /** True while the tab still shows the same page that was tapped. Main thread only. */
    private fun stillOn(t: Target): Boolean =
        !t.tab.isHome && t.tab.pageError == null && t.tab.url == t.url

    /**
     * Reads a PDF's bytes from its tab and extracts its text. Returns null when that fails, the
     * page changes, extraction takes too long or the file cannot be parsed; it never throws a
     * parsing error back to the caller.
     */
    suspend fun load(t: Target): PdfDoc? {
        return try {
            if (!withContext(Dispatchers.Main) { stillOn(t) }) return null
            val bytes = try {
                t.tab.readPdfBytes()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                null
            } ?: return null
            if (!withContext(Dispatchers.Main) { stillOn(t) }) return null
            val url = t.url.ifBlank { t.tab.url }
            val title = t.title.ifBlank { t.tab.title }
            val doc = withTimeoutOrNull(LOAD_TIMEOUT_MS) {
                withContext(Dispatchers.Default) {
                    try {
                        PdfText.extract(bytes, url, title)
                    } catch (e: Throwable) {
                        null
                    }
                }
            } ?: return null
            if (withContext(Dispatchers.Main) { stillOn(t) }) doc else null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            null
        }
    }
}
