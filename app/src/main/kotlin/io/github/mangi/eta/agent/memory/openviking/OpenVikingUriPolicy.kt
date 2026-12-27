package io.github.mangi.eta.agent.memory.openviking

import org.json.JSONArray
import org.json.JSONObject

internal object OpenVikingUriPolicy {
    // Match the native content/read boundary. SVG and TypeScript .ts remain text.
    private val binaryExtensions = setOf(
        "pyc", "pyo", "pyd", "so", "dll", "dylib", "exe", "bin", "iso", "img", "db", "sqlite", "sqlite3",
        "zip", "tar", "gz", "rar", "7z", "pdf", "doc", "docx", "ppt", "pptx", "xls", "xlsx", "class", "jar", "war", "ear",
        "png", "jpg", "jpeg", "gif", "bmp", "webp", "tiff", "tif", "ico", "dib", "icns", "sgi", "jp2",
        "mp3", "wav", "ogg", "flac", "aac", "m4a", "opus", "ac3", "wma", "mid", "midi",
        "mp4", "avi", "mov", "mkv", "webm", "flv", "wmv", "mpg", "mpeg",
    )

    fun isBinary(uri: String) = uri.substringAfterLast('/').substringAfterLast('.', "").lowercase() in binaryExtensions

    // Only the native persisted memory image layout. Temp uploads, arbitrary files and
    // remote URLs must never enter the model's image channel through a retrieved link.
    private val memoryImage = Regex(
        """^viking://buckets/user/[a-zA-Z0-9_.@-]+/memory/\d{4}/\d{2}/\d{2}/[0-9a-f]{16}\.(?:jpg|png|webp|gif|bmp|heic|heif|avif)$""",
    )

    fun isMemoryImage(uri: String) = memoryImage.matches(uri) && runCatching { validate(uri) == uri }.getOrDefault(false)

    fun validate(raw: String): String {
        if (raw == "viking://") return raw
        require(raw.length in 10..2048 && raw.startsWith("viking://"))
        // No encoded traversal, authority confusion, query, or alternate scheme handling.
        require(raw.none { it.isISOControl() || it in "%\\?#<>\"" })
        val path = raw.removePrefix("viking://").trimEnd('/')
        require(path.substringBefore('/') in setOf("~", "user", "agent", "resources", "system", "buckets"))
        require(path.split('/').none { it.isBlank() || it == "." || it == ".." })
        return raw.trimEnd('/')
    }

    fun entries(value: Any?): JSONArray = when (value) {
        is JSONArray -> value
        is JSONObject -> value.optJSONArray("entries") ?: value.optJSONArray("items") ?: value.optJSONArray("files") ?: JSONArray()
        else -> JSONArray()
    }

    // Only called with a listing reached from ~/memories or ~/peers/<actor>/memories.
    // Never trust a mode bit, a bare URI from a search hit, or an arbitrary stat call.
    fun verifiedForgetTarget(raw: String, actorPeer: String, listing: Any?): String {
        val uri = validate(raw)
        require(actorPeer.isNotBlank() && uri.contains("/memories/"))
        require(uri.substringAfter("/memories/").split('/').none { it.startsWith('.') })
        require(uri.substringAfterLast('/').lowercase() !in setOf("profile.md", "soul.md", "identity.md"))
        val entries = entries(listing)
        val match = (0 until entries.length()).mapNotNull(entries::optJSONObject).singleOrNull { entry ->
            val listed = runCatching { validate(entry.optString("uri")) }.getOrNull() ?: return@singleOrNull false
            val access = entry.optString("access")
            val writable = access in setOf("write", "manage")
            if (entry.has("access") && !writable) return@singleOrNull false
            val owner = entry.optString("peer_id", entry.optString("actor_peer"))
            val actor = isActorMemoryPath(listed, actorPeer) && (owner.isEmpty() || owner == actorPeer)
            val shared = writable && Regex("^viking://(?:~|user/[^/]+)/memories/.+").matches(listed)
            val sameEntry = uri == listed || uri == userAlias(listed) ||
                (actor && canonicalPeerAliasMatch(uri, listed, actorPeer))
            val flags = listOf("isDir", "is_dir", "is_directory").filter(entry::has).map(entry::opt)
            val isFile = flags.all { it == false } && (flags.isNotEmpty() || entry.optString("type") == "file") &&
                entry.optString("type") !in setOf("directory", "dir")
            sameEntry && isFile && (actor || shared)
        }
        require(match != null) { "Writable memory file is not verifiable" }
        return validate(match.optString("uri"))
    }

    private fun userAlias(uri: String) = uri.replace(Regex("^viking://user/[^/]+/"), "viking://~/")

    /** Descend only through an actual directory returned by the authenticated parent listing.
     * This permits nested files without trusting caller-supplied account/actor path segments. */
    fun forgetChildDirectory(raw: String, listing: Any?): String? {
        val target = validate(raw)
        val targetPrefix = target.substringBefore("/memories")
        val targetSuffix = target.substringAfter("/memories", "")
        val entries = entries(listing)
        return (0 until entries.length()).mapNotNull(entries::optJSONObject).mapNotNull { entry ->
            if (entry.optString("access") !in setOf("", "container", "read", "write", "manage")) return@mapNotNull null
            if (entry.opt("isDir") == false || entry.opt("is_dir") == false || entry.optString("type") == "file") return@mapNotNull null
            if (entry.opt("isDir") != true && entry.opt("is_dir") != true && entry.opt("is_directory") != true &&
                entry.optString("type") !in setOf("dir", "directory")) return@mapNotNull null
            val directory = runCatching { validate(entry.optString("uri")) }.getOrNull() ?: return@mapNotNull null
            directory.takeIf {
                val directorySuffix = it.substringAfter("/memories", "")
                val directoryPrefix = it.substringBefore("/memories", "")
                directorySuffix.isNotEmpty() && targetSuffix.startsWith("$directorySuffix/") &&
                    (directoryPrefix == targetPrefix || userAlias(it).substringBefore("/memories") == targetPrefix)
            }
        }.singleOrNull()
    }

    private fun isActorMemoryPath(uri: String, actorPeer: String): Boolean =
        uri.startsWith("viking://~/peers/$actorPeer/memories/") ||
            uri.startsWith("viking://agent/$actorPeer/memories/") ||
            Regex("^viking://user/[^/]+/peers/${Regex.escape(actorPeer)}/memories/.+").matches(uri)

    private fun canonicalPeerAliasMatch(requested: String, listed: String, actorPeer: String): Boolean {
        if (!isActorMemoryPath(listed, actorPeer)) return false
        val marker = "/peers/$actorPeer/memories/"
        val suffix = listed.substringAfter(marker, "")
        return suffix.isNotBlank() && (requested == "viking://~/peers/$actorPeer/memories/$suffix" ||
            requested == "viking://agent/$actorPeer/memories/$suffix")
    }
}
