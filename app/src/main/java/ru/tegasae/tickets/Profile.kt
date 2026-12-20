package ru.tegasae.tickets

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.*
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

internal fun normalize(raw: String): String {
    val address = raw.trim().let { if ("://" in it) it else "https://$it" }
    require(address.none { it.isWhitespace() || it in "\\?#@" || it.isISOControl() })
    require(address.substringAfter("://").substringBefore('/').let { it.isNotEmpty() && !it.endsWith(':') })
    val url = address.toHttpUrl()
    require(url.username.isEmpty() && url.password.isEmpty())
    return url.toString().trimEnd('/') + "/"
}

internal fun certificate(bytes: ByteArray): X509Certificate {
    val cert = CertificateFactory.getInstance("X.509").generateCertificates(bytes.inputStream()).single() as X509Certificate
    cert.checkValidity()
    if (cert.basicConstraints < 0) cert.verify(cert.publicKey)
    return cert
}

internal fun expires(cert: X509Certificate): String {
    val end = cert.notAfter.toInstant()
    return (if (end < Instant.now().plusSeconds(30L * 86400)) "Внимание! Скоро истекает срок. " else "") +
        "Сертификат до " + end.atZone(java.time.ZoneId.systemDefault()).toLocalDate()
}

internal data class Profile(
    val id: String = UUID.randomUUID().toString(), val name: String, val address: String,
    val trust: String = "", val login: String = "", val secret: String = "",
    val auto: Boolean = false, val blocked: Boolean = false
) {
    val local get() = id in setOf("demo", "training")
    val http get() = address.startsWith("http://")
    val mayAuto get() = auto && !blocked && secret.isNotEmpty() && login.isNotEmpty()
    fun aad() = "$id|$address|$trust|$login".encodeToByteArray()
    fun api(warn: (String) -> Unit = {}): Api {
        require(!local && normalize(address) == address)
        val root = trust.takeIf { it.isNotEmpty() }?.let { certificate(Base64.getDecoder().decode(it)) }
        val builder = OkHttpClient.Builder().addNetworkInterceptor { chain ->
            val cert = chain.connection()?.handshake()?.peerCertificates?.firstOrNull() as? X509Certificate
            if (cert != null) {
                cert.checkValidity()
                root?.checkValidity()
                if (root != null && root.basicConstraints < 0 && cert != root) throw SSLPeerUnverifiedException("TLS")
                warn(expires(cert))
            }
            chain.proceed(chain.request())
        }
        if (root != null) {
            require(!http)
            val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setCertificateEntry("authority", root)
            }
            val tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(store)
            }.trustManagers.filterIsInstance<X509TrustManager>().single()
            val context = SSLContext.getInstance("TLS")
            context.init(null, arrayOf(tm), null)
            builder.sslSocketFactory(context.socketFactory, tm)
        }
        return Api(address.toHttpUrl(), builder)
    }

    fun json() = buildJsonObject {
        put("id", id); put("name", name); put("address", address); put("trust", trust)
        put("login", login); put("secret", secret); put("auto", auto); put("blocked", blocked)
    }
}

internal interface Keys {
    fun get(id: String, create: Boolean): SecretKey
    fun delete(id: String)
}

internal object DeviceKeys : Keys {
    private const val provider = "AndroidKeyStore"
    private fun store() = KeyStore.getInstance(provider).apply { load(null) }
    override fun delete(id: String) = store().deleteEntry("tickets.$id")
    override fun get(id: String, create: Boolean): SecretKey {
        val alias = "tickets.$id"
        val key = store().getKey(alias, null)
        if (key != null) return key as SecretKey
        check(create)
        return KeyGenerator.getInstance("AES", provider).apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes("GCM").setEncryptionPaddings("NoPadding").setKeySize(256).build())
        }.generateKey()
    }
}

// Remove this preset by switching offered off. Saved profiles are never filtered out.
internal object TestServer {
    const val offered = true
    const val name = "сервер для проверки работы"
    private val preset = Profile("default-server", name, "http://87.251.79.69:8080/")
    fun matches(p: Profile) = offered && p.address == preset.address
    fun fresh(profiles: List<Profile>) = if (profiles.any { it.id == preset.id })
        preset.copy(id = UUID.randomUUID().toString()) else preset

    fun upgrade(saved: List<Profile>, seen: Boolean): List<Profile> {
        if (!offered) return saved
        if (saved.any(::matches)) return saved.map {
            if (it.id == preset.id && matches(it) && it.name == "Основной сервер") it.copy(name = name) else it
        }
        // An edited address remains a separate personal profile. Never reuse its key.
        return if (!seen || saved.any { it.id == preset.id }) saved + fresh(saved) else saved
    }
}

internal class Profiles(context: Context, private val keys: Keys = DeviceKeys) {
    private val prefs = context.getSharedPreferences("profiles", Context.MODE_PRIVATE)
    private val defaults = listOfNotNull(TestServer.fresh(emptyList()).takeIf { TestServer.offered }, Profile("demo", "Учебный", "На этом телефоне"),
        Profile("training", "Учебный 2", "На этом телефоне"))
    var all = prefs.getString("list", null)?.let { data ->
        Json.parseToJsonElement(data).jsonArray.map {
            with(it.jsonObject) { Profile(string("id"), string("name"), string("address"), string("trust"),
                string("login"), string("secret"), flag("auto"), flag("blocked")) }
        }
    }?.let { saved ->
        TestServer.upgrade(saved, prefs.getBoolean("presetSeen", false))
            .let { upgraded ->
                if (prefs.getBoolean("removedPreset", false) && saved.none(TestServer::matches)) saved else upgraded
            }
    } ?: defaults
        private set
    val canRestore get() = TestServer.offered && all.none(TestServer::matches)
    fun restorePreset(): Profile {
        check(canRestore)
        return configure(TestServer.fresh(all))
    }
    var selected = all.firstOrNull { it.id == prefs.getString("id", "") } ?: all.first()
        private set

    // Need the Boolean result of commit to fail closed on storage failure.
    @android.annotation.SuppressLint("UseKtx")
    private fun persist(list: List<Profile>, pick: Profile): Profile {
        check(prefs.edit().putBoolean("presetSeen", true)
            .putBoolean("removedPreset", list.none(TestServer::matches)).putString("id", pick.id).putString("list", JsonArray(list.map { it.json() }).toString()).commit())
        all = list
        selected = pick
        return pick
    }
    private fun save(p: Profile) = persist(if (all.any { it.id == p.id })
        all.map { if (it.id == p.id) p else it } else all + p, p)

    fun choose(id: String) = persist(all, all.single { it.id == id })
    fun configure(p: Profile): Profile {
        require(!p.local && p.name.isNotBlank() && normalize(p.address) == p.address)
        val old = all.find { it.id == p.id }
        if (old != null && old.address == p.address && old.trust == p.trust) return save(old.copy(name = p.name))
        return save(Profile(p.id, p.name, p.address, p.trust)).also { drop(old) }
    }
    fun delete(p: Profile): Profile {
        require(!p.local)
        val current = all.single { it.id == p.id }
        val rest = all.filterNot { it.id == p.id }
        return persist(rest, if (p.id == selected.id) rest.first() else selected).also { drop(current) }
    }
    private fun drop(p: Profile?) {
        if (p != null && p.secret.isNotEmpty()) runCatching { keys.delete(p.id) }
    }
    fun forget(): Profile {
        val old = selected
        return save(Profile(old.id, old.name, old.address, old.trust)).also { drop(old) }
    }
    fun block() {
        val p = selected
        try { save(p.copy(blocked = true)) } catch (e: Exception) {
            drop(p)
            throw e
        }
    }

    fun remember(login: String, password: String, keepLogin: Boolean, keepPassword: Boolean, auto: Boolean): Profile {
        val p = forget().copy(login = if (keepLogin || keepPassword) login else "")
        if (!keepPassword) return save(p)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keys.get(p.id, true))
        cipher.updateAAD(p.aad())
        val encoded = Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(password.encodeToByteArray()))
        return save(p.copy(secret = encoded, auto = auto))
    }
    fun password(p: Profile): String {
        require(selected == p && p.secret.isNotEmpty())
        return try {
            val bytes = Base64.getDecoder().decode(p.secret)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, keys.get(p.id, false), GCMParameterSpec(128, bytes, 0, 12))
            cipher.updateAAD(p.aad())
            cipher.doFinal(bytes, 12, bytes.size - 12).decodeToString()
        } catch (_: Exception) {
            forget()
            throw LostKey()
        }
    }
}
internal class LostKey : Exception()
