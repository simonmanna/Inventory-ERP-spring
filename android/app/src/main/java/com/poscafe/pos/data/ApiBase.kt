package com.poscafe.pos.data

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

/**
 * Review L6: every Retrofit client is built on one fixed placeholder base, and each request is re-rooted on the
 * server address configured *now* — scheme, host, port and base path. Before, only the host was swapped and the path
 * kept the base the client was first built with, so moving to a server behind another path prefix needed a restart.
 */
object ApiBase {
    const val PLACEHOLDER = "http://pos.invalid/__api__/"
    private const val PLACEHOLDER_PATH = "/__api__/"

    /** [request] (built on [PLACEHOLDER]) moved under [server], e.g. `https://erp.example.com/api/v1/`. */
    fun reroot(request: HttpUrl, server: HttpUrl): HttpUrl {
        val path = request.encodedPath
        val relative = if (path.startsWith(PLACEHOLDER_PATH)) path.removePrefix(PLACEHOLDER_PATH) else path.removePrefix("/")
        val basePath = server.encodedPath.let { if (it.endsWith("/")) it else "$it/" }
        return server.newBuilder()
            .encodedPath(basePath + relative)
            .encodedQuery(request.encodedQuery)
            .encodedFragment(null)
            .build()
    }

    /** The placeholder as an [HttpUrl], for tests. */
    val placeholderUrl: HttpUrl get() = PLACEHOLDER.toHttpUrl()
}
