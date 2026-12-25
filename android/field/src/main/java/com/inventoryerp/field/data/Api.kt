package com.inventoryerp.field.data

import com.inventoryerp.field.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/** The server answered no. [message] is its own words. */
class ApiException(val status: Int, message: String, val code: String? = null) : Exception(message) {
    val blocked: Boolean get() = code == BLOCKED

    companion object {
        const val BLOCKED = "FIELD_DEVICE_BLOCKED"
    }
}

/** Which addresses the app talks to: HTTPS only. A debug build also takes plain HTTP to this phone, for tests. */
object ServerAddress {
    fun of(typed: String): HttpUrl? {
        val t = typed.trim().trimEnd('/')
        if (t.isEmpty()) return null
        val url = (if ("://" in t) t else "https://$t").toHttpUrlOrNull() ?: return null
        if (!url.isHttps && !(BuildConfig.DEBUG && url.host in setOf("localhost", "127.0.0.1", "10.0.2.2"))) return null
        // Only the name was given: the ERP's usual path
        return if (url.encodedPath == "/") url.newBuilder().encodedPath("/api/v1").build() else url
    }
}

/** Calls to the ERP. Knows nothing about sessions; see [Phone]. */
class Api(private val client: OkHttpClient = client()) {

    suspend fun call(
        server: String, method: String, path: String, headers: Map<String, String>, body: JsonObject? = null, file: ByteArray? = null,
    ): JsonElement = withContext(Dispatchers.IO) {
        val base = ServerAddress.of(server) ?: throw IOException("Not a server address")
        val (route, query) = path.split('?', limit = 2).let { it[0] to it.getOrNull(1) }
        val content: RequestBody? = when {
            file != null -> MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("file", "photo.jpg", file.toRequestBody("image/jpeg".toMediaType())).build()
            method == "GET" -> null
            else -> (body ?: JsonObject(emptyMap())).toString().toRequestBody("application/json".toMediaType())
        }
        val request = Request.Builder()
            .url(base.newBuilder().addPathSegments(route.trimStart('/')).query(query).build())
            .method(method, content)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .build()
        client.newCall(request).execute().use { r ->
            val text = r.body?.string().orEmpty()
            val parsed = runCatching { json.parseToJsonElement(text) }.getOrNull()
            if (r.isSuccessful) return@use parsed ?: throw IOException("Not an answer of the ERP")
            val o = parsed as? JsonObject
            // A proxy or a hotel's Wi-Fi page is not the ERP saying no
            if (o == null || "statusCode" !in o && "message" !in o) throw IOException("No answer of the ERP (${r.code})")
            throw ApiException(r.code, message(o["message"]) ?: "HTTP ${r.code}", o.text("code"))
        }
    }

    private fun message(m: JsonElement?): String? = when (m) {
        is JsonArray -> m.mapNotNull { (it as? JsonPrimitive)?.content }.joinToString("; ")
        is JsonNull, null -> null
        is JsonPrimitive -> m.content
        else -> null
    }

    companion object {
        fun client(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).writeTimeout(120, TimeUnit.SECONDS)
            .followRedirects(false) // a redirect could take the session to another address
            .build()
    }
}
