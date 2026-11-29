package com.poscafe.pos.data.remote

import kotlinx.serialization.Serializable
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query

/**
 * ADR-S096 relay routes: this device pulls the kitchen tickets of the printers it serves (its branch), prints them on
 * the LAN and reports the outcome. Auth = X-Device-Token (OkHttp interceptor). An older server answers 404: the relay
 * then stays idle.
 */
interface PrintRelayApi {
    @GET("pos/print-jobs/relay")
    suspend fun pull(@Query("limit") limit: Int = 10): List<RelayJob>

    @POST("pos/print-jobs/relay/{id}/ack")
    suspend fun ack(@Path("id") id: String, @Body body: Map<String, String> = emptyMap()): RelayJobState

    @POST("pos/print-jobs/relay/{id}/fail")
    suspend fun fail(@Path("id") id: String, @Body body: RelayFail): RelayJobState
}

@Serializable
data class RelayPrinter(val id: String, val name: String? = null, val connection: String? = null, val kind: String? = null)

@Serializable
data class RelayJob(
    val id: String,
    val kotNumber: Int? = null,
    val escposBase64: String,
    val printer: RelayPrinter,
)

@Serializable
data class RelayJobState(val id: String, val status: String)

@Serializable
data class RelayFail(val error: String)
