package com.poscafe.pos.data.remote

import kotlinx.serialization.json.JsonObject
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.QueryMap

/**
 * AI-2 (ADR-S102) manager inbox: loss-prevention cases, acted on as the signed-in person (their own bearer token, like
 * [CrmApi]). Online only; nothing is stored on the device.
 */
interface LpApi {

    @GET("loss-prevention/cases")
    suspend fun cases(@Header("Authorization") auth: String, @QueryMap query: Map<String, String>): JsonObject

    @POST("loss-prevention/cases/{id}/acknowledge")
    suspend fun acknowledge(@Header("Authorization") auth: String, @Path("id") id: String, @Body body: JsonObject): JsonObject

    @POST("loss-prevention/cases/{id}/assign")
    suspend fun assign(@Header("Authorization") auth: String, @Path("id") id: String, @Body body: JsonObject): JsonObject
}
