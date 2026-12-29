package com.sharedpool.dnstt.data

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream

/** The profile file format. It includes credentials, so it can connect as-is. */
object ProfileTransfer {
    private const val TYPE = "sharedpool-profile"
    private const val VERSION = 1
    private const val MAX_BYTES = 1 shl 20

    fun encode(profile: Profile): String = JSONObject().apply {
        put("type", TYPE)
        put("version", VERSION)
        put("profile", profile.toJson())
    }.toString(2)

    fun decode(text: String): Profile {
        val root = runCatching { JSONObject(text) }.getOrNull()
        require(root != null && root.optString("type") == TYPE) { "not a SharedPool profile file" }
        require(root.optInt("version") <= VERSION) { "file is from a newer app version" }
        val body = requireNotNull(root.optJSONObject("profile")) { "file has no profile" }
        require(body.has("clones") && body.has("resolvers")) { "profile is incomplete" }
        return Profile.fromJson(body)
    }

    fun readLimited(input: InputStream): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            require(out.size() <= MAX_BYTES) { "file is too large" }
        }
        return out.toString("UTF-8")
    }
}
