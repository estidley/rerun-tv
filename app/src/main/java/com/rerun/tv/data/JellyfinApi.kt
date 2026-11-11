package com.rerun.tv.data

import com.rerun.core.jellyfin.Jellyfin
import com.rerun.core.jellyfin.Jellyfin.objectOf
import com.rerun.core.jellyfin.Jellyfin.text
import com.rerun.core.jellyfin.Jellyfin.number
import com.rerun.core.jellyfin.Jellyfin.array
import com.rerun.core.model.MediaItem
import com.rerun.core.plex.Section
import com.rerun.core.plex.ServerUri
import com.rerun.core.plex.TokenRedaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/** User-scoped REST adapter. Never sends Sessions/Playing*, PlayedItems or UserData writes. */
class JellyfinApi(private val settings: Settings, private val http: OkHttpClient) {
    private suspend fun parse(text: String): JsonObject = withContext(Dispatchers.Default) {
        try {
            objectOf(text)
        } catch (_: IllegalArgumentException) {
            throw IOException("Jellyfin returned invalid response data")
        }
    }
    companion object {
        const val TOKEN_HEADER = "X-Emby-Token"
        fun normalizeBase(text: String): String {
            val url = text.trim().toHttpUrl()
            require(url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null) { "Enter a server address without credentials or query parameters" }
            require(url.isHttps || ServerUri.allowsCleartext(url.host)) { "Remote servers require HTTPS; local IP addresses can use HTTP" }
            require(url.encodedPath.split('/').none { it == "." || it == ".." })
            return url.toString().trimEnd('/')
        }
        fun trusted(base: String?, url: HttpUrl): Boolean {
            val expected = base?.let { runCatching { normalizeBase(it).toHttpUrl() }.getOrNull() } ?: return false
            val path = expected.encodedPath.trimEnd('/')
            return url.scheme == expected.scheme && url.host == expected.host && url.port == expected.port &&
                (url.encodedPath == path || url.encodedPath.startsWith("$path/"))
        }
        fun url(base: String, path: String): String {
            require(!path.startsWith("//") && '\\' !in path && '#' !in path) { "Invalid Jellyfin path" }
            val clean = TokenRedaction.stripQuery(path)
            val root = normalizeBase(base).toHttpUrl()
            val prefix = root.encodedPath.trimEnd('/')
            val result = when {
                clean.startsWith("https://") || clean.startsWith("http://") -> clean.toHttpUrl()
                prefix.isNotEmpty() && clean.startsWith("$prefix/") -> root.newBuilder().encodedPath("/").build().resolve(clean)!!
                else -> (normalizeBase(base) + "/" + clean.trimStart('/')).toHttpUrl()
            }
            require(result.username.isEmpty() && result.password.isEmpty() && trusted(base, result)) { "Jellyfin returned a URL outside the selected server" }
            return result.toString()
        }
    }

    suspend fun discover(): List<String> = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val found = linkedSetOf<String>()
        java.net.DatagramSocket().use { socket ->
            socket.broadcast = true
            socket.soTimeout = 300
            val message = "Who is JellyfinServer?".toByteArray(Charsets.UTF_8)
            socket.send(java.net.DatagramPacket(message, message.size, java.net.InetAddress.getByName("255.255.255.255"), 7359))
            val until = System.nanoTime() + 3_000_000_000L
            while (System.nanoTime() < until) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val packet = java.net.DatagramPacket(ByteArray(8192), 8192)
                try {
                    socket.receive(packet)
                    runCatching { objectOf(String(packet.data, 0, packet.length, Charsets.UTF_8)).text("Address")?.let(::normalizeBase) }
                        .getOrNull()?.let(found::add)
                } catch (_: java.net.SocketTimeoutException) { /* bounded discovery; manual entry always works */ }
            }
        }
        found.toList()
    }

    suspend fun request(base: String, path: String, body: JsonObject? = null, token: String? = settings.accountToken, method: String? = null): String {
        val clientInfo = "MediaBrowser Client=\"Rerun\", Device=\"Rerun TV\", DeviceId=\"${settings.clientId}\", Version=\"${com.rerun.tv.BuildConfig.VERSION_NAME}\""
        val b = Request.Builder().url(url(base, path)).header("Accept", "application/json").header("Authorization", clientInfo)
        if (token != null) b.header(TOKEN_HEADER, token)
        if (body != null) b.post(body.toString().toRequestBody("application/json".toMediaType()))
        else if (method == "DELETE") b.delete()
        val req = b.build()
        return suspendCancellableCoroutine { continuation ->
            val call = http.newCall(req)
            call.timeout().timeout(30, TimeUnit.SECONDS)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWith(Result.failure(IOException("Jellyfin connection failed")))
                }
                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching { response.use {
                        if (!it.isSuccessful) throw IOException(when (it.code) {
                            401, 403 -> "Jellyfin denied access. Check your sign-in and library/playback permissions."
                            else -> "Jellyfin request failed (HTTP ${it.code})"
                        })
                        val source = it.body.source()
                        source.request(8L * 1024 * 1024 + 1)
                        if (source.buffer.size > 8L * 1024 * 1024) throw IOException("Jellyfin response is too large")
                        it.body.string()
                    } }
                    if (continuation.isActive) continuation.resumeWith(result)
                }
            })
        }
    }

    suspend fun server(base: String): JsonObject = parse(request(base, "/System/Info/Public", token = null)).also {
        require(it.text("Id") != null && it.text("ServerName") != null) { "This address did not return Jellyfin server information" }
    }
    suspend fun login(base: String, username: String, password: String): JsonObject =
        parse(request(base, "/Users/AuthenticateByName", buildJsonObject { put("Username", username); put("Pw", password) }, token = null))
    suspend fun quickEnabled(base: String) = request(base, "/QuickConnect/Enabled", token = null).trim() == "true"
    suspend fun quickStart(base: String) = parse(request(base, "/QuickConnect/Initiate", buildJsonObject {}, token = null))
    suspend fun quickState(base: String, secret: String) = parse(request(base, "/QuickConnect/Connect?Secret=${encode(secret)}", token = null))
    suspend fun quickLogin(base: String, secret: String) = parse(request(base, "/Users/AuthenticateWithQuickConnect", buildJsonObject { put("Secret", secret) }, token = null))

    private fun user() = Jellyfin.id(requireNotNull(settings.jellyfinUserId) { "Sign in to Jellyfin again" })
    private suspend fun base() = requireNotNull(settings.serverBase()) { "Choose a Jellyfin server" }
    suspend fun libraries(): List<Section> = parse(request(base(), "/Users/${user()}/Views")).array("Items").mapNotNull { row ->
        val type = when (row.text("CollectionType")) {
            "movies", "homevideos" -> "movie"
            "tvshows" -> "show"
            "music" -> "artist"
            null, "mixed" -> "mixed"
            else -> return@mapNotNull null
        }
        Section(Jellyfin.id(row.text("Id") ?: return@mapNotNull null), type, row.text("Name") ?: "Library")
    }.filter { it.type != "movie" || it.key.isNotBlank() }

    suspend fun rows(parent: String? = null, types: String, visit: suspend (List<JsonObject>, Int, Int) -> Unit) {
        val base = base()
        var start = 0
        val seen = HashSet<String>()
        while (true) {
            val parentQuery = parent?.let { "&ParentId=${Jellyfin.id(it)}" }.orEmpty()
            val result = parse(request(base, "/Items?UserId=${user()}$parentQuery&Recursive=true&IncludeItemTypes=$types" +
                "&StartIndex=$start&Limit=200&SortBy=SortName&SortOrder=Ascending&EnableUserData=false" +
                "&Fields=ProviderIds,Genres,Tags,Studios,MediaSources,MediaStreams,Overview,DateCreated"))
            val page = result.array("Items")
            val count = result.number("TotalRecordCount") ?: throw IOException("Jellyfin returned an incomplete library page")
            require(count in 0..Int.MAX_VALUE.toLong() && result["Items"] is JsonArray &&
                (result["Items"] as JsonArray).size == page.size) { "Jellyfin returned an invalid library page" }
            val total = count.toInt()
            if (page.isEmpty()) { require(start >= total) { "Jellyfin library scan stopped before all items arrived" }; break }
            require(start.toLong() + page.size <= total) { "Jellyfin library changed during paging; retry the scan" }
            page.forEach { require(seen.add(Jellyfin.id(requireNotNull(it.text("Id"))))) { "Jellyfin library changed during paging; retry the scan" } }
            start += page.size
            visit(page, start, total)
            if (start >= total) break
        }
    }

    suspend fun catalog(libraries: List<Section>, music: Boolean, progress: suspend (SyncProgress) -> Unit): List<MediaItem> {
        val shows = HashMap<String, JsonObject>()
        val items = ArrayList<JsonObject>()
        for (library in libraries) {
            if (library.type == "artist" && !music) continue
            val types = when (library.type) { "artist" -> "Audio,MusicAlbum,MusicArtist"; "show" -> "Series,Episode"; "mixed" -> if (music) "Movie,Video,Series,Episode,Audio,MusicAlbum,MusicArtist" else "Movie,Video,Series,Episode"; else -> "Movie,Video" }
            rows(library.key, types) { page, done, total ->
                page.forEach { if (it.text("Type") in setOf("Series", "MusicAlbum", "MusicArtist")) shows[Jellyfin.id(requireNotNull(it.text("Id")))] = it else items += it }
                progress(SyncProgress("Reading ${library.title}", done, total))
            }
        }
        val collections = HashMap<String, MutableSet<String>>()
        // Box-set membership is a relationship, not a field on every movie. Only retain imported IDs.
        val imported = (items + shows.values).mapNotNull { it.text("Id")?.let(Jellyfin::id) }.toHashSet()
        val boxes = ArrayList<JsonObject>()
        rows(types = "BoxSet") { page, _, _ -> boxes += page }
        for (box in boxes) {
            val name = box.text("Name") ?: continue
            rows(requireNotNull(box.text("Id")), "Movie,Video,Series,Episode") { page, _, _ ->
                page.forEach { row -> Jellyfin.id(requireNotNull(row.text("Id"))).takeIf { it in imported }?.let { collections.getOrPut(it) { linkedSetOf() }.add(name) } }
            }
        }
        return items.mapNotNull { Jellyfin.item(it, shows, collections) }.distinctBy { it.key }
    }

    suspend fun item(key: String) = parse(request(base(), "/Users/${user()}/Items/${Jellyfin.id(key)}"))
    suspend fun playback(key: String, request: JsonObject) = parse(request(base(), "/Items/${Jellyfin.id(key)}/PlaybackInfo", request))
    suspend fun stopEncoding(base: String, token: String, playSession: String) {
        request(base, "/Videos/ActiveEncodings?DeviceId=${encode(settings.clientId)}&PlaySessionId=${encode(playSession)}", token = token, method = "DELETE")
    }
    private fun encode(value: String) = java.net.URLEncoder.encode(value, "UTF-8")
}
