package com.inventoryerp.field.data

import com.inventoryerp.field.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.SecureRandom
import java.util.UUID

/** Signed in once; the session may be gone, the person stays until they sign out. */
@Serializable
data class Person(
    val server: String, val organization: String, val email: String, val id: String, val name: String,
    val access: String? = null, val refresh: String? = null,
) {
    val signedIn: Boolean get() = refresh != null
}

@Serializable
data class Colleague(val id: String, val name: String)

/** One entry of a list the phone keeps to choose from: a stone, or a customer with their phone number. */
@Serializable
data class Choice(val id: String, val name: String, val phone: String? = null)

/** Up to [most] customers whose name has every word typed, or whose number has the digits typed; none for less than two letters. */
fun List<Choice>.matching(typed: String, most: Int = 4): List<Choice> {
    val t = typed.trim().lowercase()
    if (t.length < 2) return emptyList()
    if (t.any(Char::isLetter)) {
        val words = t.split(Regex("\\s+"))
        return filter { c -> c.name.lowercase().let { n -> words.all { it in n } } }.take(most)
    }
    // 0772…, +256 772… and 256772… are one number
    val digits = t.filter(Char::isDigit).trimStart('0').takeLast(9)
    return if (digits.length < 3) emptyList() else filter { digits in it.phone.orEmpty().filter(Char::isDigit) }.take(most)
}

/** The session ended (expired, password changed, account closed). Nothing on the phone is lost; the person signs in again. */
class SignInNeeded : Exception()

/** The office blocked this phone. */
class PhoneBlocked : Exception()

sealed interface SignIn {
    data object Done : SignIn
    data class Code(val token: String, val server: String, val organization: String, val email: String) : SignIn
}

data class PhoneState(
    val loaded: Boolean = false, val person: Person? = null, val contact: Contact? = null, val blocked: Boolean = false,
    val salespeople: List<Colleague> = emptyList(),
    val stones: List<Choice> = emptyList(),
    /** Empty as long as the office does not let this person choose customers. */
    val customers: List<Choice> = emptyList(),
)

/** Who works on this phone, its session with the server, and whether it may still measure (C4). */
class Phone(private val dao: FieldDao, private val api: Api, val clocks: Clocks, private val label: String) {
    private val _state = MutableStateFlow(PhoneState())
    val state: StateFlow<PhoneState> = _state
    private val refreshing = Mutex()
    private lateinit var deviceId: String
    private lateinit var deviceSecret: String

    suspend fun load() {
        deviceId = dao.setting(DEVICE) ?: UUID.randomUUID().toString().also { dao.put(Setting(DEVICE, it)) }
        deviceSecret = dao.setting(SECRET) ?: secret().also { dao.put(Setting(SECRET, it)) }
        _state.value = PhoneState(
            loaded = true,
            person = dao.setting(PERSON)?.let { json.decodeFromString(Person.serializer(), it) },
            contact = dao.setting(CONTACT)?.let { json.decodeFromString(Contact.serializer(), it) },
            blocked = dao.setting(BLOCKED) != null,
            salespeople = dao.setting(SALESPEOPLE)?.let { json.decodeFromString(it) } ?: emptyList(),
            stones = dao.setting(STONES)?.let { json.decodeFromString(it) } ?: emptyList(),
            customers = dao.setting(CUSTOMERS)?.let { json.decodeFromString(it) } ?: emptyList(),
        )
    }

    private fun secret() = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    // ---- may the operator work?

    fun left(): Contact.Left? = _state.value.contact?.left(clocks)

    /** Measuring needs an open phone: a person, not blocked, and not too long without the server. */
    fun mayMeasure(): Boolean = _state.value.let { it.person != null && !it.blocked } && left()?.locked == false

    /** Remembers the latest time seen, so that a clock set back after a restart is noticed. */
    suspend fun tick() {
        val c = _state.value.contact ?: return
        val now = c.now(clocks)
        if (!now.clockWrong && now.time > c.latest + 60_000) save(c.copy(latest = now.time))
    }

    suspend fun contacted(server: Long, days: Int) =
        save(Contact(server, clocks.wall(), clocks.running(), clocks.starts(), days))

    private suspend fun save(c: Contact) {
        dao.put(Setting(CONTACT, json.encodeToString(Contact.serializer(), c)))
        _state.value = _state.value.copy(contact = c)
    }

    suspend fun blocked() {
        dao.put(Setting(BLOCKED, "1"))
        _state.value = _state.value.copy(blocked = true)
    }

    suspend fun salespeople(all: List<Colleague>) {
        dao.put(Setting(SALESPEOPLE, json.encodeToString(all)))
        _state.value = _state.value.copy(salespeople = all)
    }

    /** The lists to choose from. [customers] null: this person may not have them (any more), so they leave the phone. */
    suspend fun lists(stones: List<Choice>, customers: List<Choice>?) {
        dao.put(Setting(STONES, json.encodeToString(stones)))
        if (customers == null) dao.drop(CUSTOMERS) else dao.put(Setting(CUSTOMERS, json.encodeToString(customers)))
        _state.value = _state.value.copy(stones = stones, customers = customers.orEmpty())
    }

    // ---- sign in

    private fun device() = mapOf(
        "X-Field-Device" to deviceId, "X-Field-Device-Secret" to deviceSecret, "X-Device-Label" to label,
        "X-App-Version" to BuildConfig.VERSION_NAME,
    )

    suspend fun signIn(server: String, organization: String, email: String, password: String): SignIn {
        val org = organization.trim()
        val mail = email.trim()
        val answer = api.call(server, "POST", "/auth/login", device(), buildJsonObject {
            put("organizationCode", org); put("email", mail); put("password", password)
        }) as JsonObject
        val code = answer.text("mfaToken")
        if (code != null && answer.text("accessToken") == null) return SignIn.Code(code, server, org, mail)
        accept(answer, server, org, mail)
        return SignIn.Done
    }

    suspend fun code(step: SignIn.Code, code: String) {
        val answer = api.call(step.server, "POST", "/auth/mfa-login", device(), buildJsonObject {
            put("mfaToken", step.token); put("code", code.trim())
        }) as JsonObject
        accept(answer, step.server, step.organization, step.email)
    }

    private suspend fun accept(answer: JsonObject, server: String, organization: String, email: String) {
        val user = answer.obj("user") ?: error("The server did not return the user")
        val id = user.text("id") ?: error("The server did not return the user")
        val known = _state.value.person
        // The server refuses this too: what is on the phone belongs to the person who measured it
        check(known == null || known.id == id) { "This phone belongs to ${known?.name}" }
        save(Person(
            server = server, organization = organization, email = email, id = id,
            name = listOfNotNull(user.text("firstName"), user.text("lastName")).joinToString(" ").ifBlank { email },
            access = answer.text("accessToken"), refresh = answer.text("refreshToken") ?: error("The server did not return a session"),
        ))
    }

    private suspend fun save(p: Person) {
        dao.put(Setting(PERSON, json.encodeToString(Person.serializer(), p)))
        _state.value = _state.value.copy(person = p)
    }

    // ---- calls

    /** A call as the signed-in person. The access token is renewed once when it ran out. */
    suspend fun ask(method: String, path: String, body: JsonObject? = null, file: ByteArray? = null): JsonElement {
        val p = _state.value.person?.takeIf { it.signedIn } ?: throw SignInNeeded()
        return try {
            api.call(p.server, method, path, bearer(p), body, file)
        } catch (e: ApiException) {
            if (e.blocked) throw PhoneBlocked()
            if (e.status != 401) throw e
            val fresh = refresh(p)
            try {
                api.call(fresh.server, method, path, bearer(fresh), body, file)
            } catch (again: ApiException) {
                throw if (again.blocked) PhoneBlocked() else if (again.status == 401) SignInNeeded() else again
            }
        }
    }

    private fun bearer(p: Person) = mapOf("Authorization" to "Bearer ${p.access}")

    private suspend fun refresh(used: Person): Person = refreshing.withLock {
        val now = _state.value.person ?: throw SignInNeeded()
        if (now.access != used.access) return@withLock now
        val answer = try {
            api.call(now.server, "POST", "/auth/refresh", emptyMap(), buildJsonObject { put("refreshToken", now.refresh) }) as JsonObject
        } catch (e: ApiException) {
            if (e.blocked) throw PhoneBlocked()
            if (e.status !in setOf(400, 401, 403)) throw e
            save(now.copy(access = null, refresh = null))
            throw SignInNeeded()
        }
        now.copy(access = answer.text("accessToken"), refresh = answer.text("refreshToken")).also { save(it) }
    }

    /** A call of the phone itself, which also works when its session is gone. */
    suspend fun self(method: String, path: String, body: JsonObject? = null, file: ByteArray? = null): JsonObject =
        api.call(_state.value.person!!.server, method, "/sales/field-devices/self$path", device(), body, file) as JsonObject

    /** A last word for after the phone was emptied, when nothing of this is on it any more. */
    fun farewell(path: String = "/wiped", body: JsonObject? = null): suspend () -> Unit {
        val server = _state.value.person!!.server
        val headers = device()
        return { api.call(server, "POST", "/sales/field-devices/self$path", headers, body) }
    }

    private companion object {
        const val DEVICE = "device"
        const val SECRET = "secret"
        const val PERSON = "person"
        const val CONTACT = "contact"
        const val BLOCKED = "blocked"
        const val SALESPEOPLE = "salespeople"
        const val STONES = "stones"
        const val CUSTOMERS = "customers"
    }
}
