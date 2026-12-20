package ru.tegasae.tickets

import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink

internal class HttpFailure(val status: Int) : IOException()
internal class SignInAgain : Exception()
internal class Forbidden : Exception()
internal class RightsUnavailable : Exception()

internal class Tokens(val access: String, val refresh: String, val employee: Long)

private fun JsonElement.tokens(): Tokens = decoded {
    val data = jsonObject
    val access = data.string("access_token")
    val refresh = data.string("refresh_token")
    checkData(data.string("token_type").equals("bearer", ignoreCase = true))
    checkData(data.number("expires_in") > 0 && refresh.isNotBlank())
    data.string("scope")
    val parts = access.split('.')
    checkData(parts.size == 3 && parts.all { it.isNotBlank() })
    // Only a view selector. Every permission and request is checked by the server.
    val claims = Json.parseToJsonElement(Base64.getUrlDecoder().decode(parts[1]).decodeToString()).jsonObject
    val sub = claims.string("sub")
    checkData(claims.string("subject_type") == "admin" && sub.matches(Regex("[1-9][0-9]*")))
    Tokens(access, refresh, sub.toLong())
}

private class SingleUse(private val body: RequestBody) : RequestBody() {
    override fun isOneShot() = true
    override fun contentType() = body.contentType()
    override fun contentLength() = body.contentLength()
    override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
}

internal class Api(private val base: HttpUrl, builder: OkHttpClient.Builder) {
    private val client = builder.retryOnConnectionFailure(false)
        .followRedirects(false).followSslRedirects(false)
        .callTimeout(12, TimeUnit.SECONDS).build()

    init { require(base.encodedPath.endsWith('/')) }

    private fun exchange(path: String, body: RequestBody? = null, auth: Tokens? = null,
                         method: String = "POST", key: String? = null, expected: Int = 200): JsonElement {
        val url = requireNotNull(base.resolve(path.removePrefix("/")))
        require(url.scheme == base.scheme && url.host == base.host && url.port == base.port &&
            url.encodedPath.startsWith(base.encodedPath))
        val request = Request.Builder().url(url)
        if (body != null) request.method(method, SingleUse(body))
        if (key != null) request.header("Idempotency-Key", key)
        if (auth != null) request.header("Authorization", "Bearer " + auth.access)
        return client.newCall(request.build()).execute().use { response ->
            if (response.code != expected) throw HttpFailure(response.code)
            val raw = response.body?.string() ?: throw InvalidData()
            decoded { Json.parseToJsonElement(raw) }
        }
    }

    private fun tokenBody(pair: Tokens) = buildJsonObject {
        put("refresh_token", pair.refresh)
    }.toString().toRequestBody("application/json".toMediaType())

    fun login(login: String, password: String): Session {
        val form = FormBody.Builder().add("username", login).add("password", password).build()
        return Session(this, exchange("/auth/admin/login", form).tokens())
    }

    fun refresh(pair: Tokens) = exchange("/auth/admin/refresh", tokenBody(pair)).tokens()
    fun logout(pair: Tokens) {
        decoded { exchange("/auth/admin/logout", tokenBody(pair)).jsonObject.string("message") }
    }

    fun check() { decoded { checkData(exchange("/health").jsonObject.string("status") == "ok") } }
    fun write(path: String, pair: Tokens, payload: JsonObject, key: String?) =
        exchange(path, payload.toString().toRequestBody("application/json".toMediaType()), pair,
            if (key == null) "PATCH" else "POST", key, if (path == "/admin/tickets/") 201 else 200)

    fun read(path: String, pair: Tokens) = exchange(path, auth = pair)
}

private const val PERMISSIONS = "/admin/admins/permissions"
internal const val VIEW = "ticket.view"
internal const val CLIENT = "client.view"
internal const val USER = "user.view"

internal class Session(private val api: Api, initial: Tokens) {
    private var current: Tokens? = initial
    val employee = initial.employee
    @Volatile private var retired = false
    @Volatile private var rights = emptySet<String>()

    // Retire synchronously even if a refresh is blocked on the wire.
    fun retire() { retired = true }
    fun logout() {
        retire()
        val last = synchronized(this) { current.also { current = null } }
        if (last != null) api.logout(last)
    }

    val task = ThreadLocal<kotlinx.coroutines.Job>()
    val stamp = ThreadLocal<Long>()
    @Volatile var epoch = 0L
    val grants get() = if (retired) emptySet() else rights

    private fun checkActive() {
        if (task.get()?.isActive == false) throw Obsolete()
        if (stamp.get()?.let { it != epoch } == true) throw Obsolete()
        if (retired) throw SignInAgain()
    }

    fun allowed(permission: String) = !retired && permission in rights

    @Synchronized private fun requireRight(right: String) {
        checkActive()
        if (!allowed(right) || !allowed(VIEW)) throw Forbidden()
    }

    private fun permissions(pair: Tokens): Set<String> = decoded {
        api.read(PERMISSIONS, pair).jsonObject.getValue("permissions").jsonArray.map {
            checkData(it.jsonPrimitive.isString)
            it.jsonPrimitive.content
        }.toSet()
    }

    // One serialized rotation per token pair. A late 401 reuses the newer pair.
    @Synchronized private fun rotate(old: Tokens): Tokens {
        checkActive()
        val pair = current ?: throw SignInAgain()
        if (old !== pair) return pair
        try {
            val replacement = api.refresh(pair)
            current = replacement
            if (replacement.employee != employee) throw SignInAgain()
        } catch (_: Exception) {
            retire()
            throw SignInAgain()
        }
        updateRights(false)
        return current ?: throw SignInAgain()
    }

    @Synchronized fun updateRights(allowRefresh: Boolean = true) {
        checkActive()
        val pair = current ?: throw SignInAgain()
        rights = emptySet()
        try {
            val answer = permissions(pair)
            checkActive()
            rights = answer
        } catch (e: HttpFailure) {
            when {
                e.status == 401 && allowRefresh -> rotate(pair)
                e.status == 401 -> throw SignInAgain()
                e.status == 403 -> throw Forbidden()
                else -> throw RightsUnavailable()
            }
        } catch (_: InvalidData) {
            throw RightsUnavailable()
        } catch (_: IOException) {
            throw RightsUnavailable()
        }
        requireRight(VIEW)
    }

    fun write(path: String, payload: JsonObject, key: String?): JsonObject {
        val pair = synchronized(this) { requireRight(VIEW); current ?: throw SignInAgain() }
        return try {
            api.write(path, pair, payload, key).jsonObject
        } catch (e: HttpFailure) {
            when (e.status) {
                401 -> throw SignInAgain()
                403 -> throw Forbidden()
                in 400..499 -> if (e.status == 408) throw Uncertain() else throw e
                else -> throw Uncertain()
            }
        } catch (_: Exception) { throw Uncertain() }
    }

    fun read(path: String, right: String = VIEW): JsonElement {
        val original = synchronized(this) { current ?: throw SignInAgain() }
        requireRight(right)
        val result = try {
            api.read(path, original)
        } catch (e: HttpFailure) {
            when (e.status) {
                403 -> { updateRights(false); throw Forbidden() }
                401 -> {
                    val next = rotate(original)
                    requireRight(right)
                    try {
                        api.read(path, next)
                    } catch (again: HttpFailure) {
                        when (again.status) {
                            401 -> throw SignInAgain()
                            403 -> { updateRights(false); throw Forbidden() }
                            else -> throw again
                        }
                    }
                }
                else -> throw e
            }
        }
        requireRight(right)
        return result
    }

    data class Queue(val rows: List<Ticket>, val incomplete: Boolean)

    fun mine(): Queue = decoded {
        val rows = read("/admin/tickets/by-executor/$employee", VIEW).jsonArray.map {
            if (it.jsonObject.number("current_executor_id") != employee) null else it.jsonObject.parseTicket()
        }
        val own = rows.filterNotNull()
        checkData(own.distinctBy { it.id }.size == own.size)
        checkData(rows.isEmpty() || own.isNotEmpty())
        Queue(own.sortedWith(queueOrder), own.size != rows.size)
    }

    fun ticket(id: Long) = decoded { read("/admin/tickets/$id").jsonObject.parseTicket(id) }
    fun detail(id: Long) = ticket(id).takeIf { it.owner == employee }

    fun organization(client: Long): Organization = decoded {
        val row = read("/admin/clients/$client", CLIENT).jsonObject
        checkData(row.number("client_id") == client)
        Organization(row.string("name"), row.string("address"))
    }

    fun contact(ticket: Ticket): Contact = decoded {
        val row = read("/admin/users/${ticket.contact}", USER).jsonObject
        checkData(row.number("employee_id") == ticket.contact && row.number("client_id") == ticket.client)
        Contact((row.string("first_name") + " " + row.string("last_name")).trim(), row.string("phone"))
    }
}
