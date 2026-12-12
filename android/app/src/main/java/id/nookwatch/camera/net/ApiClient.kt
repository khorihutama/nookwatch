package id.nookwatch.camera.net

import id.nookwatch.camera.core.DeviceView
import id.nookwatch.camera.core.IceConfig
import id.nookwatch.camera.core.Pairing
import id.nookwatch.camera.core.Payloads
import id.nookwatch.camera.core.Registration
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/** A REST failure: HTTP status plus the server's error code, or a network failure (status 0). */
class ApiException(val status: Int, val code: String?) : IOException("api error $status ${code ?: ""}".trim())

/**
 * Blocking REST client for the camera. Call it off the main thread.
 *
 * It sends only what docs/protocol.md asks for. ICE config is a plain GET:
 * BYO-TURN settings never reach this class.
 */
class ApiClient(
    private val origin: String,
    private val token: String?,
    private val http: OkHttpClient = defaultHttp(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    fun health(): Boolean = request(Request.Builder().url("$origin/healthz").get(), auth = false).contains("\"ok\"")

    fun registerCamera(roomName: String, deviceName: String, enrollToken: String?): Registration {
        val b = Request.Builder().url("$origin/api/v1/cameras").post(json(Payloads.registerBody(roomName, deviceName)))
        if (!enrollToken.isNullOrEmpty()) b.header("X-Nookwatch-Enroll", enrollToken)
        return Payloads.registration(request(b, auth = false))
    }

    fun openPairing(): Pairing =
        Payloads.pairing(request(Request.Builder().url("$origin/api/v1/pairings").post(json("{}"))), clock())

    fun devices(): List<DeviceView> = Payloads.devices(request(Request.Builder().url("$origin/api/v1/devices").get()))

    fun revokeAll(): Int =
        Payloads.revoked(request(Request.Builder().url("$origin/api/v1/devices/revoke-all").post(json("{}"))))

    fun iceConfig(): IceConfig = Payloads.iceConfig(request(Request.Builder().url("$origin/api/v1/ice-config").get()))

    private fun json(body: String) = body.toRequestBody(JSON)

    private fun request(b: Request.Builder, auth: Boolean = true): String {
        if (auth) {
            val t = token ?: throw ApiException(401, "unauthorized")
            b.header("Authorization", "Bearer $t")
        }
        b.header("Accept", "application/json").header("Cache-Control", "no-store")
        try {
            http.newCall(b.build()).execute().use { res ->
                val text = res.body.string()
                if (!res.isSuccessful) throw ApiException(res.code, Payloads.errorCode(text))
                return text
            }
        } catch (e: ApiException) {
            throw e
        } catch (e: IOException) {
            throw ApiException(0, "network")
        }
    }

    companion object {
        private val JSON = "application/json".toMediaType()

        fun defaultHttp(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .build()
    }
}

/** English diagnostic message for an API failure (used for logs and JVM tests). */
fun describe(e: Throwable): String = when {
    e !is ApiException -> "Something went wrong. Please try again."
    e.status == 0 -> "Unable to reach server. Check your network and server URL."
    e.code == "enroll_token_required" -> "Server requires a valid enrollment token."
    e.code == "session_revoked" -> "This camera token has been revoked. Register the camera again."
    e.code == "unauthorized" -> "Camera token is invalid. Register the camera again."
    e.code == "rate_limited" -> "Too many requests. Wait a moment and try again."
    e.code == "bad_name" -> "Room or device name was rejected by the server."
    e.code == "origin_not_allowed" -> "Server rejected this request origin."
    e.code == "ice_unavailable" -> "Server TURN provider did not respond."
    e.status >= 500 -> "Server error (${e.status})."
    else -> "Request rejected (${e.status}${e.code?.let { " $it" } ?: ""})."
}
