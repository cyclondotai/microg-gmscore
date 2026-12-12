/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.passwords

import android.app.PendingIntent
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ProviderInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import android.os.ResultReceiver
import android.os.SystemClock
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowBinder
import org.robolectric.shadows.ShadowPendingIntent
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.security.MessageDigest

/** Model a remote ContentProvider Binder caller; Robolectric's normal Binder shadow does not clear its fake UID. */
@Implements(Binder::class)
class PasswordFillBinderIdentityShadow : ShadowBinder() {
    companion object {
        var clears = 0
        var restores = 0
        @JvmStatic @Implementation fun clearCallingIdentity(): Long {
            val prior = Binder.getCallingUid()
            clears++
            ShadowBinder.setCallingUid(Process.myUid())
            return prior.toLong()
        }
        @JvmStatic @Implementation fun restoreCallingIdentity(token: Long) {
            restores++
            ShadowBinder.setCallingUid(token.toInt())
        }
    }
}

/** Reproduce AMS's creator-package UID check at the real PendingIntent factory boundary. */
@Implements(PendingIntent::class)
class PasswordFillPendingIntentShadow : ShadowPendingIntent() {
    companion object {
        var failCreation = false
        var creationUid: Int? = null
        @JvmStatic @Implementation(methodName = "getActivity")
        fun createActivity(context: Context, code: Int, intent: Intent, flags: Int): PendingIntent {
            creationUid = Binder.getCallingUid()
            if (creationUid != Process.myUid()) throw SecurityException("creator package does not belong to remote UID")
            if (failCreation) throw IllegalStateException("synthetic PendingIntent creation failure")
            return ReflectionHelpers.callStaticMethod(ShadowPendingIntent::class.java, "getActivity",
                ClassParameter.from(Context::class.java, context), ClassParameter.from(Int::class.javaPrimitiveType!!, code),
                ClassParameter.from(Intent::class.java, intent), ClassParameter.from(Int::class.javaPrimitiveType!!, flags))
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [PasswordFillBinderIdentityShadow::class, PasswordFillPendingIntentShadow::class])
class PasswordAgentFillProviderTest {
    private val core = "ai.cyclon.core"
    private val services = "com.google.android.gms"
    private val target = "ai.cyclon.dev.passwordprobe"
    private val coreUid = 12345
    private val targetUid = 12346
    private val handle = java.util.UUID.randomUUID().toString().replace("-", "").repeat(2)
    private val signature = Signature("01234567")
    private lateinit var context: Context
    private lateinit var provider: PasswordAgentFillProvider
    private var cancelled = 0

    @Before fun setup() {
        val app: Context = RuntimeEnvironment.getApplication()
        context = object : ContextWrapper(app) {
            override fun getPackageName(): String = services
        }
        installCore(system = true)
        val info = PackageInfo().apply {
            packageName = target
            applicationInfo = ApplicationInfo().apply { packageName = target; uid = targetUid }
            signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(signature)) }
        }
        shadowOf(context.packageManager).installPackage(info)
        ShadowBinder.setCallingUid(coreUid)
        PasswordFillBinderIdentityShadow.clears = 0
        PasswordFillBinderIdentityShadow.restores = 0
        PasswordFillPendingIntentShadow.failCreation = false
        PasswordFillPendingIntentShadow.creationUid = null
        provider = PasswordAgentFillProvider().also {
            it.attachInfo(context, ProviderInfo().apply { authority = "com.google.android.gms.cyclon.password_fill" })
        }
    }
    @After fun cleanup() {
        ShadowBinder.setCallingUid(coreUid)
        PasswordAgentFillRequests.cancel(handle)
        ShadowBinder.reset()
    }
    private fun installCore(system: Boolean) {
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = core
            applicationInfo = ApplicationInfo().apply {
                packageName = core; uid = coreUid; flags = if (system) ApplicationInfo.FLAG_SYSTEM else 0
            }
        })
        shadowOf(context.packageManager).setPackagesForUid(coreUid, core)
    }
    private fun input() = Bundle().apply {
        putString("handle", handle); putString("package", target); putInt("uid", targetUid)
        putByteArray("certificate", MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()))
        putLong("deadline", SystemClock.elapsedRealtime() + 60_000)
        putParcelable("result", object : ResultReceiver(null) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) { if (resultCode == 0) cancelled++ }
        })
    }
    private fun chromeSignature(): Signature = Signature(java.util.Base64.getMimeDecoder().decode(
        javaClass.getResourceAsStream("/google-chrome-release-cert.base64")!!.bufferedReader().use { it.readText() }))

    @Suppress("DEPRECATION")
    private fun installChrome(cert: Signature) {
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = "com.android.chrome"
            applicationInfo = ApplicationInfo().apply { packageName = "com.android.chrome"; uid = targetUid }
            signatures = arrayOf(cert)
            signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(cert)) }
        })
    }

    private fun chromeTarget(cert: Signature, uid: Int = targetUid, origin: String = "https://example.test:8443/") = Bundle().apply {
        putString("package", "com.android.chrome"); putInt("uid", uid)
        putByteArray("certificate", MessageDigest.getInstance("SHA-256").digest(cert.toByteArray()))
        putString("web_origin", origin)
    }

    @Test fun googleSignedChromeAcceptsCoreAttestedExactHttpsOriginIncludingPort() {
        val cert = chromeSignature()
        assertEquals("f0fd6c5b410f25cb25c3b53346c8972fae30f8ee7411df910480ad6b2d60db83",
            MessageDigest.getInstance("SHA-256").digest(cert.toByteArray()).joinToString("") { "%02x".format(it) })
        installChrome(cert)
        val target = PasswordAgentFillTarget.from(context, chromeTarget(cert))
        assertEquals("https://example.test:8443/", target.realm)
        assertTrue(target.valid(context))
        assertNotEquals(target.realm, PasswordAgentFillTarget.from(context,
            chromeTarget(cert, origin = "https://example.test:9443/")).realm)
    }

    @Test fun chromeWrongSignerOrClaimedUidCannotSelectAWebRealm() {
        val cert = chromeSignature()
        installChrome(signature)
        assertThrows(SecurityException::class.java) { PasswordAgentFillTarget.from(context, chromeTarget(signature)) }
        installChrome(cert)
        assertThrows(SecurityException::class.java) { PasswordAgentFillTarget.from(context, chromeTarget(cert, uid = targetUid + 1)) }
        assertThrows(SecurityException::class.java) { PasswordAgentFillTarget.from(context, chromeTarget(signature)) }
        val target = PasswordAgentFillTarget.from(context, chromeTarget(cert))
        installChrome(signature)
        assertFalse(target.valid(context))
    }
    @Suppress("DEPRECATION")
    private fun prepare(): PendingIntent = provider.call("prepare", null, input()).getParcelable("picker")!!

    @Test fun authenticatedCoreCreatesServicesPickerAsOwnUidThenRestoresTheRemoteCaller() {
        val picker = prepare()
        assertEquals(Process.myUid(), PasswordFillPendingIntentShadow.creationUid)
        assertEquals(coreUid, Binder.getCallingUid())
        assertEquals(1, PasswordFillBinderIdentityShadow.clears)
        assertEquals(1, PasswordFillBinderIdentityShadow.restores)
        val saved = shadowOf(picker)
        assertTrue(saved.isActivity)
        assertTrue(saved.isImmutable)
        assertEquals(PendingIntent.FLAG_ONE_SHOT, saved.flags and PendingIntent.FLAG_ONE_SHOT)
        assertEquals(services, saved.savedIntent.component!!.packageName)
        assertEquals(PasswordAgentFillActivity::class.java.name, saved.savedIntent.component!!.className)
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, saved.savedIntent.flags and Intent.FLAG_ACTIVITY_NEW_TASK)
        assertEquals("microg-password-agent:/fill/$handle", saved.savedIntent.data.toString())
        assertNull(saved.savedIntent.extras)
    }
    @Test fun wrongUidNonSystemCoreAndSharedUidAreRefusedBeforeIdentityIsCleared() {
        ShadowBinder.setCallingUid(targetUid)
        assertThrows(SecurityException::class.java) { prepare() }
        ShadowBinder.setCallingUid(coreUid)
        installCore(system = false)
        assertThrows(SecurityException::class.java) { prepare() }
        installCore(system = true)
        shadowOf(context.packageManager).setPackagesForUid(coreUid, core, "untrusted.shared.package")
        assertThrows(SecurityException::class.java) { prepare() }
        assertEquals(0, PasswordFillBinderIdentityShadow.clears)
        assertEquals(0, PasswordFillBinderIdentityShadow.restores)
        assertEquals(coreUid, Binder.getCallingUid())
    }
    @Test fun creationFailureRestoresIdentityAndRevokesOnlyItsNewRequestSoANewAttemptCanPrepare() {
        PasswordFillPendingIntentShadow.failCreation = true
        assertThrows(IllegalStateException::class.java) { prepare() }
        assertEquals(coreUid, Binder.getCallingUid())
        assertEquals(1, PasswordFillBinderIdentityShadow.clears)
        assertEquals(1, PasswordFillBinderIdentityShadow.restores)
        assertEquals(1, cancelled)
        assertThrows(SecurityException::class.java) { PasswordAgentFillRequests.find(Uri.parse("microg-password-agent:/fill/$handle")) }
        PasswordFillPendingIntentShadow.failCreation = false
        assertNotNull(prepare())
        assertEquals(coreUid, Binder.getCallingUid())
        assertEquals(2, PasswordFillBinderIdentityShadow.clears)
        assertEquals(2, PasswordFillBinderIdentityShadow.restores)
    }
    @Test fun cancellationBeforeRegistrationRevokesLatePrepare() {
        provider.call("cancel", handle, null)
        assertThrows(SecurityException::class.java) { prepare() }
    }

    @Test fun arbitraryAppsCannotAssertWebOrigins() {
        val bundle = input().apply { putString("web_origin", "https://example.com") }
        assertThrows(SecurityException::class.java) { PasswordAgentFillTarget.from(context, bundle) }
    }

    @Test fun jellyOriginRequiresInstalledSystemIdentityAndRejectsPathsAndUserInfo() {
        val jelly = "org.lineageos.jelly"
        fun install(system: Boolean) {
            shadowOf(context.packageManager).installPackage(PackageInfo().apply {
                packageName = jelly
                applicationInfo = ApplicationInfo().apply {
                    packageName = jelly; uid = targetUid; flags = if (system) ApplicationInfo.FLAG_SYSTEM else 0
                }
                signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(signature)) }
            })
        }
        val bundle = input().apply { putString("package", jelly); putString("web_origin", "https://example.com") }
        install(false)
        assertThrows(SecurityException::class.java) { PasswordAgentFillTarget.from(context, bundle) }
        install(true)
        assertEquals("https://example.com/", PasswordAgentFillTarget.from(context, bundle).realm)
        for (origin in listOf("http://example.com", "https://example.com/login", "https://owner@example.com", "https://example.com?x=1")) {
            bundle.putString("web_origin", origin)
            assertThrows(SecurityException::class.java) { PasswordAgentFillTarget.from(context, bundle) }
        }
        bundle.putString("web_origin", "https://example.com")
        val target = PasswordAgentFillTarget.from(context, bundle)
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = jelly
            applicationInfo = ApplicationInfo().apply { packageName = jelly; uid = targetUid; flags = ApplicationInfo.FLAG_SYSTEM }
            signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(Signature("abcdef01"))) }
        })
        assertFalse(target.valid(context))
    }

    @Test fun statusRequiresCoreCallerAndReportsDeviceVaultAndSaveV1() {
        val reply = provider.call("status", null, null)
        assertFalse(reply.getBoolean("has_synced_account"))
        assertTrue(reply.getStringArrayList("synced_accounts").orEmpty().isEmpty())
        assertTrue(reply.getBoolean("device_vault_available"))
        assertTrue(reply.getBoolean("save_v1"))
        assertEquals(1, PasswordFillBinderIdentityShadow.clears)
        assertEquals(1, PasswordFillBinderIdentityShadow.restores)

        ShadowBinder.setCallingUid(targetUid)
        assertThrows(SecurityException::class.java) { provider.call("status", null, null) }
        ShadowBinder.setCallingUid(coreUid)
    }

    @Test fun saveRejectsExcludedInstalledPackageBrowserWithoutOriginAndNonCoreCallerAndZeroesPassword() {
        val cert = MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
        // Install an excluded package so PasswordAgentFillTarget.from succeeds and EXCLUDED_PACKAGES is exercised.
        val excludedUid = 10444
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = "com.cyclon.app"
            applicationInfo = ApplicationInfo().apply { packageName = "com.cyclon.app"; uid = excludedUid }
            signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(signature)) }
        })
        val excludedSecret = "super-secret".toCharArray()
        val excludedExtras = Bundle().apply {
            putString("package", "com.cyclon.app")
            putInt("uid", excludedUid)
            putByteArray("certificate", cert)
            putString("username", "alice@example.com")
            putCharArray("password", excludedSecret)
        }
        assertThrows(SecurityException::class.java) { provider.call("save", null, excludedExtras) }
        assertTrue(excludedSecret.all { it == '\u0000' })
        assertFalse(excludedExtras.containsKey("password"))
        assertEquals(1, PasswordFillBinderIdentityShadow.clears)
        assertEquals(1, PasswordFillBinderIdentityShadow.restores)

        // Chrome without web_origin must be rejected (never saved under android://...@com.android.chrome/).
        val chromeUid = 10445
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = "com.android.chrome"
            applicationInfo = ApplicationInfo().apply { packageName = "com.android.chrome"; uid = chromeUid }
            signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(signature)) }
        })
        val chromeSecret = "chrome-secret".toCharArray()
        val chromeExtras = Bundle().apply {
            putString("package", "com.android.chrome")
            putInt("uid", chromeUid)
            putByteArray("certificate", cert)
            putString("username", "alice@example.com")
            putCharArray("password", chromeSecret)
        }
        assertThrows(SecurityException::class.java) { provider.call("save", null, chromeExtras) }
        assertTrue(chromeSecret.all { it == '\u0000' })
        assertFalse(chromeExtras.containsKey("password"))

        // Non-Core caller is rejected before broker and still has its supplied password buffer scrubbed.
        val nonCoreSecret = "caller-secret".toCharArray()
        val nonCoreExtras = Bundle().apply { putCharArray("password", nonCoreSecret) }
        ShadowBinder.setCallingUid(targetUid)
        assertThrows(SecurityException::class.java) { provider.call("save", null, nonCoreExtras) }
        ShadowBinder.setCallingUid(coreUid)
        assertTrue(nonCoreSecret.all { it == '\u0000' })
        assertFalse(nonCoreExtras.containsKey("password"))
    }

    @Test fun saveRejectsCategoryAppBrowserWithoutOriginAndDoesNotCrashOnOrdinaryAppBrowserCheck() {
        val cert = MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
        val browserPkg = "org.mozilla.firefox"
        val browserUid = 10446
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = browserPkg
            applicationInfo = ApplicationInfo().apply { packageName = browserPkg; uid = browserUid }
            signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(signature)) }
        })
        val browserActivity = android.content.pm.ResolveInfo().apply {
            activityInfo = android.content.pm.ActivityInfo().apply {
                packageName = browserPkg
                name = "$browserPkg.App"
            }
        }
        val browserQuery = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_APP_BROWSER)
            .setPackage(browserPkg)
        shadowOf(context.packageManager).addResolveInfoForIntent(browserQuery, browserActivity)

        val browserSecret = "ff-secret".toCharArray()
        val browserExtras = Bundle().apply {
            putString("package", browserPkg)
            putInt("uid", browserUid)
            putByteArray("certificate", cert)
            putString("username", "alice@example.com")
            putCharArray("password", browserSecret)
        }
        assertThrows(SecurityException::class.java) { provider.call("save", null, browserExtras) }
        assertTrue(browserSecret.all { it == '\u0000' })
        assertFalse(browserExtras.containsKey("password"))

        // An ordinary non-browser app passes the browser check cleanly (no IllegalArgumentException from selector Intent).
        val appSecret = "app-secret".toCharArray()
        val appExtras = Bundle().apply {
            putString("package", target)
            putInt("uid", targetUid)
            putByteArray("certificate", cert)
            putString("username", "alice@example.com")
            putCharArray("password", appSecret)
        }
        val outcome = runCatching { provider.call("save", null, appExtras) }
        assertTrue(appSecret.all { it == '\u0000' })
        assertFalse(appExtras.containsKey("password"))
        assertFalse(
            "ordinary app save must not fail with IllegalArgumentException from browser intent check",
            outcome.exceptionOrNull() is IllegalArgumentException,
        )
    }

}
