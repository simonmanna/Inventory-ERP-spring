package com.poscafe.pos.data.remote

import kotlinx.serialization.json.JsonObject
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.Query

/** Figures of the whole shop, read online with the person's own bearer token, and how old they are. */
interface WholeShopApi {
    /** `{"readOnly": false, "dataAsOf": null}`; a copy of the shop's server says how far it has come. Older servers: 404. */
    @GET("server/mode")
    suspend fun mode(): JsonObject

    @GET("pos/reports/sales-summary")
    suspend fun sales(
        @Header("Authorization") auth: String,
        @Query("fromDate") from: String,
        @Query("toDate") to: String,
        @Query("groupBy") groupBy: String = "day",
    ): JsonObject

    /** With the cost of the goods and the expenses; needs `sales:cost:read` as well. */
    @GET("pos/reports/profit-loss")
    suspend fun profit(
        @Header("Authorization") auth: String,
        @Query("fromDate") from: String,
        @Query("toDate") to: String,
    ): JsonObject
}
