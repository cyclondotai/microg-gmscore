/* SPDX-License-Identifier: Apache-2.0 */
package com.google.android.finsky

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.core.os.bundleOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import org.microg.gms.common.DeviceConfiguration
import org.microg.vending.billing.core.AuthData
import java.io.IOException
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal const val AURORA_STORE_PACKAGE = "com.aurora.store"
internal const val AURORA_AUTH_AUTHORITY = "com.aurora.store.playintegrity.auth"
internal const val AURORA_AUTH_METHOD = "get_anonymous_auth"
internal const val AURORA_AUTH_EXTRA_FORCE_REFRESH = "force_refresh"
internal const val AURORA_DEFAULT_DISPENSER_URL = "https://auroraoss.com/api/auth"

internal const val ANONYMOUS_TOKEN_TTL_MS = 45L * 60L * 1000L
internal const val DISPENSER_DEFAULT_RETRY_AFTER_MS = 60_000L
internal const val DISPENSER_MIN_RETRY_AFTER_MS = 1_000L
internal const val DISPENSER_MAX_RETRY_AFTER_MS = 5L * 60L * 1000L
private const val AURORA_PROVIDER_TIMEOUT_MS = 13_000L
private const val DISPENSER_CALL_TIMEOUT_MS = 12_000L
private const val CALLER_OVERALL_TIMEOUT_MS = 22_000L
private const val DISPENSER_USER_AGENT = "com.aurora.store-4.6.2-65"

internal data class AuroraAnonymousSession(
    val authData: AuthData,
    val fetchedAtMs: Long,
    val fromAuroraCache: Boolean,
)

internal sealed class AuroraProviderFetchResult {
    data class Session(val session: AuroraAnonymousSession) : AuroraProviderFetchResult()
    data class RateLimited(val retryAfterMs: Long) : AuroraProviderFetchResult()
    data object Unavailable : AuroraProviderFetchResult()
}

internal sealed class DispenserFetchResult {
    data class Success(val authData: AuthData) : DispenserFetchResult()
    data class RateLimited(val retryAfterMs: Long) : DispenserFetchResult()
    data object Failure : DispenserFetchResult()
}

internal fun anonymousIntegrityAccountName(email: String): String {
    val normalized = email.trim().lowercase(Locale.US)
    return if (normalized.isNotEmpty()) "$RESULT_AURORA_ANON:$normalized" else RESULT_AURORA_ANON
}

internal fun isAnonymousIntegrityAccount(accountName: String?): Boolean {
    if (accountName.isNullOrBlank()) return false
    return accountName == RESULT_AURORA_ANON || accountName.startsWith("$RESULT_AURORA_ANON:")
}

internal fun parseDispenserAuthJson(body: String): AuthData? {
    if (body.isBlank()) return null
    return try {
        val obj = JSONObject(body)
        // Aurora dispensers return either full AuthData ("authToken") or minimal Auth ("auth").
        val authToken = obj.optString("authToken", "").trim().ifEmpty {
            obj.optString("auth", "").trim()
        }
        if (authToken.isEmpty()) return null
        AuthData(
            email = obj.optString("email", "").trim(),
            authToken = authToken,
            gsfId = obj.optString("gsfId", "").trim(),
            deviceCheckInConsistencyToken = obj.optString("deviceCheckInConsistencyToken", "").trim(),
            deviceConfigToken = obj.optString("deviceConfigToken", "").trim(),
            experimentsConfigToken = obj.optString("experimentsConfigToken", "").trim(),
            dfeCookie = obj.optString("dfeCookie", "").trim(),
        )
    } catch (_: Exception) {
        null
    }
}

internal fun parseAuroraProviderBundle(bundle: Bundle?, nowMs: Long): AuroraProviderFetchResult {
    if (bundle == null) return AuroraProviderFetchResult.Unavailable
    if (bundle.getBoolean("rateLimited", false)) {
        val retryAfterMs = bundle.getLong("retryAfterMs", DISPENSER_DEFAULT_RETRY_AFTER_MS)
            .coerceIn(DISPENSER_MIN_RETRY_AFTER_MS, DISPENSER_MAX_RETRY_AFTER_MS)
        return AuroraProviderFetchResult.RateLimited(retryAfterMs)
    }
    val authToken = bundle.getString("authToken")?.trim().orEmpty()
    if (authToken.isEmpty()) return AuroraProviderFetchResult.Unavailable
    val fetchedAtMs = bundle.getLong("fetchedAtMs", 0L).takeIf { it in 1L..nowMs } ?: nowMs
    val authData = AuthData(
        email = bundle.getString("email")?.trim().orEmpty(),
        authToken = authToken,
        gsfId = bundle.getString("gsfId")?.trim().orEmpty(),
        deviceCheckInConsistencyToken = bundle.getString("deviceCheckInConsistencyToken")?.trim().orEmpty(),
        deviceConfigToken = bundle.getString("deviceConfigToken")?.trim().orEmpty(),
        experimentsConfigToken = bundle.getString("experimentsConfigToken")?.trim().orEmpty(),
        dfeCookie = bundle.getString("dfeCookie")?.trim().orEmpty(),
    )
    return AuroraProviderFetchResult.Session(
        AuroraAnonymousSession(
            authData = authData,
            fetchedAtMs = fetchedAtMs,
            fromAuroraCache = bundle.getBoolean("fromCache", false),
        )
    )
}

internal fun parseRetryAfterMs(headerValue: String?): Long {
    val seconds = headerValue?.trim()?.toLongOrNull()
    if (seconds == null || seconds <= 0L) return DISPENSER_DEFAULT_RETRY_AFTER_MS
    return (seconds * 1_000L).coerceIn(DISPENSER_MIN_RETRY_AFTER_MS, DISPENSER_MAX_RETRY_AFTER_MS)
}

internal fun anonymousLicenseCacheKey(email: String, packageName: String): String =
    "${anonymousIntegrityAccountName(email)}|$packageName"

internal class AuroraAnonymousAuthClient(
    private val clock: () -> Long = System::currentTimeMillis,
    private val fetchFromAuroraProvider: suspend (forceRefresh: Boolean) -> AuroraProviderFetchResult,
    private val fetchFromDispenser: suspend () -> DispenserFetchResult,
    private val tokenTtlMs: Long = ANONYMOUS_TOKEN_TTL_MS,
    private val callerTimeoutMs: Long = CALLER_OVERALL_TIMEOUT_MS,
    private val backgroundExecutor: Executor = DEFAULT_BACKGROUND_EXECUTOR,
) {
    private val mutex = Mutex()
    private var cachedSession: AuroraAnonymousSession? = null
    private var cacheGeneration: Long = 0L
    private var dispenserBlockedUntilMs: Long = 0L
    private var inFlight: Pair<Boolean, CompletableDeferred<AuroraAnonymousSession?>>? = null

    suspend fun currentAccountName(): String? = mutex.withLock {
        val nowMs = clock()
        cachedSession?.takeIf { isCacheEntryFresh(it.fetchedAtMs, nowMs, tokenTtlMs) }
            ?.let { anonymousIntegrityAccountName(it.authData.email) }
    }

    suspend fun getSession(forceRefresh: Boolean = false): AuroraAnonymousSession? {
        val deferred = mutex.withLock {
            val nowMs = clock()
            if (!forceRefresh) {
                cachedSession?.let { cached ->
                    if (isCacheEntryFresh(cached.fetchedAtMs, nowMs, tokenTtlMs)) {
                        return cached
                    }
                }
            }
            // Coalesce concurrent callers without holding the mutex across blocking IPC/network.
            inFlight?.let { (inFlightForce, existing) ->
                if (!existing.isCompleted && (inFlightForce || !forceRefresh)) {
                    return@withLock existing
                }
            }
            val generation = ++cacheGeneration
            val created = CompletableDeferred<AuroraAnonymousSession?>()
            inFlight = forceRefresh to created
            backgroundExecutor.execute {
                val result = try {
                    runBlocking(Dispatchers.IO) {
                        try {
                            fetchFreshSession(forceRefresh, generation)
                        } finally {
                            mutex.withLock {
                                if (inFlight?.second === created) {
                                    inFlight = null
                                }
                            }
                        }
                    }
                } catch (_: Throwable) {
                    null
                }
                created.complete(result)
            }
            created
        }
        return withTimeoutOrNull(callerTimeoutMs) { deferred.await() }
    }

    private suspend fun fetchFreshSession(forceRefresh: Boolean, generation: Long): AuroraAnonymousSession? {
        val fromAurora = try {
            fetchFromAuroraProvider(forceRefresh)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "Aurora anonymous auth bridge unavailable (${e.javaClass.simpleName})")
            AuroraProviderFetchResult.Unavailable
        }
        when (fromAurora) {
            is AuroraProviderFetchResult.Session -> {
                val nowMs = clock()
                val raw = fromAurora.session
                if (raw.authData.authToken.isNotBlank()) {
                    val normalized = raw.copy(
                        fetchedAtMs = raw.fetchedAtMs.takeIf { it in 1L..nowMs } ?: nowMs
                    )
                    mutex.withLock {
                        if (cacheGeneration == generation) {
                            cachedSession = normalized
                        }
                    }
                    return normalized
                }
            }
            is AuroraProviderFetchResult.RateLimited -> {
                val holdMs = fromAurora.retryAfterMs.coerceIn(DISPENSER_MIN_RETRY_AFTER_MS, DISPENSER_MAX_RETRY_AFTER_MS)
                mutex.withLock { dispenserBlockedUntilMs = maxOf(dispenserBlockedUntilMs, clock() + holdMs) }
                Log.w(TAG, "Aurora provider reported dispenser 429; suppressing direct dispenser for ${holdMs / 1000L}s")
                return null
            }
            AuroraProviderFetchResult.Unavailable -> Unit
        }

        val blocked = mutex.withLock { clock() < dispenserBlockedUntilMs }
        if (blocked) {
            Log.d(TAG, "Skipping direct anonymous dispenser during rate-limit backoff")
            return null
        }

        return when (val result = try {
            fetchFromDispenser()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Direct anonymous dispenser request failed (${e.javaClass.simpleName})")
            DispenserFetchResult.Failure
        }) {
            is DispenserFetchResult.Success -> {
                val session = AuroraAnonymousSession(
                    authData = result.authData,
                    fetchedAtMs = clock(),
                    fromAuroraCache = false,
                )
                mutex.withLock {
                    if (cacheGeneration == generation) {
                        cachedSession = session
                    }
                }
                session
            }
            is DispenserFetchResult.RateLimited -> {
                val holdMs = result.retryAfterMs.coerceIn(DISPENSER_MIN_RETRY_AFTER_MS, DISPENSER_MAX_RETRY_AFTER_MS)
                mutex.withLock { dispenserBlockedUntilMs = maxOf(dispenserBlockedUntilMs, clock() + holdMs) }
                Log.w(TAG, "Anonymous dispenser rate-limited (429); holding off for ${holdMs / 1000L}s")
                null
            }
            DispenserFetchResult.Failure -> null
        }
    }

    suspend fun invalidate(session: AuroraAnonymousSession) {
        invalidateToken(session.authData.authToken)
    }

    suspend fun invalidateToken(authToken: String) = mutex.withLock {
        if (authToken.isNotEmpty() && cachedSession?.authData?.authToken == authToken) {
            cachedSession = null
            cacheGeneration++
        }
    }

    companion object {
        private const val TAG = "AuroraAnonymousAuth"
        private val DEFAULT_BACKGROUND_EXECUTOR: Executor = Executors.newCachedThreadPool()
    }
}

internal object DefaultAuroraAnonymousAuth {
    private const val TAG = "AuroraAnonymousAuth"
    private val AURORA_AUTH_URI: Uri = Uri.parse("content://$AURORA_AUTH_AUTHORITY")
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val ipcExecutor = Executors.newCachedThreadPool()

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(DISPENSER_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
    }

    @Volatile
    private var client: AuroraAnonymousAuthClient? = null

    private fun clientFor(context: Context): AuroraAnonymousAuthClient {
        client?.let { return it }
        val appContext = context.applicationContext ?: context
        return synchronized(this) {
            client ?: AuroraAnonymousAuthClient(
                fetchFromAuroraProvider = { forceRefresh ->
                    fetchFromAuroraStoreProvider(appContext, forceRefresh)
                },
                fetchFromDispenser = {
                    fetchFromDirectDispenser(appContext, AURORA_DEFAULT_DISPENSER_URL)
                },
            ).also { client = it }
        }
    }

    suspend fun currentAccountName(context: Context): String? =
        clientFor(context).currentAccountName()

    suspend fun getSession(context: Context, forceRefresh: Boolean = false): AuroraAnonymousSession? =
        clientFor(context).getSession(forceRefresh)

    suspend fun invalidate(context: Context, session: AuroraAnonymousSession) {
        clientFor(context).invalidate(session)
    }

    suspend fun invalidateToken(context: Context, authToken: String) {
        clientFor(context).invalidateToken(authToken)
    }

    private suspend fun fetchFromAuroraStoreProvider(
        context: Context,
        forceRefresh: Boolean,
    ): AuroraProviderFetchResult {
        val providerInfo = withContext(Dispatchers.IO) {
            try {
                context.packageManager.resolveContentProvider(AURORA_AUTH_AUTHORITY, 0)
            } catch (_: Exception) {
                null
            }
        }
        if (providerInfo == null || providerInfo.packageName != AURORA_STORE_PACKAGE) {
            return AuroraProviderFetchResult.Unavailable
        }
        // Run blocking unstable Binder IPC on an isolated thread so withTimeoutOrNull genuinely bounds
        // the caller and an Aurora process restart/update never kills com.android.vending.
        val bundle = withTimeoutOrNull(AURORA_PROVIDER_TIMEOUT_MS) {
            suspendCancellableCoroutine<Bundle?> { cont ->
                val future = ipcExecutor.submit {
                    val result = try {
                        context.contentResolver.acquireUnstableContentProviderClient(AURORA_AUTH_URI)?.use { client ->
                            client.call(
                                AURORA_AUTH_METHOD,
                                null,
                                bundleOf(AURORA_AUTH_EXTRA_FORCE_REFRESH to forceRefresh),
                            )
                        }
                    } catch (e: SecurityException) {
                        Log.w(TAG, "Aurora provider rejected caller with SecurityException")
                        null
                    } catch (e: Exception) {
                        Log.d(TAG, "Aurora provider call failed (${e.javaClass.simpleName})")
                        null
                    }
                    if (cont.isActive) {
                        cont.resume(result)
                    }
                }
                cont.invokeOnCancellation { future.cancel(true) }
            }
        }
        return parseAuroraProviderBundle(bundle, System.currentTimeMillis())
    }

    internal fun buildDispenserDevicePropertiesJson(context: Context): String {
        val config = runCatching { DeviceConfiguration(context) }.getOrNull()
        val metrics = context.resources?.displayMetrics
        val platforms = config?.nativePlatforms?.takeIf { it.isNotEmpty() }?.joinToString(",")
            ?: Build.SUPPORTED_ABIS?.takeIf { it.isNotEmpty() }?.joinToString(",")
            ?: "arm64-v8a,armeabi-v7a,armeabi"
        val features = config?.availableFeatures?.takeIf { it.isNotEmpty() }?.joinToString(",")
            ?: "android.hardware.wifi,android.hardware.telephony"
        val locales = config?.locales?.takeIf { it.isNotEmpty() }?.joinToString(",")
            ?: Locale.getDefault().toString().ifBlank { "en_US" }
        val sharedLibs = config?.sharedLibraries?.takeIf { it.isNotEmpty() }?.joinToString(",")
            ?: "android.test.base"
        val glExtensions = config?.glExtensions?.takeIf { it.isNotEmpty() }?.joinToString(",")
            ?: "GL_OES_EGL_image"

        val obj = JSONObject()
        obj.put("UserReadableName", "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "Android" })
        obj.put("Build.HARDWARE", Build.HARDWARE.orEmpty().ifBlank { "akita" })
        obj.put("Build.RADIO", Build.getRadioVersion().orEmpty().ifBlank { "unknown" })
        obj.put("Build.BOOTLOADER", Build.BOOTLOADER.orEmpty().ifBlank { "unknown" })
        obj.put("Build.FINGERPRINT", Build.FINGERPRINT.orEmpty().ifBlank { "google/akita/akita:15/AP3A.241105.007/12470370:user/release-keys" })
        obj.put("Build.BRAND", Build.BRAND.orEmpty().ifBlank { "google" })
        obj.put("Build.DEVICE", Build.DEVICE.orEmpty().ifBlank { "akita" })
        obj.put("Build.VERSION.SDK_INT", Build.VERSION.SDK_INT.toString())
        obj.put("Build.MODEL", Build.MODEL.orEmpty().ifBlank { "Pixel 8a" })
        obj.put("Build.MANUFACTURER", Build.MANUFACTURER.orEmpty().ifBlank { "Google" })
        obj.put("Build.PRODUCT", Build.PRODUCT.orEmpty().ifBlank { "akita" })
        obj.put("Build.ID", Build.ID.orEmpty().ifBlank { "AP3A.241105.007" })
        obj.put("Build.VERSION.RELEASE", Build.VERSION.RELEASE.orEmpty().ifBlank { "15" })
        obj.put("TouchScreen", (config?.touchScreen ?: 3).toString())
        obj.put("Keyboard", (config?.keyboardType ?: 1).toString())
        obj.put("Navigation", (config?.navigation ?: 1).toString())
        obj.put("ScreenLayout", (config?.screenLayout ?: 2).toString())
        obj.put("HasHardKeyboard", (config?.hasHardKeyboard ?: false).toString())
        obj.put("HasFiveWayNavigation", (config?.hasFiveWayNavigation ?: false).toString())
        obj.put("GL.Version", (config?.glEsVersion ?: 196610).toString())
        obj.put("GSF.version", "244337037")
        obj.put("Vending.version", "84342230")
        obj.put("Vending.versionString", "43.4.22-31 [0] [PR] 691352116")
        obj.put("Screen.Density", (config?.densityDpi ?: metrics?.densityDpi ?: 420).toString())
        obj.put("Screen.Width", (config?.widthPixels ?: metrics?.widthPixels ?: 1080).toString())
        obj.put("Screen.Height", (config?.heightPixels ?: metrics?.heightPixels ?: 2400).toString())
        obj.put("Platforms", platforms)
        obj.put("Features", features)
        obj.put("Locales", locales)
        obj.put("SharedLibraries", sharedLibs)
        obj.put("GL.Extensions", glExtensions)
        obj.put("Client", "android-google")
        obj.put("Roaming", "mobile-notroaming")
        obj.put("TimeZone", TimeZone.getDefault().id.ifBlank { "America/Los_Angeles" })
        obj.put("CellOperator", "310260")
        obj.put("SimOperator", "310260")
        return obj.toString()
    }

    private suspend fun fetchFromDirectDispenser(
        context: Context,
        url: String,
    ): DispenserFetchResult {
        val payload = withContext(Dispatchers.IO) { buildDispenserDevicePropertiesJson(context) }
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", DISPENSER_USER_AGENT)
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val call = httpClient.newCall(request)
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val result = response.use { resp ->
                            when {
                                resp.code == 429 ->
                                    DispenserFetchResult.RateLimited(parseRetryAfterMs(resp.header("Retry-After")))
                                !resp.isSuccessful -> {
                                    Log.w(TAG, "Direct anonymous dispenser returned HTTP ${resp.code}")
                                    DispenserFetchResult.Failure
                                }
                                else -> {
                                    val body = resp.body?.string().orEmpty()
                                    val authData = parseDispenserAuthJson(body)
                                    if (authData != null) {
                                        DispenserFetchResult.Success(authData)
                                    } else {
                                        Log.w(TAG, "Direct anonymous dispenser returned unusable payload")
                                        DispenserFetchResult.Failure
                                    }
                                }
                            }
                        }
                        if (cont.isActive) cont.resume(result)
                    } catch (e: IOException) {
                        if (cont.isActive) cont.resumeWithException(e)
                    } catch (e: Throwable) {
                        if (cont.isActive) cont.resume(DispenserFetchResult.Failure)
                    }
                }
            })
        }
    }
}
