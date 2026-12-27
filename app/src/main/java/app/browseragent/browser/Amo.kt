package app.browseragent.browser

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** One screenshot or preview image of an add-on on Mozilla's add-on site. */
class AmoPreview(
    val caption: String,
    val thumbnailUrl: String,
    val imageUrl: String,
)

/** One add-on from the Mozilla add-on site, with the address of the file to install. */
class AmoAddon(
    val guid: String,
    val slug: String,
    val name: String,
    val summary: String,
    val xpiUrl: String,
    val version: String,
    val users: Long,
    val description: String = "",
    val iconUrl: String = "",
    val homepageUrl: String = "",
    val authors: String = "",
    val rating: Double = 0.0,
    val ratingCount: Long = 0,
    val reviewsUrl: String = "",
    val previews: List<AmoPreview> = emptyList(),
)

/**
 * Mozilla's add-on site (addons.mozilla.org). Only add-ons that work in Firefox on Android are
 * listed (the app=android filter), so everything shown here can be installed in this browser.
 */
object Amo {
    private const val BASE = "https://addons.mozilla.org/api/v5/addons/"
    private val client = OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).build()

    /** The most used add-ons for Android. */
    suspend fun popular(): List<AmoAddon> =
        list("search/?app=android&type=extension&sort=users&page_size=20&lang=en-US")

    suspend fun search(query: String): List<AmoAddon> =
        list("search/?app=android&type=extension&page_size=20&lang=en-US&q=" + URLEncoder.encode(query, "UTF-8"))

    /** One add-on by its short name on the site, for example ublock-origin. */
    suspend fun bySlug(slug: String): AmoAddon? = withContext(Dispatchers.IO) {
        val body = fetch(BASE + "addon/" + slug + "/?lang=en-US") ?: return@withContext null
        try {
            parseOne(Json.parseToJsonElement(body).jsonObject)
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun list(path: String): List<AmoAddon> = withContext(Dispatchers.IO) {
        val body = fetch(BASE + path) ?: return@withContext emptyList()
        try {
            val results = Json.parseToJsonElement(body).jsonObject["results"] as? JsonArray
            results?.mapNotNull { (it as? JsonObject)?.let(::parseOne) } ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun fetch(url: String): String? = try {
        client.newCall(Request.Builder().url(url).header("Accept", "application/json").build()).execute().use {
            if (it.isSuccessful) it.body?.string() else null
        }
    } catch (e: Exception) {
        null
    }

    /** Reads a preview image (resized down on decode) from Mozilla's add-on site. */
    suspend fun loadImage(url: String): Bitmap? = withContext(Dispatchers.IO) {
        if (!url.startsWith("https://") && !url.startsWith("http://")) return@withContext null
        try {
            client.newCall(
                Request.Builder().url(url).header("Accept", "image/*").build(),
            ).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val bytes = response.body?.bytes() ?: return@use null
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@use null
                var sample = 1
                while (bounds.outWidth / sample > 1200 || bounds.outHeight / sample > 1200) sample *= 2
                val options = BitmapFactory.Options().apply { inSampleSize = sample }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            }
        } catch (e: Exception) {
            null
        }
    }

    // Texts come as plain strings, or as an object per language when no language was asked for.
    private fun text(e: JsonElement?): String = when (e) {
        is JsonPrimitive -> e.contentOrNull.orEmpty()
        is JsonObject -> (e.values.firstOrNull() as? JsonPrimitive)?.contentOrNull.orEmpty()
        else -> ""
    }

    private fun previews(o: JsonObject): List<AmoPreview> {
        val array = o["previews"] as? JsonArray ?: return emptyList()
        return array.mapNotNull { element ->
            val p = element as? JsonObject ?: return@mapNotNull null
            val thumbnail = (p["thumbnail_url"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val full = (p["image_url"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            if (thumbnail.isBlank() && full.isBlank()) return@mapNotNull null
            AmoPreview(
                caption = text(p["caption"]),
                thumbnailUrl = thumbnail.ifBlank { full },
                imageUrl = full.ifBlank { thumbnail },
            )
        }
    }

    private fun parseOne(o: JsonObject): AmoAddon? {
        val version = o["current_version"] as? JsonObject
        val file = version?.get("file") as? JsonObject
        val xpi = (file?.get("url") as? JsonPrimitive)?.contentOrNull
            ?: text(o["install_url"]).takeIf { it.isNotBlank() }
            ?: return null
        val ratings = o["ratings"] as? JsonObject
        val authors = (o["authors"] as? JsonArray)
            ?.mapNotNull { el ->
                val a = el as? JsonObject ?: return@mapNotNull null
                text(a["name"]).takeIf { it.isNotBlank() }
            }
            ?.distinct()
            ?.joinToString(", ")
            .orEmpty()
        val homepage = ((o["homepage"] as? JsonObject)?.get("url")
            ?.let { text(it) } ?: text(o["homepage"])).orEmpty()
        return AmoAddon(
            guid = text(o["guid"]),
            slug = text(o["slug"]),
            name = text(o["name"]),
            summary = text(o["summary"]),
            xpiUrl = xpi,
            version = text(version?.get("version")),
            users = (o["average_daily_users"] as? JsonPrimitive)?.longOrNull ?: 0L,
            description = text(o["description"]),
            iconUrl = text(o["icon_url"]),
            homepageUrl = homepage,
            authors = authors,
            rating = (ratings?.get("average") as? JsonPrimitive)?.doubleOrNull ?: 0.0,
            ratingCount = (ratings?.get("count") as? JsonPrimitive)?.longOrNull ?: 0L,
            reviewsUrl = text(o["ratings_url"]),
            previews = previews(o),
        )
    }
}
