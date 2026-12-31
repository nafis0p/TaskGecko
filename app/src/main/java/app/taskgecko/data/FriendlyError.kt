package app.taskgecko.data

import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import javax.net.ssl.SSLException

private fun sentenceCase(text: String): String =
    text.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.US) else it.toString() }

/**
 * Turns low-level network, DNS and HTTP errors into a short message for the screen. The original
 * exception should still be written to the debug log so a report keeps the technical detail.
 */
fun friendlyNetworkError(error: Throwable, fallback: String, subject: String = "the server"): String {
    val raw = error.message.orEmpty().trim()
    val lower = raw.lowercase(Locale.US)
    val code = Regex("HTTP\\s+(\\d{3})").find(raw)?.groupValues?.getOrNull(1)
    return when {
        error is UnknownHostException ||
            lower.contains("unable to resolve host") ||
            lower.contains("no address associated with hostname") ||
            lower.contains("nodename nor servname") ||
            lower.contains("name or service not known") ||
            lower.contains("failed to connect") ||
            lower.contains("connection refused") ||
            lower.contains("connectexception") ||
            lower.contains("network is unreachable") ||
            lower.contains("no route to host") ->
            "Couldn't reach $subject. Check your internet connection and try again."
        error is SocketTimeoutException ||
            lower.contains("timeout") ||
            lower.contains("timed out") ->
            sentenceCase(subject) + " took too long to respond. Check your connection and try again."
        error is SSLException || lower.contains("ssl") || lower.contains("certificate") ->
            "Could not make a secure connection to $subject. Check your connection and try again."
        code != null && (lower.contains("http") || lower.contains("replied")) ->
            sentenceCase(subject) + " returned an error (HTTP $code). Please try again later."
        raw.isBlank() -> fallback
        error is IOException && !looksLikeFriendlyMessage(lower) ->
            "Couldn't connect to $subject. Check your connection and try again."
        else -> sanitizeDisplayText(raw, 300)
    }
}

private fun looksLikeFriendlyMessage(lower: String): Boolean {
    val prefixes = listOf(
        "enter ", "use ", "the ", "this ", "that ", "no ", "fill ", "check ",
        "type ", "could not import", "couldn't ", "mcp registry ", "oauth ",
        "sign-in", "update ", "add ", "choose ", "invalid ",
    )
    return prefixes.any { lower.startsWith(it) }
}
