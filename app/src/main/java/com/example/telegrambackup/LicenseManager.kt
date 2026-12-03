package com.example.telegrambackup

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executors

/**
 * License data lives in its own SharedPreferences file ("backup_license").
 * Offline grace period is deliberately zero: a fresh successful server check
 * is required before any Telegram upload is permitted.
 */
object LicenseManager {

    private const val BASE_URL =
        "https://telegram-backup-license.ahamedsujon495.workers.dev"
    private const val PREFS = "backup_license"
    private const val CONNECT_TIMEOUT_MS = 15000
    private const val READ_TIMEOUT_MS = 15000

    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()

    @Volatile private var serverVerified = false
    @Volatile private var uploadAllowed = false
    @Volatile private var verifiedExpirySeconds = 0L
    @Volatile private var verifiedServerTimeSeconds = 0L
    @Volatile private var verifiedAtElapsedMs = 0L

    data class CheckResult(
        val active: Boolean,
        val message: String,
        val expiresAt: Long = 0L
    )

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun disableUpload() {
        serverVerified = false
        uploadAllowed = false
        verifiedExpirySeconds = 0L
        verifiedServerTimeSeconds = 0L
        verifiedAtElapsedMs = 0L
    }

    private fun notifyResult(
        callback: (Boolean, String) -> Unit,
        success: Boolean,
        message: String
    ) {
        mainHandler.post { callback(success, message) }
    }

    fun getDeviceId(context: Context): String {
        val p = prefs(context)
        synchronized(this) {
            var id = p.getString("device_id", null)
            if (id.isNullOrBlank()) {
                id = UUID.randomUUID().toString()
                p.edit().putString("device_id", id).commit()
            }
            return id
        }
    }

    private fun post(path: String, body: JSONObject): JSONObject {
        val connection = (URL("$BASE_URL$path").openConnection() as HttpURLConnection)
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.doOutput = true
            connection.doInput = true
            connection.useCaches = false
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setRequestProperty("Accept", "application/json")

            connection.outputStream.use {
                it.write(body.toString().toByteArray(Charsets.UTF_8))
            }

            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val responseText = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: "{}"
            val result = try {
                JSONObject(responseText)
            } catch (_: Exception) {
                throw IllegalStateException("License server returned an invalid response (HTTP $status)")
            }

            if (status !in 200..299) {
                throw IllegalStateException(result.optString("error").ifBlank { "License server HTTP $status" })
            }
            if (result.has("success") && !result.optBoolean("success", true)) {
                throw IllegalStateException(result.optString("error").ifBlank { "License request was rejected" })
            }
            return result
        } finally {
            connection.disconnect()
        }
    }

    private fun longValue(json: JSONObject, key: String, fallback: Long = 0L): Long {
        val value = json.opt(key) ?: return fallback
        val parsed = when (value) {
            is Number -> value.toLong()
            is String -> value.toLongOrNull() ?: fallback
            else -> fallback
        }
        // Accept either Unix seconds or milliseconds, normalize to seconds.
        return if (parsed > 100_000_000_000L) parsed / 1000L else parsed
    }

    private fun licenseObject(response: JSONObject): JSONObject =
        response.optJSONObject("license") ?: response

    private fun hasValidatedInternet(context: Context): Boolean {
        return try {
            val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = manager.activeNetwork ?: return false
            val caps = manager.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Performs a live server check. Call this only from a worker/background thread.
     * It intentionally does not accept cached license state while offline.
     */
    fun refreshLicenseBlocking(context: Context): CheckResult {
        val appContext = context.applicationContext
        disableUpload()

        if (!hasValidatedInternet(appContext)) {
            return CheckResult(false, "Internet connection required; offline grace period is disabled")
        }

        val p = prefs(appContext)
        val licenseId = p.getString("license_id", null)
            ?.takeIf { it.isNotBlank() }
            ?: return CheckResult(false, "App is not activated")

        return try {
            val request = JSONObject().apply {
                put("license_id", licenseId)
                put("device_id", getDeviceId(appContext))
            }
            val response = post("/license/check", request)
            val license = licenseObject(response)

            // The Worker returns an HMAC signature made with a server-only secret.
            // Do not embed that secret in this APK. The current unchanged Worker
            // contract is authenticated here through HTTPS and a live server check;
            // client-side signature verification would require an asymmetric Worker change.

            val status = license.optString("status", "")
            val canUpload = license.optBoolean("upload_allowed", false)
            val expiresAt = longValue(
                license,
                "expires_at",
                longValue(response, "expires_at", p.getLong("expires_at", 0L))
            )
            val serverTime = longValue(
                response,
                "server_time",
                longValue(license, "server_time", System.currentTimeMillis() / 1000L)
            )

            if (expiresAt > 0L) {
                p.edit().putLong("expires_at", expiresAt).apply()
            }
            p.edit()
                .putBoolean("last_server_check_active", status == "active" && canUpload)
                .putLong("last_server_check", serverTime)
                .apply()

            val active = status.equals("active", ignoreCase = true) &&
                canUpload &&
                expiresAt > serverTime

            if (!active) {
                val reason = when {
                    !status.equals("active", ignoreCase = true) -> "License is inactive, revoked or suspended"
                    expiresAt <= serverTime -> "License expired"
                    !canUpload -> "Server has disabled uploads"
                    else -> "License validation failed"
                }
                CheckResult(false, reason, expiresAt)
            } else {
                verifiedExpirySeconds = expiresAt
                verifiedServerTimeSeconds = serverTime
                verifiedAtElapsedMs = SystemClock.elapsedRealtime()
                serverVerified = true
                uploadAllowed = true
                CheckResult(true, "License active", expiresAt)
            }
        } catch (e: Exception) {
            disableUpload()
            p.edit().putBoolean("last_server_check_active", false).apply()
            CheckResult(false, e.message ?: "License check failed")
        }
    }

    fun activate(
        context: Context,
        code: String,
        callback: (Boolean, String) -> Unit
    ) {
        disableUpload()
        val cleanCode = code.trim()
        if (cleanCode.isBlank()) {
            notifyResult(callback, false, "Enter your activation code")
            return
        }

        executor.execute {
            try {
                val request = JSONObject().apply {
                    put("code", cleanCode)
                    put("device_id", getDeviceId(context))
                }
                val response = post("/redeem", request)
                val license = licenseObject(response)
                val licenseId = license.optString(
                    "license_id",
                    response.optString("license_id", "")
                )
                val expiresAt = longValue(
                    license,
                    "expires_at",
                    longValue(response, "expires_at", 0L)
                )

                if (licenseId.isBlank() || expiresAt <= 0L) {
                    throw IllegalStateException("Activation response is missing license details")
                }

                prefs(context).edit()
                    .putString("license_id", licenseId)
                    .putLong("expires_at", expiresAt)
                    .apply()

                val check = refreshLicenseBlocking(context)
                notifyResult(
                    callback,
                    check.active,
                    if (check.active) "Activation successful" else check.message
                )
            } catch (e: Exception) {
                disableUpload()
                notifyResult(callback, false, e.message ?: "Activation failed")
            }
        }
    }

    fun checkLicense(
        context: Context,
        callback: (Boolean, String) -> Unit
    ) {
        disableUpload()
        executor.execute {
            val result = refreshLicenseBlocking(context)
            notifyResult(callback, result.active, result.message)
        }
    }

    /**
     * Requests renewal from the existing Worker endpoint.
     * A request being accepted does not itself reactivate the license;
     * a subsequent /license/check must confirm upload_allowed=true.
     */
    fun requestRenewal(
        context: Context,
        callback: (Boolean, String) -> Unit
    ) {
        executor.execute {
            try {
                val licenseId = prefs(context).getString("license_id", null)
                    ?.takeIf { it.isNotBlank() }
                    ?: throw IllegalStateException("App is not activated")
                val body = JSONObject().apply {
                    put("license_id", licenseId)
                    put("device_id", getDeviceId(context))
                }
                val result = post("/renew/request", body)
                val message = result.optString(
                    "message",
                    "Renewal request submitted. Check the license again after approval."
                )
                notifyResult(callback, true, message)
            } catch (e: Exception) {
                notifyResult(callback, false, e.message ?: "Renewal request failed")
            }
        }
    }

    /**
     * Upload is allowed only in this process after a fresh server approval,
     * while the network remains validated and the server-confirmed expiry
     * has not passed. There is no offline grace period.
     */
    fun isUploadAllowed(context: Context): Boolean {
        if (!serverVerified || !uploadAllowed) return false
        if (!hasValidatedInternet(context.applicationContext)) {
            disableUpload()
            return false
        }

        val elapsedSeconds =
            (SystemClock.elapsedRealtime() - verifiedAtElapsedMs).coerceAtLeast(0L) / 1000L
        val estimatedServerNow = verifiedServerTimeSeconds + elapsedSeconds
        if (verifiedExpirySeconds <= estimatedServerNow) {
            disableUpload()
            return false
        }
        return true
    }

    fun isActivated(context: Context): Boolean =
        !prefs(context).getString("license_id", null).isNullOrBlank()

    fun getExpiryTime(context: Context): Long =
        prefs(context).getLong("expires_at", 0L)

    // Local holding copies are allowed regardless of license or connectivity.
    fun canStoreLocally(context: Context): Boolean = true
}
