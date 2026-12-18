package com.marquino.pos

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal const val OWNER = "owner"
internal const val CASHIER = "cashier"

internal data class Login(
    val id: String,
    val email: String,
    val role: String,
    val access: String,
    val refresh: String,
    val expiry: Long,
) {
    fun payload() = json(
        "id" to id, "email" to email, "role" to role, "access" to access,
        "refresh" to refresh, "expiry" to expiry, "project" to BuildConfig.SUPABASE_URL,
    )
}

internal class CloudFailure(val status: Int, message: String) : IllegalStateException(message)

internal data class SyncedEntry(val entry: LedgerEntry, val revision: Long)

internal class Cloud {
    suspend fun signIn(email: String, password: String): Login {
        val token = request("/auth/v1/token?grant_type=password", json("email" to email, "password" to password))
            as JSONObject
        val user = token.getJSONObject("user")
        val login = session(token, user.getString("id"), user.optString("email", email), "")
        val role = rpc("pos_role", json(), login.access) as? String
        check(role == OWNER || role == CASHIER) { "This account has no access to Marquino POS." }
        return login.copy(role = requireNotNull(role))
    }

    suspend fun refresh(login: Login): Login {
        val token = request("/auth/v1/token?grant_type=refresh_token", json("refresh_token" to login.refresh))
            as JSONObject
        return session(token, login.id, login.email, login.role)
    }

    suspend fun push(entry: LedgerEntry, access: String) {
        rpc("pos_push", json(
            "event_id" to entry.id, "event_kind" to entry.kind,
            "event_body" to entry.body, "event_time" to entry.time,
        ), access)
    }

    suspend fun pull(after: Long, access: String): List<SyncedEntry> =
        (rpc("pos_pull", json("after_revision" to after), access) as JSONArray).objects().map { row ->
            SyncedEntry(
                LedgerEntry(row.getString("id"), row.getString("kind"), row.getJSONObject("body"), row.getLong("time")),
                row.getLong("revision"),
            )
        }

    private fun session(token: JSONObject, id: String, email: String, role: String) = Login(
        id, email, role, token.getString("access_token"), token.getString("refresh_token"),
        System.currentTimeMillis() / 1000 + token.optLong("expires_in", 3600),
    )

    private suspend fun rpc(name: String, payload: JSONObject, access: String): Any =
        request("/rest/v1/rpc/$name", payload, access)

    private suspend fun request(path: String, payload: JSONObject, access: String? = null): Any =
        withContext(Dispatchers.IO) {
            val connection = URL(BuildConfig.SUPABASE_URL + path).openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "POST"
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 12_000
                connection.readTimeout = 18_000
                connection.doOutput = true
                connection.setRequestProperty("apikey", BuildConfig.SUPABASE_KEY)
                connection.setRequestProperty("Content-Type", "application/json")
                connection.setRequestProperty("Accept", "application/json")
                access?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
                connection.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
                val status = connection.responseCode
                val response = (if (status in 200..299) connection.inputStream else connection.errorStream)
                    ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (status !in 200..299) {
                    val code = runCatching { JSONObject(response).optString("code") }.getOrDefault("")
                    val message = when {
                        path.endsWith("grant_type=password") && status in 400..499 -> "Check your email and password."
                        path.endsWith("grant_type=refresh_token") && status in 400..499 -> "Sign in again to resume sync."
                        status == 401 -> "Sign in again to resume sync."
                        status == 403 -> "Your account does not have access to this action."
                        code == "P0001" || code == "22023" -> runCatching { JSONObject(response).getString("message") }
                            .getOrDefault("The server could not accept this change.")
                        else -> "Supabase request failed ($status). Check the project setup and retry."
                    }
                    throw CloudFailure(status, message)
                }
                if (response.isBlank()) JSONObject.NULL else JSONTokener(response).nextValue()
            } finally {
                connection.disconnect()
            }
        }
}

internal class LoginStorage(context: Context) {
    private val prefs = context.getSharedPreferences("pos-encrypted-login", Context.MODE_PRIVATE)
    private val alias = "marquino.pos.session.v1"

    fun read(): Login? = runCatching {
        val ciphertext = prefs.getString("session", null) ?: return null
        val parts = ciphertext.split(':', limit = 2)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, decode(parts[0])))
        val value = JSONObject(cipher.doFinal(decode(parts[1])).toString(Charsets.UTF_8))
        if (value.getString("project") != BuildConfig.SUPABASE_URL) return null
        Login(value.getString("id"), value.getString("email"), value.getString("role"),
            value.getString("access"), value.getString("refresh"), value.getLong("expiry"))
    }.getOrNull()

    fun write(login: Login) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val ciphertext = cipher.doFinal(login.payload().toString().toByteArray(Charsets.UTF_8))
        check(prefs.edit().putString("session", "${encode(cipher.iv)}:${encode(ciphertext)}").commit()) {
            "Could not save the sign-in on this device."
        }
    }

    fun clear() {
        check(prefs.edit().remove("session").commit()) { "Could not clear the sign-in on this device." }
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
        }.generateKey()
    }

    private fun decode(value: String): ByteArray = Base64.decode(value, Base64.NO_WRAP)
    private fun encode(value: ByteArray): String = Base64.encodeToString(value, Base64.NO_WRAP)
}
