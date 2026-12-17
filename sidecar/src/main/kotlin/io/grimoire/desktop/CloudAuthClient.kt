package io.grimoire.desktop

import io.grimoire.reading.sync.SyncBootstrap
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.math.BigInteger
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import java.util.concurrent.TimeUnit

internal const val CLOUD_API = "https://api.grimoireapp.org"
/** The account website: where Desktop signs in, signs out to and sends Manage account. */
internal const val CLOUD_WEB = "https://cloud.grimoireapp.org"
internal const val NATIVE_CLIENT = "4c2vs4u56v4rim00egbce68j5d"
private const val COGNITO = "https://cognito-idp.us-east-1.amazonaws.com/"
internal const val ISSUER = "${COGNITO}us-east-1_QQIsYi1qe"

internal class AuthFailure(val reason: String) : IOException("Cloud authentication failed")

/**
 * Stored only in the OS secret store. Never serialize this as window state.
 *
 * [cell] is where the account lives (`GET /v1/bootstrap`): kept with the session it belongs to, so that
 * signing out or in as someone else never leaves one account's addresses with another.
 */
internal class CloudCredentials(
    val sub: String,
    val email: String,
    val name: String?,
    val refreshToken: String,
    val idToken: String,
    val expires: Long,
    val cell: SyncBootstrap? = null,
) {
    fun withCell(cell: SyncBootstrap?) = CloudCredentials(sub, email, name, refreshToken, idToken, expires, cell)

    fun encode(): String = JSONObject().put("sub", sub).put("email", email).put("name", name)
        .put("refreshToken", refreshToken).put("idToken", idToken).put("expires", expires)
        .apply {
            if (cell != null) put("cell", JSONObject().put("homeRegion", cell.homeRegion).put("apiUrl", cell.apiUrl).put("wsUrl", cell.wsUrl))
        }
        .toString()

    companion object {
        fun decode(text: String) = with(JSONObject(text)) {
            CloudCredentials(required("sub"), required("email"), optString("name", null),
                required("refreshToken"), required("idToken"), getLong("expires"), optJSONObject("cell")?.let(::cell))
        }

        /** A cell that does not read, or names an address that is not safe, counts as none: it is asked for again. */
        private fun cell(saved: JSONObject): SyncBootstrap? = try {
            SyncBootstrap(saved.required("homeRegion"), saved.required("apiUrl"), saved.required("wsUrl"))
        } catch (_: Exception) {
            null
        }
    }
}

private fun JSONObject.required(key: String) = getString(key).also { require(it.isNotBlank()) }

/** Blocking calls for the IO dispatcher. Only fixed error codes may leave this boundary. */
internal class CloudAuthClient(
    private val api: String = CLOUD_API,
    private val cognito: String = COGNITO,
    private val jwks: String = "$ISSUER/.well-known/jwks.json",
    private val online: () -> Boolean = { true },
) {
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(15, TimeUnit.SECONDS).build()
    private val decoder = Base64.getUrlDecoder()
    private var keys = emptyMap<String, PublicKey>()
    private var loadedAt = 0L

    fun exchange(code: String, verifier: String, redirect: String): CloudCredentials = checked {
        val body = JSONObject().put("code", code).put("codeVerifier", verifier).put("redirectUri", redirect)
        val result = request(Request.Builder().url("$api/auth/exchange").header("Content-Type", "application/json")
            .post(body.toString().toByteArray().toRequestBody()))
        val sub = result.required("sub")
        val id = result.required("idToken")
        val name = if (result.isNull("name")) null else result.getString("name")
        CloudCredentials(sub, result.required("email"), name, result.required("refreshToken"), id, verify(id, sub))
    }

    fun refresh(old: CloudCredentials): CloudCredentials = checked {
        val body = JSONObject().put("AuthFlow", "REFRESH_TOKEN_AUTH")
            .put("AuthParameters", JSONObject().put("REFRESH_TOKEN", old.refreshToken))
        val id = cognito("InitiateAuth", body).getJSONObject("AuthenticationResult").required("IdToken")
        CloudCredentials(old.sub, old.email, old.name, old.refreshToken, id, verify(id, old.sub), old.cell)
    }

    fun revoke(token: String) = checked {
        cognito("RevokeToken", JSONObject().put("Token", token))
        Unit
    }

    private fun cognito(action: String, body: JSONObject) = request(Request.Builder().url(cognito)
        .header("Content-Type", "application/x-amz-json-1.1")
        .header("X-Amz-Target", "AWSCognitoIdentityProviderService.$action")
        .post(body.put("ClientId", NATIVE_CLIENT).toString().toByteArray().toRequestBody()), action)

    private fun request(builder: Request.Builder, action: String? = null): JSONObject {
        if (!online()) throw AuthFailure("offline")
        return http.newCall(builder.build()).execute().use { response ->
            val body = response.body ?: throw AuthFailure("unavailable")
            if (body.source().request(256 * 1024L + 1)) throw AuthFailure("unavailable")
            val text = body.string()
            if (response.code == 200) return@use if (action == "RevokeToken") JSONObject() else JSONObject(text)
            val error = runCatching { JSONObject(text) }.getOrNull()
            val type = (response.header("x-amzn-errortype") ?: error?.optString("__type", error.optString("code")))
                ?.substringAfterLast('#')?.substringBefore(':')
            throw AuthFailure(when {
                action == "InitiateAuth" && response.code == 400 && type == "NotAuthorizedException" -> "expired"
                response.code == 400 && error?.optString("error") == "invalid_grant" -> "invalid_grant"
                response.code == 400 -> "invalid_request"
                response.code == 403 -> "access_denied"
                response.code == 429 -> "rate_limited"
                else -> "unavailable"
            })
        }
    }

    private inline fun <T> checked(block: () -> T): T = try {
        block()
    } catch (failure: AuthFailure) {
        throw failure
    } catch (_: IOException) {
        throw AuthFailure("unavailable")
    } catch (_: Exception) {
        throw AuthFailure("invalid_response")
    }

    private fun verify(id: String, expected: String): Long {
        val parts = id.split('.', limit = 4)
        require(parts.size == 3)
        val header = JSONObject(decoder.decode(parts[0]).decodeToString())
        require(header.getString("alg") == "RS256")
        val signature = Signature.getInstance("SHA256withRSA")
        signature.initVerify(key(header.required("kid")))
        signature.update("${parts[0]}.${parts[1]}".toByteArray(Charsets.US_ASCII))
        require(signature.verify(decoder.decode(parts[2])))
        val claims = JSONObject(decoder.decode(parts[1]).decodeToString())
        require(claims.getString("iss") == ISSUER && claims.getString("aud") == NATIVE_CLIENT)
        require(claims.getString("token_use") == "id" && claims.required("sub") == expected)
        val expiry = claims.get("exp")
        require(expiry is Long || expiry is Int)
        return claims.getLong("exp").also { require(it > System.currentTimeMillis() / 1000 - 30) }
    }

    @Synchronized
    private fun key(kid: String): PublicKey {
        if (System.nanoTime() - loadedAt < TimeUnit.HOURS.toNanos(6)) keys[kid]?.let { return it }
        val jwkSet = request(Request.Builder().url(jwks)).getJSONArray("keys")
        val factory = KeyFactory.getInstance("RSA")
        keys = buildMap {
            for (i in 0 until jwkSet.length()) {
                val jwk = jwkSet.getJSONObject(i)
                if (jwk.optString("kty") != "RSA" || jwk.optString("use", "sig") != "sig" ||
                    jwk.optString("alg", "RS256") != "RS256") continue
                fun number(field: String) = BigInteger(1, decoder.decode(jwk.required(field)))
                put(jwk.required("kid"), factory.generatePublic(RSAPublicKeySpec(number("n"), number("e"))))
            }
        }
        loadedAt = System.nanoTime()
        return keys.getValue(kid)
    }
}
