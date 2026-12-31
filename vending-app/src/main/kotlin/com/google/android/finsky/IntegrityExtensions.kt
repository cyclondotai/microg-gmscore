/**
 * SPDX-FileCopyrightText: 2024 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.finsky

import android.accounts.Account
import android.accounts.AccountManager
import android.accounts.AccountManagerCallback
import android.accounts.AccountManagerFuture
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.ConnectivityManager
import android.os.Bundle
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.text.TextUtils
import android.util.Base64
import android.util.Log
import androidx.core.content.edit
import com.android.vending.AUTH_TOKEN_SCOPE
import com.android.vending.VendingPreferences
import com.android.vending.buildRequestHeaders
import com.android.vending.licensing.LICENSED
import com.android.vending.licensing.makeLicenseV2Request
import com.android.vending.makeTimestamp
import com.google.android.finsky.expressintegrityservice.DeviceIntegrity
import com.google.android.finsky.expressintegrityservice.ExpressIntegritySession
import com.google.android.finsky.expressintegrityservice.IntermediateIntegrityResponseData
import com.google.android.finsky.expressintegrityservice.PackageInformation
import com.google.android.finsky.model.IntegrityErrorCode
import com.google.android.finsky.model.StandardIntegrityException
import com.google.android.gms.droidguard.DroidGuard
import com.google.android.gms.droidguard.internal.DroidGuardResultsRequest
import com.google.android.gms.tasks.await
import com.google.crypto.tink.Aead
import com.google.crypto.tink.BinaryKeysetReader
import com.google.crypto.tink.BinaryKeysetWriter
import com.google.crypto.tink.CleartextKeysetHandle
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.aead.AesGcmKeyManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okio.ByteString
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.encode
import okio.ByteString.Companion.toByteString
import org.microg.gms.common.Constants
import org.microg.gms.profile.Build
import org.microg.gms.profile.ProfileManager
import org.microg.gms.utils.getFirstSignatureDigest
import org.microg.gms.vending.PlayIntegrityData
import org.microg.vending.billing.DEFAULT_ACCOUNT_TYPE
import org.microg.vending.billing.GServices
import org.microg.vending.billing.acquireFreeAppLicense
import org.microg.vending.billing.acquireFreeAppLicenseWithAuthData
import io.ktor.client.plugins.ClientRequestException
import org.microg.vending.billing.core.HttpClient
import org.microg.vending.proto.Timestamp
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.security.ProviderException
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

const val INTEGRITY_PREFIX_ERROR = "ERROR :"
const val INTEGRITY_FLOW_NAME = "pia_attest_e1"
const val EXPRESS_INTEGRITY_FLOW_NAME = "pia_express"

const val KEY_PACKAGE_NAME = "package.name"
const val KEY_NONCE = "nonce"
const val KEY_CLOUD_PROJECT = "cloud.prj"
const val KEY_REQUEST_MODE = "webview.request.mode"
const val KEY_OPT_PACKAGE = "opted.out.pkg"
const val KEY_DROID_GUARD_SESSION_TOKEN_V1 = "droid_guard_session_token_v1"
const val KEY_REQUEST_VERDICT_OPT_OUT = "request.verdict.opt.out"
const val KEY_REQUEST_TOKEN_SID = "request.token.sid"
const val KEY_WARM_UP_SID = "warm.up.sid"
const val KEY_ERROR = "error"
const val KEY_TOKEN = "token"

const val PARAMS_PKG_KEY = "pkg_key"
const val PARAMS_VC_KEY = "vc_key"
const val PARAMS_NONCE_SHA256_KEY = "nonce_sha256_key"
const val PARAMS_TM_S_KEY = "tm_s_key"
const val PARAMS_BINDING_KEY = "binding_key"
const val PARAMS_GCP_N_KEY = "gcp_n_key"
const val PARAMS_PIA_EXPRESS_DEVICE_KEY = "piaExpressDeviceKey"

const val RESULT_UN_AUTH = "<UNAUTH>"

private const val KEY_VERSION_MAJOR = "playcore.integrity.version.major"
private const val KEY_VERSION_MINOR = "playcore.integrity.version.minor"
private const val KEY_VERSION_PATCH = "playcore.integrity.version.patch"

private const val DEVICE_INTEGRITY_SOFT_EXPIRATION_CHECK_PERIOD = 600L // 10 minutes
private const val TEMPORARY_DEVICE_KEY_VALIDITY = 64800L // 18 hours
private const val DEVICE_INTEGRITY_SOFT_EXPIRATION = 100800L // 28 hours
private const val DEVICE_INTEGRITY_HARD_EXPIRATION = 432000L // 5 day
const val INTERMEDIATE_INTEGRITY_HARD_EXPIRATION = 86400L // 1 day
private const val TAG = "IntegrityExtensions"

fun callerAppToIntegrityData(context: Context, callingPackage: String): PlayIntegrityData {
    val pkgSignSha256ByteArray = context.packageManager.getFirstSignatureDigest(callingPackage, "SHA-256")
    if (pkgSignSha256ByteArray == null) {
        throw StandardIntegrityException(IntegrityErrorCode.APP_NOT_INSTALLED, "$callingPackage signature is null")
    }
    val pkgSignSha256 = Base64.encodeToString(pkgSignSha256ByteArray, Base64.NO_WRAP)
    Log.d(TAG, "callerToVisitData $callingPackage pkgSignSha256: $pkgSignSha256")
    val playIntegrityAppList = VendingPreferences.getPlayIntegrityAppList(context)
    val loadDataSet = PlayIntegrityData.loadDataSet(playIntegrityAppList)
    if (loadDataSet.isEmpty() || loadDataSet.none { it.packageName == callingPackage && it.pkgSignSha256 == pkgSignSha256 }) {
        return PlayIntegrityData(true, callingPackage, pkgSignSha256, System.currentTimeMillis())
    }
    return loadDataSet.first { it.packageName == callingPackage && it.pkgSignSha256 == pkgSignSha256 }
}

fun PlayIntegrityData.updateAppIntegrityContent(context: Context, time: Long, result: String, status: Boolean = false) {
    // `allowed` is only used when inserting a new entry; existing entries preserve their stored `allowed` flag.
    val updated = PlayIntegrityData(
        allowed = allowed,
        packageName = packageName,
        pkgSignSha256 = pkgSignSha256,
        lastTime = time,
        lastResult = result.replace('|', '/'),
        lastStatus = status,
    )
    try {
        VendingPreferences.recordPlayIntegrityAppVisit(context, updated.toString())
    } catch (_: IllegalArgumentException) {
        // Fallback when a newer Vending APK talks to an older GmsCore SettingsProvider that rejects
        // PLAY_INTEGRITY_APP_VISIT as an unknown key.
        val playIntegrityAppList = VendingPreferences.getPlayIntegrityAppList(context)
        val loadDataSet = PlayIntegrityData.loadDataSet(playIntegrityAppList)
        val dataSetString = PlayIntegrityData.updateDataSetString(
            loadDataSet,
            updated,
            preserveExistingAllowed = true,
        )
        VendingPreferences.setPlayIntegrityAppList(context, dataSetString)
    }
}

fun IntegrityRequestWrapper.getExpirationTime() = runCatching {
    val creationTimeStamp = deviceIntegrityWrapper?.creationTime ?: Timestamp(0, 0)
    val creationTime = (creationTimeStamp.seconds ?: 0) * 1000 + (creationTimeStamp.nanos ?: 0) / 1_000_000
    val currentTimeStamp = makeTimestamp(System.currentTimeMillis())
    val currentTime = (currentTimeStamp.seconds ?: 0) * 1000 + (currentTimeStamp.nanos ?: 0) / 1_000_000
    return@runCatching currentTime - creationTime
}.getOrDefault(0)

private fun Context.getProtoFile(): File {
    val directory = File(filesDir, "finsky/shared")
    if (!directory.exists()) {
        directory.mkdirs()
    }
    val file = File(directory, "express_integrity_valuestore.pb")
    if (!file.exists()) {
        file.createNewFile()
    }
    return file
}

fun Context.isNetworkConnected(): Boolean {
    return try {
        val connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        connectivityManager.activeNetworkInfo?.isConnected == true
    } catch (_: RuntimeException) {
        false
    }
}

private val expressFileMutex = Mutex()

private fun getExpressFilePB(context: Context): ExpressFilePB {
    return runCatching { FileInputStream(context.getProtoFile()).use { input -> ExpressFilePB.ADAPTER.decode(input) } }
        .onFailure { Log.w(TAG, "Failed to read express cache ", it) }
        .getOrDefault(ExpressFilePB())
}

fun PackageManager.getPackageInfoCompat(packageName: String, flags: Int = 0): PackageInfo {
    return runCatching {
        if (Build.VERSION.SDK_INT >= 33) {
            getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            getPackageInfo(packageName, flags)
        }
    }.getOrDefault(getPackageInfo(packageName, flags))
}

val SIGNING_FLAGS = if (Build.VERSION.SDK_INT >= 28) {
    PackageManager.GET_SIGNING_CERTIFICATES
} else {
    @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
}

val PackageInfo.signaturesCompat: Array<Signature>
    get() {
        return if (Build.VERSION.SDK_INT >= 28) {
            val signingInfo = signingInfo ?: return emptyArray()
            if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.signingCertificateHistory
            }
        } else {
            @Suppress("DEPRECATION") signatures ?: emptyArray()
        }
    }

fun ByteArray.encodeBase64(noPadding: Boolean, noWrap: Boolean = true, urlSafe: Boolean = true): String {
    var flags = 0
    if (noPadding) flags = flags or Base64.NO_PADDING
    if (noWrap) flags = flags or Base64.NO_WRAP
    if (urlSafe) flags = flags or Base64.URL_SAFE
    return Base64.encodeToString(this, flags)
}

fun ByteArray.md5(): ByteArray? {
    return try {
        val md5 = MessageDigest.getInstance("MD5")
        md5.digest(this)
    } catch (e: NoSuchAlgorithmException) {
        null
    }
}

fun ByteArray.sha256(): ByteArray {
    return MessageDigest.getInstance("SHA-256").digest(this)
}

fun Bundle.getPlayCoreVersion() = PlayCoreVersion(
    major = getInt(KEY_VERSION_MAJOR, 0), minor = getInt(KEY_VERSION_MINOR, 0), patch = getInt(KEY_VERSION_PATCH, 0)
)

fun List<AdviceType>?.ensureContainsLockBootloader(): List<AdviceType> {
    if (isNullOrEmpty()) return listOf(AdviceType.LOCK_BOOTLOADER)
    return if (contains(AdviceType.LOCK_BOOTLOADER)) this else listOf(AdviceType.LOCK_BOOTLOADER) + this
}

fun readAes128GcmBuilderFromClientKey(clientKey: ClientKey?): Aead? {
    if (clientKey == null) {
        return null
    }
    return try {
        val keySetHandle = CleartextKeysetHandle.read(BinaryKeysetReader.withBytes(clientKey.keySetHandle?.toByteArray()))
        keySetHandle.getPrimitive(Aead::class.java)
    } catch (e: Exception) {
        null
    }
}

suspend fun getIntegrityRequestWrapper(
    context: Context,
    expressIntegritySession: ExpressIntegritySession,
    preferredAccountNames: List<String>,
    boundAccountName: String? = null,
) = withContext(Dispatchers.IO) {
    fun getUpdatedWebViewRequestMode(webViewRequestMode: Int): Int {
        return when (webViewRequestMode) {
            in 0..2 -> webViewRequestMode + 1
            else -> 1
        }
    }
    val expressFilePB = expressFileMutex.withLock { getExpressFilePB(context) }
    val matchingSession = expressFilePB.integrityRequestWrapper.filter { item ->
        TextUtils.equals(item.packageName, expressIntegritySession.packageName) && item.cloudProjectNumber == expressIntegritySession.cloudProjectNumber && getUpdatedWebViewRequestMode(
            expressIntegritySession.webViewRequestMode
        ) == getUpdatedWebViewRequestMode(
            item.webViewRequestMode ?: 0
        )
    }
    selectIntegrityRequestWrapper(
        candidates = matchingSession,
        preferredAccountNames = preferredAccountNames,
        accountNameOf = { it.accountName },
        isExpired = { it.getExpirationTime() > INTERMEDIATE_INTEGRITY_HARD_EXPIRATION * 1000 },
        boundAccountName = boundAccountName,
    )
}

fun fetchCertificateChain(context: Context, attestationChallenge: ByteArray?): List<ByteString> {
    if (android.os.Build.VERSION.SDK_INT >= 24) {
        val devicePropertiesAttestationIncluded = context.packageManager.hasSystemFeature("android.software.device_id_attestation")
        val keyGenParameterSpecBuilder =
            KeyGenParameterSpec.Builder("integrity.api.key.alias", KeyProperties.PURPOSE_SIGN).apply {
                this.setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                this.setDigests(KeyProperties.DIGEST_SHA512)
                if (devicePropertiesAttestationIncluded) {
                    this.setAttestationChallenge(attestationChallenge)
                }
                if (android.os.Build.VERSION.SDK_INT >= 31) {
                    this.setDevicePropertiesAttestationIncluded(devicePropertiesAttestationIncluded)
                }
            }
        val generator = KeyPairGenerator.getInstance("EC", "AndroidKeyStore")
        var generateKeyPair = false
        var keyPair: KeyPair? = null
        val exceptionClassesCaught = HashSet<Class<Exception>>()
        while (!generateKeyPair) {
            try {
                generator.initialize(keyGenParameterSpecBuilder.build())
                keyPair = generator.generateKeyPair()
                generateKeyPair = true
            } catch (e: Exception) {
                // Catch each exception class at most once.
                // If we've caught the exception before, tried to correct it, and still catch the
                // same exception, then we can't fix it and the exception should be thrown further
                if (exceptionClassesCaught.contains(e.javaClass)) {
                    break
                }
                exceptionClassesCaught.add(e.javaClass)
                if (e is ProviderException) {
                    keyGenParameterSpecBuilder.setAttestationChallenge(null)
                }
            }
        }
        if (keyPair == null) {
            Log.w(TAG, "Failed to create the key pair.")
            return emptyList()
        }
        val keyStore: KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val certificateChainList = keyStore.getCertificateChain("integrity.api.key.alias")?.let { chain ->
            chain.map { it.encoded.toByteString() }
        }
        if (certificateChainList.isNullOrEmpty()) {
            Log.w(TAG, "Failed to get the certificate chain.")
            return emptyList()
        }
        return certificateChainList
    } else {
        return emptyList()
    }
}

suspend fun updateLocalExpressFilePB(context: Context, intermediateIntegrityResponseData: IntermediateIntegrityResponseData) = withContext(Dispatchers.IO) {
    val intermediateIntegrity = intermediateIntegrityResponseData.intermediateIntegrity
    val integrityResponseWrapper = IntegrityRequestWrapper.Builder().apply {
        accountName = intermediateIntegrity.accountName
        packageName = intermediateIntegrity.packageName
        cloudProjectNumber = intermediateIntegrity.cloudProjectNumber
        callerKey = intermediateIntegrity.callerKey
        webViewRequestMode = intermediateIntegrity.webViewRequestMode.takeIf { it in 0..2 } ?: 0
        deviceIntegrityWrapper = DeviceIntegrityWrapper.Builder().apply {
            creationTime = intermediateIntegrity.callerKey.generated
            serverGenerated = intermediateIntegrity.serverGenerated
            deviceIntegrityToken = intermediateIntegrity.intermediateToken
            errorCode = intermediateIntegrity.testErrorCode
        }.build()
        intermediateIntegrity.integrityAdvice?.let { advice = it }
    }.build()

    expressFileMutex.withLock {
        val expressFilePB = getExpressFilePB(context)
        val requestList = expressFilePB.integrityRequestWrapper.toMutableList()

        for ((index, item) in requestList.withIndex()) {
            if (TextUtils.equals(item.packageName, intermediateIntegrity.packageName) && item.cloudProjectNumber == intermediateIntegrity.cloudProjectNumber && TextUtils.equals(
                    item.accountName, intermediateIntegrity.accountName
                )
            ) {
                if (integrityResponseWrapper.webViewRequestMode == item.webViewRequestMode) {
                    requestList[index] = integrityResponseWrapper
                    val newExpressFilePB = expressFilePB.newBuilder().integrityRequestWrapper(requestList).build()
                    FileOutputStream(context.getProtoFile()).use { output -> ExpressFilePB.ADAPTER.encode(output, newExpressFilePB) }
                    return@withLock
                }
            }
        }
        requestList.add(integrityResponseWrapper)
        // Keep at most 4 anonymous wrappers per (package, project, mode) so overlapping warm-ups
        // across rotated dispenser accounts stay isolated without unbounded protobuf growth.
        if (isAnonymousIntegrityAccount(intermediateIntegrity.accountName)) {
            val matchingAnonIndices = requestList.indices.filter { idx ->
                val item = requestList[idx]
                TextUtils.equals(item.packageName, intermediateIntegrity.packageName) &&
                    item.cloudProjectNumber == intermediateIntegrity.cloudProjectNumber &&
                    item.webViewRequestMode == integrityResponseWrapper.webViewRequestMode &&
                    isAnonymousIntegrityAccount(item.accountName)
            }
            val excess = matchingAnonIndices.size - MAX_ANONYMOUS_WRAPPERS_PER_SCOPE
            if (excess > 0) {
                for (removeIdx in matchingAnonIndices.take(excess).asReversed()) {
                    requestList.removeAt(removeIdx)
                }
            }
        }
        val newExpressFilePB = expressFilePB.newBuilder().integrityRequestWrapper(requestList).build()
        FileOutputStream(context.getProtoFile()).use { output -> ExpressFilePB.ADAPTER.encode(output, newExpressFilePB) }
    }
}

suspend fun updateExpressSessionTime(context: Context, expressIntegritySession: ExpressIntegritySession, refreshWarmUpMethodTime: Boolean, refreshRequestMethodTime: Boolean) =
    withContext(Dispatchers.IO) {
        val packageName = if (expressIntegritySession.webViewRequestMode != 0) {
            "WebView_" + expressIntegritySession.packageName
        } else {
            expressIntegritySession.packageName
        }

        expressFileMutex.withLock {
            val expressFilePB = getExpressFilePB(context)

            val clientKey = expressFilePB.integrityTokenTimeMap ?: IntegrityTokenTimeMap()
            val timeMutableMap = clientKey.newBuilder().timeMap.toMutableMap()

            if (refreshWarmUpMethodTime) {
                timeMutableMap[packageName] = IntegrityTokenTime.Builder().warmUpTokenTime(
                    TokenTime.Builder().type(1).timestamp(makeTimestamp(System.currentTimeMillis())).build()
                ).build()
            }

            if (refreshRequestMethodTime) {
                timeMutableMap[packageName] = IntegrityTokenTime.Builder().requestTokenTime(
                    TokenTime.Builder().type(1).timestamp(makeTimestamp(System.currentTimeMillis())).build()
                ).build()
            }

            val newExpressFilePB = expressFilePB.newBuilder().integrityTokenTimeMap(IntegrityTokenTimeMap.Builder().timeMap(timeMutableMap).build()).build()
            FileOutputStream(context.getProtoFile()).use { output -> ExpressFilePB.ADAPTER.encode(output, newExpressFilePB) }
        }
    }

suspend fun updateExpressClientKey(context: Context) = withContext(Dispatchers.IO) {
    expressFileMutex.withLock {
        val expressFilePB = getExpressFilePB(context)
        val oldClientKey = expressFilePB.clientKey ?: ClientKey()
        val generated = makeTimestamp(System.currentTimeMillis())

        val oldGeneratedSec = oldClientKey.generated?.seconds ?: 0
        val newGeneratedSec = generated.seconds ?: 0

        val useOld = oldClientKey.keySetHandle?.size != 0 && oldGeneratedSec >= newGeneratedSec - TEMPORARY_DEVICE_KEY_VALIDITY

        val clientKey = if (useOld) {
            Log.d(TAG, "Using existing clientKey, not expired. oldGeneratedSec=$oldGeneratedSec newGeneratedSec=$newGeneratedSec")
            oldClientKey
        } else {
            Log.d(TAG, "Generating new clientKey. oldKeyValid=${oldClientKey.keySetHandle?.size != 0} expired=${oldGeneratedSec < newGeneratedSec - TEMPORARY_DEVICE_KEY_VALIDITY}")
            val keySetHandle = KeysetHandle.generateNew(AesGcmKeyManager.aes128GcmTemplate())
            val keyBytes = ByteArrayOutputStream().use { output ->
                CleartextKeysetHandle.write(keySetHandle, BinaryKeysetWriter.withOutputStream(output))
                output.toByteArray()
            }
            Log.d(TAG, "New clientKey generated at timestamp: ${generated.seconds}")
            ClientKey.Builder()
                .generated(generated)
                .keySetHandle(ByteBuffer.wrap(keyBytes).toByteString())
                .build()
        }

        val newExpressFilePB = expressFilePB.newBuilder().clientKey(clientKey).build()
        FileOutputStream(context.getProtoFile()).use { output -> ExpressFilePB.ADAPTER.encode(output, newExpressFilePB) }
        clientKey
    }
}

internal fun deviceIntegrityIdentityMarker(identity: String, tokenDigestHex: String): String =
    "$identity|$tokenDigestHex"

internal fun shouldRegenerateDeviceIntegrityForIdentity(
    lastMintedIdentity: String?,
    currentIdentity: String,
    currentTokenDigestHex: String? = null,
): Boolean {
    if (currentIdentity.isBlank()) return false
    val expected = if (!currentTokenDigestHex.isNullOrEmpty()) {
        deviceIntegrityIdentityMarker(currentIdentity, currentTokenDigestHex)
    } else {
        currentIdentity
    }
    return lastMintedIdentity != expected
}

suspend fun updateExpressAuthTokenWrapper(
    context: Context,
    expressIntegritySession: ExpressIntegritySession,
    authToken: String,
    clientKey: ClientKey,
    authIdentity: String = "",
) = withContext(Dispatchers.IO) {
    val prefs = context.getSharedPreferences(PLAY_INTEGRITY_LICENSE_CACHE_PREFS, Context.MODE_PRIVATE)
    val (current, lastMintedIdentity) = expressFileMutex.withLock {
        getExpressFilePB(context) to prefs.getString(PLAY_INTEGRITY_DEVICE_TOKEN_IDENTITY_KEY, null)
    }

    val currentTokenBytes = current.tokenWrapper?.deviceIntegrityWrapper?.deviceIntegrityToken
    val currentTokenDigest = currentTokenBytes?.takeIf { it.size > 0 }?.toByteArray()?.sha256()?.encodeBase64(noPadding = true, noWrap = true, urlSafe = true)
    val createTimeSeconds = current.tokenWrapper?.deviceIntegrityWrapper?.creationTime?.seconds ?: 0
    val lastManualSoftRefreshTime = current.tokenWrapper?.lastManualSoftRefreshTime?.seconds ?: 0
    val identityChanged = shouldRegenerateDeviceIntegrityForIdentity(lastMintedIdentity, authIdentity, currentTokenDigest)
    val needsRefresh = identityChanged || shouldRefreshDeviceIntegrity(
        nowSeconds = System.currentTimeMillis() / 1000,
        createdSeconds = createTimeSeconds,
        lastRefreshSeconds = lastManualSoftRefreshTime,
        hardExpirationSeconds = DEVICE_INTEGRITY_HARD_EXPIRATION,
        softExpirationSeconds = DEVICE_INTEGRITY_SOFT_EXPIRATION,
        checkPeriodSeconds = DEVICE_INTEGRITY_SOFT_EXPIRATION_CHECK_PERIOD,
        hasToken = (currentTokenBytes?.size ?: 0) > 0,
    )
    if (!needsRefresh) {
        return@withContext current
    }
    val refreshedTokenWrapper = regenerateToken(context, authToken, expressIntegritySession.packageName, clientKey)

    expressFileMutex.withLock {
        val expressFilePB = getExpressFilePB(context).newBuilder().tokenWrapper(refreshedTokenWrapper).build()
        // Write protobuf first, then bind SharedPreferences marker to both identity and token digest so
        // a partial write/process death between the two files cannot pair one account's token with another.
        FileOutputStream(context.getProtoFile()).use { output -> ExpressFilePB.ADAPTER.encode(output, expressFilePB) }
        val newTokenBytes = refreshedTokenWrapper.deviceIntegrityWrapper?.deviceIntegrityToken
        if (newTokenBytes != null && newTokenBytes.size > 0 && authIdentity.isNotBlank()) {
            val digest = newTokenBytes.toByteArray().sha256().encodeBase64(noPadding = true, noWrap = true, urlSafe = true)
            prefs.edit {
                putString(PLAY_INTEGRITY_DEVICE_TOKEN_IDENTITY_KEY, deviceIntegrityIdentityMarker(authIdentity, digest))
            }
        }
        expressFilePB
    }
}

private suspend fun regenerateToken(
    context: Context, authToken: String, packageName: String, clientKey: ClientKey
): AuthTokenWrapper {
    Log.d(TAG, "Regenerating device integrity token")
    try {
        val prefs = context.getSharedPreferences("droid_guard_token_session_id", Context.MODE_PRIVATE)
        val droidGuardTokenSession = try {
            val droidGuardSessionTokenResponse = requestDroidGuardSessionToken(context, authToken)
            if (droidGuardSessionTokenResponse.tokenWrapper == null) {
                throw RuntimeException("regenerateToken droidGuardSessionTokenResponse.tokenWrapper is Empty!")
            }
            val droidGuardTokenType = droidGuardSessionTokenResponse.tokenWrapper.tokenContent?.tokenType?.firstOrNull { it.type?.toInt() == 5 }
                ?: throw RuntimeException("regenerateToken droidGuardTokenType is null!")
            val sessionId = droidGuardTokenType.tokenSessionWrapper?.wrapper?.sessionContent?.session?.id
            if (sessionId.isNullOrEmpty()) {
                throw RuntimeException("regenerateToken sessionId is null")
            }
            sessionId.also { prefs.edit { putString(packageName, it) } }
        } catch (e: Exception) {
            val detail = if (e is ClientRequestException) "HTTP ${e.response.status.value}" else e.javaClass.simpleName
            Log.d(TAG, "regenerateToken: session token error ($detail)")
            prefs.getString(packageName, null)
        }

        if (droidGuardTokenSession.isNullOrEmpty()) {
            throw RuntimeException("regenerateToken droidGuardTokenSession is null")
        }

        val data = mutableMapOf(KEY_DROID_GUARD_SESSION_TOKEN_V1 to droidGuardTokenSession)
        val droidGuardData = withContext(Dispatchers.IO) {
            val droidGuardResultsRequest = DroidGuardResultsRequest().apply {
                bundle.putByteArray(PARAMS_PIA_EXPRESS_DEVICE_KEY, clientKey.keySetHandle?.toByteArray())
            }
            Log.d(TAG, "Running DroidGuard (flow: $EXPRESS_INTEGRITY_FLOW_NAME)")
            DroidGuard.getClient(context).getResults(EXPRESS_INTEGRITY_FLOW_NAME, data, droidGuardResultsRequest).await().encode()
        }

        val deviceIntegrityTokenResponse = requestDeviceIntegrityToken(context, authToken, droidGuardTokenSession, droidGuardData)

        val deviceIntegrityTokenType = deviceIntegrityTokenResponse.tokenWrapper?.tokenContent?.tokenType?.firstOrNull { it.type?.toInt() == 5 }
            ?: throw RuntimeException("regenerateToken deviceIntegrityTokenType is null!")

        val deviceIntegrityToken = deviceIntegrityTokenType.tokenSessionWrapper?.wrapper?.sessionContent?.tokenContent?.tokenWrapper?.token

        return AuthTokenWrapper.Builder().apply {
            this.clientKey = clientKey
            this.deviceIntegrityWrapper = DeviceIntegrityWrapper.Builder().apply {
                this.deviceIntegrityToken = deviceIntegrityToken ?: ByteString.EMPTY
                this.creationTime = makeTimestamp(System.currentTimeMillis())
            }.build()
            this.lastManualSoftRefreshTime = makeTimestamp(System.currentTimeMillis())
        }.build()
    } catch (e: Exception) {
        val detail = if (e is ClientRequestException) "HTTP ${e.response.status.value}" else e.javaClass.simpleName
        Log.d(TAG, "regenerateToken: error ($detail)")
        return AuthTokenWrapper()
    }
}

private suspend fun requestDroidGuardSessionToken(context: Context, authToken: String): TokenResponse {
    val tokenWrapper = TokenRequestWrapper.Builder().apply {
        request = mutableListOf(TokenRequest.Builder().apply {
            droidGuardBody = DroidGuardBody.Builder().apply {
                tokenBody = DroidGuardSessionTokenContent()
            }.build()
        }.build())
    }.build()
    return requestExpressSyncData(context, authToken, tokenWrapper)
}

private suspend fun requestDeviceIntegrityToken(
    context: Context, authToken: String, session: String, token: ByteString
): TokenResponse {
    val tokenWrapper = TokenRequestWrapper.Builder().apply {
        request = mutableListOf(TokenRequest.Builder().apply {
            droidGuardBody = DroidGuardBody.Builder().apply {
                deviceBody = DeviceIntegrityTokenContent.Builder().apply {
                    sessionWrapper = SessionWrapper.Builder().apply {
                        type = KEY_DROID_GUARD_SESSION_TOKEN_V1
                        this.session = Session.Builder().apply {
                            id = session
                        }.build()
                    }.build()
                    this.token = token.utf8()
                    flowName = EXPRESS_INTEGRITY_FLOW_NAME
                }.build()
            }.build()
        }.build())
    }.build()
    return requestExpressSyncData(context, authToken, tokenWrapper)
}

internal const val PLAY_INTEGRITY_LICENSE_CACHE_PREFS = "play_integrity_license_cache"
internal const val PLAY_INTEGRITY_LICENSED_AT_PREFIX = "licensed_at:"
internal const val PLAY_INTEGRITY_SKIP_PREFIX = "skip:"
private const val PLAY_INTEGRITY_WARMUP_SESSIONS_KEY = "warmup_sessions_v1"
internal const val PLAY_INTEGRITY_DEVICE_TOKEN_IDENTITY_KEY = "device_integrity_auth_identity_v1"
private const val MAX_ANONYMOUS_WRAPPERS_PER_SCOPE = 4
internal const val PLAY_INTEGRITY_LICENSED_TTL_MS = 7L * 24L * 60L * 60L * 1000L
internal const val PLAY_INTEGRITY_SKIP_TTL_MS = 15L * 60L * 1000L
internal const val PLAY_INTEGRITY_AUTH_TOKEN_TIMEOUT_MS = 15_000L
internal val playIntegrityLicenseLocks = ConcurrentHashMap<String, Mutex>()
internal val expressWarmUpSessionStore = WarmUpSessionStore()
private val warmUpSessionPrefsLock = Any()

internal fun recordExpressWarmUpSession(
    context: Context,
    session: ExpressIntegritySession,
    accountName: String,
) {
    if (session.sessionId == 0L || accountName.isBlank()) return
    val key = WarmUpSessionKey(
        packageName = session.packageName,
        cloudProjectNumber = session.cloudProjectNumber,
        webViewRequestMode = normalizeWebViewRequestMode(session.webViewRequestMode),
        sessionId = session.sessionId,
    )
    expressWarmUpSessionStore.bind(key, accountName)
    synchronized(warmUpSessionPrefsLock) {
        val prefs = context.getSharedPreferences(PLAY_INTEGRITY_LICENSE_CACHE_PREFS, Context.MODE_PRIVATE)
        val entries = parsePersistedWarmUpSessions(prefs.getString(PLAY_INTEGRITY_WARMUP_SESSIONS_KEY, null))
        val encodedKey = key.encodeKey()
        entries.remove(encodedKey)
        entries[encodedKey] = accountName
        prefs.edit {
            putString(PLAY_INTEGRITY_WARMUP_SESSIONS_KEY, serializePersistedWarmUpSessions(entries))
        }
    }
}

internal fun lookupExpressWarmUpAccount(context: Context, session: ExpressIntegritySession): String? {
    if (session.originatingWarmUpSessionId == 0L) return null
    val key = WarmUpSessionKey(
        packageName = session.packageName,
        cloudProjectNumber = session.cloudProjectNumber,
        webViewRequestMode = normalizeWebViewRequestMode(session.webViewRequestMode),
        sessionId = session.originatingWarmUpSessionId,
    )
    expressWarmUpSessionStore.lookup(key)?.let { return it }
    val persisted = synchronized(warmUpSessionPrefsLock) {
        val prefs = context.getSharedPreferences(PLAY_INTEGRITY_LICENSE_CACHE_PREFS, Context.MODE_PRIVATE)
        parsePersistedWarmUpSessions(prefs.getString(PLAY_INTEGRITY_WARMUP_SESSIONS_KEY, null))[key.encodeKey()]
    }
    if (!persisted.isNullOrBlank()) {
        expressWarmUpSessionStore.bind(key, persisted)
        return persisted
    }
    return null
}

internal fun preferredIntegrityAccountNamesForRequest(
    context: Context,
    session: ExpressIntegritySession,
    activeAnonymousAccountName: String? = null,
): List<String> {
    if (session.webViewRequestMode != 0) {
        return listOf(RESULT_UN_AUTH)
    }
    val userAccounts = orderedIntegrityAccountNames(context, session.packageName)
        .filter { it != RESULT_UN_AUTH && !isAnonymousIntegrityAccount(it) }
    return buildList {
        addAll(userAccounts)
        if (!activeAnonymousAccountName.isNullOrBlank()) {
            add(activeAnonymousAccountName)
        }
        add(RESULT_AURORA_ANON)
        add(RESULT_UN_AUTH)
    }.distinct()
}

internal suspend fun resolveIntegrityRequestWrapperForSession(
    context: Context,
    expressIntegritySession: ExpressIntegritySession,
): IntegrityRequestWrapper? {
    val activeAnonAccount = if (expressIntegritySession.webViewRequestMode == 0) {
        DefaultAuroraAnonymousAuth.currentAccountName(context)
    } else {
        null
    }
    val preferredAccountNames = withContext(Dispatchers.IO) {
        preferredIntegrityAccountNamesForRequest(context, expressIntegritySession, activeAnonAccount)
    }
    if (expressIntegritySession.originatingWarmUpSessionId != 0L) {
        val boundAccountName = withContext(Dispatchers.IO) {
            lookupExpressWarmUpAccount(context, expressIntegritySession)
        } ?: return null
        val allowed = boundAccountName in preferredAccountNames ||
            (expressIntegritySession.webViewRequestMode == 0 && isAnonymousIntegrityAccount(boundAccountName))
        if (!allowed) {
            return null
        }
        return getIntegrityRequestWrapper(
            context = context,
            expressIntegritySession = expressIntegritySession,
            preferredAccountNames = preferredAccountNames,
            boundAccountName = boundAccountName,
        )
    }
    return getIntegrityRequestWrapper(
        context = context,
        expressIntegritySession = expressIntegritySession,
        preferredAccountNames = preferredAccountNames,
        boundAccountName = null,
    )
}

internal suspend fun awaitAuthTokenFuture(
    timeoutMs: Long = PLAY_INTEGRITY_AUTH_TOKEN_TIMEOUT_MS,
    startFuture: (AccountManagerCallback<Bundle>) -> AccountManagerFuture<Bundle>,
): String? = withTimeoutOrNull(timeoutMs) {
    suspendCancellableCoroutine { continuation ->
        val future = startFuture(AccountManagerCallback { completedFuture: AccountManagerFuture<Bundle> ->
            if (!continuation.isActive) return@AccountManagerCallback
            try {
                val result = completedFuture.result.getString(AccountManager.KEY_AUTHTOKEN)
                continuation.resume(result)
            } catch (e: Exception) {
                Log.w(TAG, "getAuthToken: ", e)
                continuation.resume(null)
            }
        })
        continuation.invokeOnCancellation {
            runCatching { future.cancel(true) }
        }
    }
}

internal suspend fun getAuthTokenForAccount(
    accountManager: AccountManager,
    account: Account,
    authTokenType: String,
    timeoutMs: Long = PLAY_INTEGRITY_AUTH_TOKEN_TIMEOUT_MS,
): String? = awaitAuthTokenFuture(timeoutMs) { callback ->
    accountManager.getAuthToken(account, authTokenType, false, callback, null)
}

internal fun orderedIntegrityAccountNames(context: Context, packageName: String): List<String> {
    val accountNames = runCatching {
        AccountManager.get(context).getAccountsByType(DEFAULT_ACCOUNT_TYPE).map { it.name }
    }.getOrDefault(emptyList())
    if (accountNames.isEmpty()) return listOf(RESULT_UN_AUTH)
    val prefs = context.getSharedPreferences(PLAY_INTEGRITY_LICENSE_CACHE_PREFS, Context.MODE_PRIVATE)
    val nowMs = System.currentTimeMillis()
    val cachedLicensed = accountNames.filter {
        isCacheEntryFresh(
            cachedAtMs = prefs.getLong("$PLAY_INTEGRITY_LICENSED_AT_PREFIX$it|$packageName", 0L),
            nowMs = nowMs,
            ttlMs = PLAY_INTEGRITY_LICENSED_TTL_MS,
        )
    }.toSet()
    return orderPlayIntegrityAccountNames(accountNames, cachedLicensed)
}

internal suspend fun resolvePlayIntegrityAuth(
    context: Context,
    packageName: String,
    versionCode: Int,
    webViewRequestMode: Int = 0,
): PlayIntegrityAccountResolution {
    if (webViewRequestMode != 0) {
        return PlayIntegrityAccountResolution(RESULT_UN_AUTH, "", licensed = false)
    }
    val accountManager = AccountManager.get(context)
    val accounts = withContext(Dispatchers.IO) {
        accountManager.getAccountsByType(DEFAULT_ACCOUNT_TYPE)
    }
    val accountsByName = accounts.associateBy { it.name }
    val mutex = playIntegrityLicenseLocks.computeIfAbsent(packageName) { Mutex() }
    return mutex.withLock {
        val prefs = context.getSharedPreferences(PLAY_INTEGRITY_LICENSE_CACHE_PREFS, Context.MODE_PRIVATE)
        val nowMs = System.currentTimeMillis()
        val cachedLicensed = accountsByName.keys.filter {
            isCacheEntryFresh(
                cachedAtMs = prefs.getLong("$PLAY_INTEGRITY_LICENSED_AT_PREFIX$it|$packageName", 0L),
                nowMs = nowMs,
                ttlMs = PLAY_INTEGRITY_LICENSED_TTL_MS,
            )
        }.toSet()
        val (checkExistingLicense, ensureLicense, androidId) = withContext(Dispatchers.IO) {
            val licensingEnabled = try {
                VendingPreferences.isLicensingEnabled(context)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            val purchaseFreeApps = try {
                VendingPreferences.isLicensingPurchaseFreeAppsEnabled(context)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            val resolvedAndroidId = GServices.getString(context.contentResolver, "android_id", "1")?.toLongOrNull() ?: 1L
            val (effectiveCheckExisting, effectiveEnsureLicense) = resolveLicensingFlags(licensingEnabled, purchaseFreeApps)
            Triple(effectiveCheckExisting, effectiveEnsureLicense, resolvedAndroidId)
        }
        val httpClient = HttpClient()

        resolvePlayIntegrityAccount(
            accountNames = accounts.map { it.name },
            cachedLicensedAccounts = cachedLicensed,
            ensureLicense = ensureLicense,
            checkExistingLicense = checkExistingLicense,
            isSkipCached = { accountName ->
                isCacheEntryFresh(
                    cachedAtMs = prefs.getLong("$PLAY_INTEGRITY_SKIP_PREFIX$accountName|$packageName", 0L),
                    nowMs = nowMs,
                    ttlMs = PLAY_INTEGRITY_SKIP_TTL_MS,
                )
            },
            fetchAuthToken = { accountName ->
                val account = accountsByName[accountName] ?: return@resolvePlayIntegrityAccount null
                getAuthTokenForAccount(accountManager, account, AUTH_TOKEN_SCOPE)
            },
            checkLicensed = { _, authToken ->
                withContext(Dispatchers.IO) {
                    try {
                        httpClient.makeLicenseV2Request(packageName, authToken, versionCode, androidId)?.result == LICENSED
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.d(TAG, "Play license check failed for $packageName", e)
                        false
                    }
                }
            },
            acquireFreeLicense = { accountName ->
                val account = accountsByName[accountName] ?: return@resolvePlayIntegrityAccount false
                withContext(Dispatchers.IO) {
                    try {
                        Log.d(TAG, "Acquiring free Play license for $packageName before Play Integrity")
                        httpClient.acquireFreeAppLicense(context, account, packageName)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Free Play license acquisition failed for $packageName", e)
                        false
                    }
                }
            },
            onLicensed = { accountName ->
                prefs.edit {
                    putLong("$PLAY_INTEGRITY_LICENSED_AT_PREFIX$accountName|$packageName", System.currentTimeMillis())
                    remove("$PLAY_INTEGRITY_SKIP_PREFIX$accountName|$packageName")
                }
                Log.d(TAG, "Play license confirmed for $packageName")
            },
            onAcquireFailed = { accountName ->
                prefs.edit {
                    putLong("$PLAY_INTEGRITY_SKIP_PREFIX$accountName|$packageName", System.currentTimeMillis())
                }
            },
            fallbackAnonymous = {
                resolveAnonymousFallbackLicense(
                    packageName = packageName,
                    ensureLicense = ensureLicense,
                    getSession = { forceRefresh ->
                        DefaultAuroraAnonymousAuth.getSession(context, forceRefresh = forceRefresh)
                    },
                    invalidateSession = { session ->
                        DefaultAuroraAnonymousAuth.invalidate(context, session)
                    },
                    isSkipCached = { cacheKey ->
                        isCacheEntryFresh(
                            cachedAtMs = prefs.getLong("$PLAY_INTEGRITY_SKIP_PREFIX$cacheKey", 0L),
                            nowMs = System.currentTimeMillis(),
                            ttlMs = PLAY_INTEGRITY_SKIP_TTL_MS,
                        )
                    },
                    checkLicensed = { authToken ->
                        withContext(Dispatchers.IO) {
                            try {
                                val licensed = httpClient.makeLicenseV2Request(
                                    packageName,
                                    authToken,
                                    versionCode,
                                    androidId,
                                )?.result == LICENSED
                                if (licensed) {
                                    AnonymousLicenseCheckOutcome.LICENSED
                                } else {
                                    AnonymousLicenseCheckOutcome.UNLICENSED
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: ClientRequestException) {
                                if (e.response.status.value == 401) {
                                    Log.d(TAG, "Anonymous Play token expired (401) for $packageName; refreshing")
                                    AnonymousLicenseCheckOutcome.AUTH_EXPIRED
                                } else {
                                    Log.d(TAG, "Anonymous Play license check returned HTTP ${e.response.status.value} for $packageName")
                                    AnonymousLicenseCheckOutcome.ERROR
                                }
                            } catch (e: Exception) {
                                Log.d(TAG, "Anonymous Play license check failed for $packageName (${e.javaClass.simpleName})")
                                AnonymousLicenseCheckOutcome.ERROR
                            }
                        }
                    },
                    acquireFreeLicense = { authData ->
                        withContext(Dispatchers.IO) {
                            try {
                                Log.d(TAG, "Acquiring free Play license for $packageName via anonymous fallback")
                                httpClient.acquireFreeAppLicenseWithAuthData(context, authData, packageName)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Log.w(TAG, "Anonymous free Play license acquisition failed for $packageName (${e.javaClass.simpleName})")
                                false
                            }
                        }
                    },
                    onLicensed = { cacheKey ->
                        prefs.edit {
                            putLong("$PLAY_INTEGRITY_LICENSED_AT_PREFIX$cacheKey", System.currentTimeMillis())
                            remove("$PLAY_INTEGRITY_SKIP_PREFIX$cacheKey")
                        }
                        Log.d(TAG, "Play license confirmed for $packageName via anonymous fallback")
                    },
                    onAcquireFailed = { cacheKey ->
                        prefs.edit {
                            putLong("$PLAY_INTEGRITY_SKIP_PREFIX$cacheKey", System.currentTimeMillis())
                        }
                    },
                )
            },
        )
    }
}

// TODO: deduplicate with vending/extensions.kt
internal suspend fun getAuthTokenWithAccount(context: Context, authTokenType: String): Pair<String, String> {
    val accountManager = AccountManager.get(context)
    val accounts = accountManager.getAccountsByType(DEFAULT_ACCOUNT_TYPE)
    if (accounts.isEmpty()) {
        Log.w(TAG, "getAuthToken: No Google account found")
        return RESULT_UN_AUTH to ""
    }
    for (account in accounts) {
        val result = getAuthTokenForAccount(accountManager, account, authTokenType)
        if (result != null) {
            return account.name to result
        }
    }
    return RESULT_UN_AUTH to ""
}

suspend fun getAuthToken(context: Context, authTokenType: String): String =
    getAuthTokenWithAccount(context, authTokenType).second

suspend fun requestIntegritySyncData(context: Context, authToken: String, request: IntegrityRequest): IntegrityResponse {
    val androidId = GServices.getString(context.contentResolver, "android_id", "1")?.toLong() ?: 1
    return HttpClient().post(
        url = "https://play-fe.googleapis.com/fdfe/integrity",
        headers = buildRequestHeaders(authToken, androidId),
        payload = request,
        adapter = IntegrityResponse.ADAPTER
    )
}

suspend fun requestExpressSyncData(context: Context, authToken: String, request: TokenRequestWrapper): TokenResponse {
    val androidId = GServices.getString(context.contentResolver, "android_id", "1")?.toLong() ?: 1
    return HttpClient().post(
        url = "https://play-fe.googleapis.com/fdfe/sync?nocache_qos=lt",
        headers = buildRequestHeaders(authToken, androidId),
        payload = request,
        adapter = TokenResponse.ADAPTER
    )
}

suspend fun requestIntermediateIntegrity(
    context: Context, authToken: String, request: IntermediateIntegrityRequest
): IntermediateIntegrityResponseWrapperExtend {
    val androidId = GServices.getString(context.contentResolver, "android_id", "1")?.toLong() ?: 1
    return HttpClient().post(
        url = "https://play-fe.googleapis.com/fdfe/intermediateIntegrity",
        headers = buildRequestHeaders(authToken, androidId),
        payload = request,
        adapter = IntermediateIntegrityResponseWrapperExtend.ADAPTER
    )
}

fun buildClientKeyExtend(
    context: Context,
    session: ExpressIntegritySession,
    packageInformation: PackageInformation,
    clientKey: ClientKey
): ClientKeyExtend {
    return ClientKeyExtend.Builder().apply {
        cloudProjectNumber = session.cloudProjectNumber
        keySetHandle = clientKey.keySetHandle
        if (session.webViewRequestMode == 2) {
            this.optPackageName = KEY_OPT_PACKAGE
            this.versionCode = 0
        } else {
            this.optPackageName = session.packageName
            this.versionCode = packageInformation.versionCode
            this.certificateSha256Hashes = packageInformation.certificateSha256Hashes
        }
        this.deviceSerialHash = ProfileManager.getSerial(context).toByteArray().sha256().toByteString()
    }.build()
}

fun buildInstallSourceMetaData(
    context: Context,
    packageName: String
): InstallSourceMetaData {
    fun resolveInstallerType(name: String?): InstallerType = when {
        name.isNullOrEmpty() -> InstallerType.UNSPECIFIED_INSTALLER
        name == Constants.VENDING_PACKAGE_NAME -> InstallerType.PHONESKY_INSTALLER
        else -> InstallerType.OTHER_INSTALLER
    }

    fun resolvePackageSourceType(type: Int): PackageSourceType = when (type) {
        1 -> PackageSourceType.PACKAGE_SOURCE_OTHER
        2 -> PackageSourceType.PACKAGE_SOURCE_STORE
        3 -> PackageSourceType.PACKAGE_SOURCE_LOCAL_FILE
        4 -> PackageSourceType.PACKAGE_SOURCE_DOWNLOADED_FILE
        else -> PackageSourceType.PACKAGE_SOURCE_UNSPECIFIED
    }

    val builder = InstallSourceMetaData.Builder().apply {
        installingPackageName = InstallerType.UNSPECIFIED_INSTALLER
        initiatingPackageName = InstallerType.UNSPECIFIED_INSTALLER
        originatingPackageName = InstallerType.UNSPECIFIED_INSTALLER
        updateOwnerPackageName = InstallerType.UNSPECIFIED_INSTALLER
        packageSourceType = PackageSourceType.PACKAGE_SOURCE_UNSPECIFIED
    }

    val applicationInfo = runCatching {
        context.packageManager.getApplicationInfo(packageName, 0)
    }.getOrNull()

    if (Build.VERSION.SDK_INT >= 30) {
        runCatching {
            val info = context.packageManager.getInstallSourceInfo(packageName)
            builder.apply {
                initiatingPackageName = resolveInstallerType(info.initiatingPackageName)
                installingPackageName = resolveInstallerType(info.installingPackageName)
                originatingPackageName = resolveInstallerType(info.originatingPackageName)

                if (Build.VERSION.SDK_INT >= 34) {
                    updateOwnerPackageName = resolveInstallerType(info.updateOwnerPackageName)
                }
                if (Build.VERSION.SDK_INT >= 33) {
                    packageSourceType = resolvePackageSourceType(info.packageSource)
                }
            }
        }
    } else {
        builder.installingPackageName = runCatching {
            resolveInstallerType(context.packageManager.getInstallerPackageName(packageName))
        }.getOrElse { InstallerType.UNSPECIFIED_INSTALLER }
    }

    builder.appFlags = applicationInfo?.let { info ->
        buildList {
            if (info.flags and ApplicationInfo.FLAG_SYSTEM != 0) add(SystemAppFlag.FLAG_SYSTEM)
            if (info.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0) {
                add(SystemAppFlag.FLAG_UPDATED_SYSTEM_APP)
            }
        }.ifEmpty { listOf(SystemAppFlag.SYSTEM_APP_INFO_UNSPECIFIED) }
    } ?: listOf(SystemAppFlag.SYSTEM_APP_INFO_UNSPECIFIED)

    return builder.build()
}

internal fun buildIntermediateIntegrityRequest(
    deviceIntegrity: DeviceIntegrity,
    clientKeyExtend: ClientKeyExtend,
    playCoreVersion: PlayCoreVersion,
    session: ExpressIntegritySession,
    installSourceMetaData: InstallSourceMetaData,
): IntermediateIntegrityRequest = IntermediateIntegrityRequest.Builder().apply {
    deviceIntegrityToken(deviceIntegrity.deviceIntegrityToken)
    readAes128GcmBuilderFromClientKey(deviceIntegrity.clientKey)?.let {
        clientKeyExtendBytes(it.encrypt(clientKeyExtend.encode(), null).toByteString())
    }
    playCoreVersion(playCoreVersion)
    sessionId(session.sessionId)
    installSourceMetaData(installSourceMetaData)
    cloudProjectNumber(session.cloudProjectNumber)
    playProtectDetails(PlayProtectDetails(PlayProtectState.PLAY_PROTECT_STATE_NO_PROBLEMS))
    if (session.webViewRequestMode != 0) {
        requestMode(RequestMode.Builder().mode(normalizeWebViewRequestMode(session.webViewRequestMode)).build())
    }
}.build()

fun validateIntermediateIntegrityResponse(intermediateIntegrityResponse: IntermediateIntegrityResponseData) {
    val intermediateIntegrity = intermediateIntegrityResponse.intermediateIntegrity

    requireNotNull(intermediateIntegrity.intermediateToken) { "Null intermediateToken" }
    requireNotNull(intermediateIntegrity.serverGenerated) { "Null serverGenerated" }
}

