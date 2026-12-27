package com.inventoryerp.field.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.math.BigDecimal

val json = Json { ignoreUnknownKeys = true }

fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.takeIf { it.isNotBlank() }
fun JsonObject.int(key: String): Int? = text(key)?.toBigDecimalOrNull()?.toInt()
fun JsonObject.flag(key: String): Boolean = text(key) == "true"
fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
fun JsonObject.list(key: String): List<JsonObject> = (this[key] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }

/** One job as the operator sees it. */
@Serializable
data class Job(
    /** The name the operator wrote. */
    val customer: String = "",
    val phone: String = "",
    val site: String = "",
    val stone: String = "",
    /** The product behind [stone] when it was chosen from the list. */
    val stoneId: String? = null,
    /** `20`, `30` (mm) or [UNSURE]; null while nobody answered. */
    val thickness: String? = null,
    val notes: String = "",
    val unit: String = "m",
    val groups: List<Group> = emptyList(),
    /** Whom the operator wants to quote it; only sent with a new job. */
    val salespersonId: String? = null,
    /** The customer chosen from the list, whose name is [linkedCustomer]; only sent with a new job. */
    val partnerId: String? = null,
    // From the office, only shown
    val linkedCustomer: String? = null,
    val siteName: String? = null,
    val instructions: String? = null,
    val plannedDate: String? = null,
    val versionNo: Int = 1,
    /** What sales asked about the version before this one, who asked, and the rows it is about. */
    val question: String? = null,
    val askedBy: String? = null,
    val askedRows: List<String> = emptyList(),
    /** The operator's words to it; they go out with the submit. */
    val answer: String = "",
) {
    val title: String get() = linkedCustomer ?: customer
    val place: String get() = siteName ?: site

    /** `20 mm`; null while it is open or nobody knows. */
    val thicknessText: String? get() = thickness?.takeIf { it != UNSURE }?.let { "$it mm" }

    /** The same job for the server: the header and rows, without ids or anything the server adds. */
    fun sameAs(o: Job): Boolean = fingerprint() == o.fingerprint()

    private fun fingerprint(): List<Any?> = listOf(customer.trim(), phone.trim(), site.trim(), stone.trim(), notes.trim(), unit, thickness) +
        groups.flatMap { g ->
            listOf(g.name.trim()) + g.rows.map { r ->
                listOf(Measure.plain(r.a), Measure.plain(r.b), r.pieces, r.guessed, r.run, r.label?.trim())
            }
        }

    /** Why this job cannot be sent yet; empty when it can. */
    fun missing(): List<String> {
        val t = Measure.totals(unit, groups)
        return buildList {
            if (title.isBlank()) add(NO_CUSTOMER)
            if (thickness == null) add(NO_THICKNESS)
            if (t.rows == 0) add(NO_ROWS)
            if (t.rows > 0 && groups.any { it.rows.isEmpty() }) add(EMPTY_GROUP)
            if (t.guessed > 0) add(GUESSED)
            if (t.toCheck > 0) add(UNCHECKED)
        }
    }

    /** The notes with the answer to a question, for when the job goes on as another one. */
    val notesWithAnswer: String get() = listOf(notes, answer).filter { it.isNotBlank() }.joinToString("\n")

    fun request(): Map<String, JsonElement> = buildJsonObject {
        put("prospectName", customer.trim().ifEmpty { null })
        put("prospectPhone", phone.trim().ifEmpty { null })
        put("siteText", site.trim().ifEmpty { null })
        put("stone", stone.trim().ifEmpty { null })
        // Only when there is one: a request of an older app that is sent again must stay the same, and the server lets go of
        // the product by itself when the stone's name changes
        stoneId?.let { put("stoneProductId", it) }
        thickness?.let { put("thickness", it) }
        put("notes", notes.trim().ifEmpty { null })
        put("unit", unit)
        put("groups", buildJsonArray { groups.forEach { add(group(it)) } })
    }

    private fun group(g: Group): JsonObject {
        val checks = Measure.warnings(unit, g.rows)
        return buildJsonObject {
            put("id", g.id)
            put("name", g.name.trim())
            put("rows", buildJsonArray {
                g.rows.forEachIndexed { i, r ->
                    add(buildJsonObject {
                        put("id", r.id)
                        put("sideA", JsonPrimitive(r.a))
                        put("sideB", JsonPrimitive(r.b))
                        put("pieces", r.pieces)
                        put("piecesSource", r.source)
                        put("runSide", r.run)
                        put("label", r.label)
                        put("originalText", r.originalText)
                        put("sourceRowId", r.sourceRowId)
                        put("acknowledged", checks[i].isNotEmpty() && r.accepted.containsAll(checks[i]))
                    })
                }
            })
        }
    }

    /** The sizes as a message sales can also paste into the ERP. */
    fun asText(): String = buildString {
        if (title.isNotBlank()) appendLine(title)
        if (place.isNotBlank()) appendLine(place)
        listOfNotNull(stone.ifBlank { null }, thicknessText).takeIf { it.isNotEmpty() }?.let { appendLine(it.joinToString(", ")) }
        groups.forEach { g ->
            appendLine()
            appendLine(g.name)
            g.rows.forEach { r ->
                append(r.sideA).append(" * ").append(r.sideB)
                if (!r.guessed) append(" ").append(r.pieces).append("pcs")
                r.label?.let { append(" ").append(it) }
                appendLine()
            }
        }
    }.trim()

    companion object {
        const val NO_CUSTOMER = "no_customer"
        const val UNSURE = "unsure"
        const val NO_THICKNESS = "no_thickness"
        const val NO_ROWS = "no_rows"
        const val EMPTY_GROUP = "empty_group"
        const val GUESSED = "guessed"
        const val UNCHECKED = "unchecked"

        /** A sheet as the server returns it. */
        fun of(sheet: JsonObject): Job {
            val v = sheet.obj("version") ?: JsonObject(emptyMap())
            return Job(
                customer = sheet.text("prospectName").orEmpty(),
                phone = sheet.text("prospectPhone").orEmpty(),
                site = sheet.text("siteText").orEmpty(),
                stone = sheet.text("stone").orEmpty(),
                stoneId = sheet.text("stoneProductId"),
                thickness = sheet.text("thickness"),
                notes = sheet.text("notes").orEmpty(),
                unit = v.text("unit") ?: "m",
                groups = v.list("groups").map { g ->
                    Group(g.text("id")!!, g.text("name").orEmpty(), g.list("rows").map { r ->
                        Row(
                            id = r.text("id")!!, sideA = number(r, "sideA"), sideB = number(r, "sideB"), pieces = r.int("pieces") ?: 1,
                            source = r.text("piecesSource") ?: Row.INFERRED, runSide = r.text("runSide"), label = r.text("label"),
                            originalText = r.text("originalText"), sourceRowId = r.text("sourceRowId"),
                            accepted = if (r.text("acknowledgedAt") == null) emptyList()
                            else (r["warnings"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content },
                        )
                    })
                },
                salespersonId = sheet.text("salespersonId"),
                linkedCustomer = sheet.text("partnerName"),
                siteName = sheet.text("siteName"),
                instructions = sheet.text("instructions"),
                plannedDate = sheet.text("plannedDate")?.take(10),
                versionNo = v.int("versionNo") ?: 1,
                question = v.text("correctionReason")?.takeIf { v.text("askedById") != null },
                askedBy = v.text("askedByName"),
                askedRows = v.list("askedRows").map { r ->
                    val size = "\u2066${number(r, "sideA")} × ${number(r, "sideB")} · ${r.int("pieces")}\u2069"
                    "${r.text("group").orEmpty()} ${r.int("row")}: $size" + r.text("label")?.let { " · $it" }.orEmpty()
                },
                answer = v.text("answer").orEmpty(),
            )
        }

        private fun number(r: JsonObject, key: String) = Measure.plain(BigDecimal(r.text(key)!!))
    }
}
