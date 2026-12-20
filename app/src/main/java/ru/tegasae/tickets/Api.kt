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
internal class Forbidden(val verificationDenied: Boolean = false, val resourceDenied: Boolean = false) : Exception()
internal class AccessChanged : Exception()
internal class RightsUnavailable(val reason: String = "Не удалось подтвердить доступ. Проверьте связь и повторите проверку.") : Exception()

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

    // Separate pool policy: only read-only calls can recover from a stale pooled socket.
    private val reads by lazy { client.newBuilder().retryOnConnectionFailure(true).build() }

    private fun exchange(path: String, body: RequestBody? = null, auth: Tokens? = null,
                         method: String = "POST", key: String? = null, expected: Int = 200, owner: Session? = null): JsonElement {
        val url = requireNotNull(base.resolve(path.removePrefix("/")))
        require(url.scheme == base.scheme && url.host == base.host && url.port == base.port &&
            url.encodedPath.startsWith(base.encodedPath))
        val request = Request.Builder().url(url)
        if (body != null) request.method(method, SingleUse(body))
        if (key != null) request.header("Idempotency-Key", key)
        if (auth != null) request.header("Authorization", "Bearer " + auth.access)
        val call = (if (body == null) reads else client).newCall(request.build())
        val start = System.nanoTime()
        var status: Int? = null
        var failure: Exception? = null
        owner?.register(call)
        try {
            return call.execute().use { response ->
                status = response.code
                if (response.code != expected) throw HttpFailure(response.code)
                val raw = response.body?.string() ?: throw InvalidData()
                decoded { Json.parseToJsonElement(raw) }
            }
        } catch (e: Exception) {
            failure = e
            throw e
        } finally {
            owner?.finished(call)
            ActionTrace.current.get()?.add(if (body == null) "GET" else method, path,
                System.nanoTime() - start, status, failure)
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

    fun read(path: String, pair: Tokens, owner: Session) = exchange(path, auth = pair, owner = owner)
}

private const val PERMISSIONS = "/admin/admins/permissions"
internal const val VIEW = "ticket.view"
internal const val CLIENT = "client.view"
internal const val USER = "user.view"

internal class Session(private val api: Api, initial: Tokens) {
    @Volatile private var current: Tokens? = initial
    val employee = initial.employee
    @Volatile private var retired = false
    @Volatile private var rights = emptySet<String>()

    private val calls = java.util.concurrent.ConcurrentHashMap<Call, Long>()
    fun register(call: Call) {
        val generation = stamp.get() ?: return
        calls[call] = generation
        if (generation != epoch || retired) call.cancel()
    }
    fun finished(call: Call) { calls.remove(call) }
    private fun cancelBefore(value: Long) {
        calls.forEach { (call, generation) -> if (generation < value) call.cancel() }
    }
    var rechecking: ((Long, Boolean, Exception?) -> Unit)? = null
    private class Flight(val generation: Long) {
        val done = java.util.concurrent.CompletableFuture<Unit>()
        fun await() {
            try { done.get() } catch (e: java.util.concurrent.ExecutionException) { throw e.cause ?: e }
        }
    }
    @Volatile private var flight: Flight? = null
    @Volatile private var verified = false
    private var lastFailure: Exception? = null
    @Volatile var revision = 0L
        private set

    // A rotation belongs to the token pair. Retiring a page can cancel reads, never this POST.
    fun retire() {
        retired = true
        cancelBefore(Long.MAX_VALUE)
    }
    fun logout() {
        retire()
        runCatching { flight?.await() }
        val last = synchronized(this) { current.also { current = null } }
        if (last != null) api.logout(last)
    }

    val stamp = ThreadLocal<Long>()
    @Volatile var epoch = 0L
        set(value) {
            field = value
            cancelBefore(value)
        }
    val grants get() = if (retired) emptySet() else rights
    val checking get() = flight != null && !verified

    private fun checkActive() {
        if (stamp.get()?.let { it != epoch } == true) throw Obsolete()
        if (retired) throw SignInAgain()
    }

    fun allowed(permission: String) = !retired && verified && permission in rights

    // Never wait on a socket or a Future while holding this monitor.
    fun awaitAccess(right: String = VIEW) {
        while (true) {
            val pending = synchronized(this) {
                checkActive()
                flight ?: run {
                    if (!verified) throw lastFailure ?: RightsUnavailable()
                    if (right !in rights || VIEW !in rights) throw Forbidden()
                    return
                }
            }
            ActionTrace.current.get()?.note(ActionTrace.Check.WAIT)
            pending.await()
        }
    }

    // Atomic check and publication. On Main a concurrent recheck defers, never blocks.
    @Synchronized fun publish(generation: Long, version: Long, block: () -> Unit): Boolean {
        if (epoch != generation || retired) throw Obsolete()
        if (flight != null) return false
        if (!verified) throw lastFailure ?: RightsUnavailable()
        if (version != revision) throw AccessChanged()
        if (VIEW !in rights) throw Forbidden()
        block()
        return true
    }

    private fun permissions(pair: Tokens): Set<String> {
        val trace = ActionTrace.current.get()
        return try {
            val parsed = decoded {
                api.read(PERMISSIONS, pair, this).jsonObject.getValue("permissions").jsonArray.map {
                    checkData(it.jsonPrimitive.isString)
                    it.jsonPrimitive.content
                }.toSet()
            }
            trace?.note(if (VIEW in parsed) ActionTrace.Check.OK else ActionTrace.Check.DENIED)
            parsed
        } catch (e: InvalidData) {
            trace?.note(ActionTrace.Check.FORMAT)
            throw e
        }
    }

    private fun renew(pair: Tokens): Tokens {
        checkActive()
        val replacement = try { api.refresh(pair) } catch (_: Exception) {
            retire()
            throw SignInAgain()
        }
        ActionTrace.current.get()?.note(ActionTrace.Check.ROTATED)
        current = replacement
        if (replacement.employee != employee) { retire(); throw SignInAgain() }
        checkActive()
        return replacement
    }

    // The monitor protects publication only. Do not hold it across network I/O or waits.
    fun updateRights(allowRefresh: Boolean = true, expired: Tokens? = null) {
        while (true) {
            checkActive()
            val mine = Flight(epoch)
            val running = synchronized(this) {
                checkActive()
                if (expired != null && expired !== current && verified) return
                flight ?: mine.also { verified = false; flight = it }
            }
            if (running !== mine) {
                ActionTrace.current.get()?.note(ActionTrace.Check.WAIT)
                try { running.await() } catch (e: Exception) {
                    checkActive()
                    if (running.generation != epoch || e is Obsolete) continue
                    throw e
                }
                checkActive()
                if (running.generation != epoch || expired != null && expired === current) continue
                return
            }
            val trace = ActionTrace.current.get()
            trace?.note(when {
                expired != null -> ActionTrace.Check.UNAUTHORIZED
                !allowRefresh -> ActionTrace.Check.FORBIDDEN
                else -> ActionTrace.Check.PRIMARY
            })
            rechecking?.invoke(mine.generation, true, null)
            try {
                val pair = current ?: throw SignInAgain()
                val answer = try {
                    if (expired === pair) permissions(renew(pair)) else permissions(pair)
                } catch (e: HttpFailure) {
                    if (e.status == 401 && allowRefresh && expired == null) {
                        trace?.note(ActionTrace.Check.UNAUTHORIZED)
                        permissions(renew(pair))
                    }
                    else throw e
                }
                synchronized(this) {
                    checkActive()
                    if (rights != answer) revision++
                    rights = answer
                    if (VIEW !in answer) throw Forbidden()
                    lastFailure = null
                    verified = true
                    flight = null
                }
                rechecking?.invoke(mine.generation, false, null)
                mine.done.complete(Unit)
                return
            } catch (e: Exception) {
                val reason = when (e) {
                    is HttpFailure -> when (e.status) {
                        401 -> SignInAgain()
                        403 -> Forbidden(verificationDenied = true).also {
                            trace?.note(ActionTrace.Check.ACCESS_DENIED)
                        }
                        else -> RightsUnavailable("Сервер прав вернул HTTP ${e.status}.")
                    }
                    is InvalidData -> RightsUnavailable("Неверный формат ответа о правах.")
                    is java.io.InterruptedIOException -> RightsUnavailable("Истекло время проверки прав.")
                    is IOException -> RightsUnavailable("Связь прервалась при проверке прав.")
                    else -> e
                }
                synchronized(this) {
                    if (reason is Forbidden) { rights = emptySet(); revision++ }
                    lastFailure = reason
                    verified = false
                    flight = null
                }
                rechecking?.invoke(mine.generation, false, reason)
                mine.done.completeExceptionally(reason)
                throw reason
            }
        }
    }

    fun write(path: String, payload: JsonObject, key: String?, expectedRevision: Long): JsonObject {
        awaitAccess(VIEW)
        val pair = synchronized(this) {
            checkActive()
            if (!verified || revision != expectedRevision) throw Changed()
            current ?: throw SignInAgain()
        }
        ActionTrace.current.get()?.stage = ActionTrace.Stage.WRITE
        return try {
            api.write(path, pair, payload, key).jsonObject
        } catch (e: HttpFailure) {
            when (e.status) {
                401 -> throw SignInAgain()
                403 -> throw Rejected()
                in 400..499 -> if (e.status == 408) throw Uncertain() else throw e
                else -> throw Uncertain()
            }
        } catch (_: Exception) { throw Uncertain() }
    }

    fun read(path: String, right: String = VIEW): JsonElement {
        var rotated = false
        while (true) {
            awaitAccess(right)
            val pair = current ?: throw SignInAgain()
            val result = try {
                api.read(path, pair, this)
            } catch (e: HttpFailure) {
                checkActive()
                when (e.status) {
                    403 -> { updateRights(false); throw Forbidden(resourceDenied = true) }
                    401 -> {
                        if (rotated) throw SignInAgain()
                        rotated = true
                        updateRights(false, pair)
                        continue
                    }
                    else -> throw e
                }
            }
            awaitAccess(right)
            return result
        }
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
