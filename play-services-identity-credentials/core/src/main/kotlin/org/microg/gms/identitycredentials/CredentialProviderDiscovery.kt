/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.identitycredentials

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import java.io.IOException

private const val DISCOVERY_TAG = "IdentityCredDiscovery"

data class CredentialProviderInfo(
    val serviceComponent: ComponentName,
    val capabilities: List<String>,
    val eventsServiceComponent: ComponentName?,
    val deviceSetupServiceComponent: ComponentName?,
    val isPrimary: Boolean,
) {
    fun supportsEventsFor(requiredCapabilities: Collection<String>): Boolean {
        if (eventsServiceComponent == null) return false
        return requiredCapabilities.all { it in capabilities }
    }
}

object CredentialProviderDiscovery {
    const val SETTING_CREDENTIAL_SERVICE_PRIMARY = "credential_service_primary"
    const val SETTING_CREDENTIAL_SERVICE = "credential_service"
    const val META_DATA_CREDENTIAL_PROVIDER = "android.credentials.provider"

    const val TYPE_PASSWORD_CREDENTIAL = "android.credentials.TYPE_PASSWORD_CREDENTIAL"
    const val TYPE_PUBLIC_KEY_CREDENTIAL = "androidx.credentials.TYPE_PUBLIC_KEY_CREDENTIAL"
    const val TYPE_GOOGLE_ID_TOKEN_CREDENTIAL = "com.google.android.libraries.identity.googleid.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL"
    const val TYPE_DIGITAL_CREDENTIAL = "androidx.credentials.TYPE_DIGITAL_CREDENTIAL"

    const val KEY_IS_CONDITIONAL_REQUEST_SHORT = "is_conditional_request"
    const val KEY_IS_CONDITIONAL_REQUEST = "androidx.credentials.BUNDLE_KEY_IS_CONDITIONAL_REQUEST"

    const val EVENTS_SERVICE_ACTION = "android.credentials.EVENTS_SERVICE_ACTION"
    const val EVENTS_SERVICE_PROVIDER_KEY = "androidx.credentials.providerevents.service.EVENTS_SERVICE_PROVIDER_KEY"
    const val EVENTS_SERVICE_PROVIDER_VALUE = "androidx.credentials.providerevents.playservices.CredentialEventsProviderPlayServices"

    const val EXTRA_CALLING_APP_INFO = "androidx.credentials.providerevents.extra.CALLING_APP_INFO"
    const val EXTRA_CREDENTIAL_REQUEST_ORIGIN = "androidx.credentials.provider.extra.CREDENTIAL_REQUEST_ORIGIN"
    const val EXTRA_CREDENTIAL_REQUEST_PACKAGE_NAME = "androidx.credentials.provider.extra.CREDENTIAL_REQUEST_PACKAGE_NAME"
    const val EXTRA_CREDENTIAL_REQUEST_SIGNING_INFO = "androidx.credentials.provider.extra.CREDENTIAL_REQUEST_SIGNING_INFO"
    const val EXTRA_CONDITIONAL_CREATE_DEADLINE_ELAPSED_MS =
        "org.microg.gms.identitycredentials.EXTRA_CONDITIONAL_CREATE_DEADLINE_ELAPSED_MS"
    const val EXTRA_CONDITIONAL_CREATE_REQUEST_LIFECYCLE =
        "org.microg.gms.identitycredentials.EXTRA_CONDITIONAL_CREATE_REQUEST_LIFECYCLE"
    const val TX_REGISTER_CANCEL_HOOK = android.os.IBinder.FIRST_CALL_TRANSACTION + 100
    const val TX_CANCEL_REQUEST = android.os.IBinder.FIRST_CALL_TRANSACTION + 101

    private const val TAG_CREDENTIAL_PROVIDER = "credential-provider"
    private const val TAG_CAPABILITIES = "capabilities"
    private const val TAG_CAPABILITY = "capability"
    private const val TAG_EVENTS_SERVICE = "events-service"
    private const val TAG_DEVICE_SETUP_SERVICE = "device-setup-service"
    private const val ATTR_NAME = "name"
    private const val ATTR_CLASS_NAME = "class-name"

    fun isSupportedNonConditionalCreateType(type: String): Boolean =
        type == TYPE_PASSWORD_CREDENTIAL ||
            type == TYPE_PUBLIC_KEY_CREDENTIAL ||
            type == TYPE_GOOGLE_ID_TOKEN_CREDENTIAL

    fun getPrimaryProviderComponent(context: Context): ComponentName? {
        val raw = runCatching {
            Settings.Secure.getString(context.contentResolver, SETTING_CREDENTIAL_SERVICE_PRIMARY)
        }.getOrNull() ?: return null
        return ComponentName.unflattenFromString(raw)
    }

    fun getPrimaryProvider(context: Context): CredentialProviderInfo? {
        val component = getPrimaryProviderComponent(context) ?: return null
        return resolveProvider(context, component, isPrimary = true)
    }

    fun resolveProvider(context: Context, component: ComponentName, isPrimary: Boolean): CredentialProviderInfo? {
        val pm = context.packageManager
        val serviceInfo = try {
            pm.getServiceInfo(component, PackageManager.GET_META_DATA)
        } catch (e: PackageManager.NameNotFoundException) {
            Log.d(DISCOVERY_TAG, "Credential provider service not found: $component")
            return null
        } catch (e: Exception) {
            Log.w(DISCOVERY_TAG, "Failed to query credential provider service: $component", e)
            return null
        }

        val parser = try {
            serviceInfo.loadXmlMetaData(pm, META_DATA_CREDENTIAL_PROVIDER)
        } catch (e: Exception) {
            Log.w(DISCOVERY_TAG, "Failed to load credential provider XML metadata: $component", e)
            return null
        } ?: return null

        val parsed = try {
            parser.use { parseCredentialProviderXml(it, component.packageName, pm) }
        } catch (e: Exception) {
            Log.w(DISCOVERY_TAG, "Failed to parse credential provider XML metadata: $component", e)
            return null
        }

        if (parsed.capabilities.isEmpty()) {
            Log.d(DISCOVERY_TAG, "Credential provider has no declared capabilities: $component")
            return null
        }

        return CredentialProviderInfo(
            serviceComponent = component,
            capabilities = parsed.capabilities,
            eventsServiceComponent = parsed.eventsServiceComponent,
            deviceSetupServiceComponent = parsed.deviceSetupServiceComponent,
            isPrimary = isPrimary,
        )
    }

    data class ParsedProviderMetadata(
        val capabilities: List<String>,
        val eventsServiceComponent: ComponentName?,
        val deviceSetupServiceComponent: ComponentName?,
    )

    fun parseCredentialProviderXml(
        parser: XmlPullParser,
        packageName: String,
        packageManager: PackageManager? = null,
    ): ParsedProviderMetadata {
        val capabilities = mutableListOf<String>()
        var eventsService: ComponentName? = null
        var deviceSetupService: ComponentName? = null

        try {
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT && event != XmlPullParser.START_TAG) {
                event = parser.next()
            }
            if (event != XmlPullParser.START_TAG || parser.name != TAG_CREDENTIAL_PROVIDER) {
                return ParsedProviderMetadata(emptyList(), null, null)
            }
            val rootDepth = parser.depth
            event = parser.next()
            while (event != XmlPullParser.END_DOCUMENT && !(event == XmlPullParser.END_TAG && parser.depth <= rootDepth)) {
                if (event == XmlPullParser.START_TAG) {
                    when (parser.name) {
                        TAG_CAPABILITIES -> {
                            val capDepth = parser.depth
                            var inner = parser.next()
                            while (inner != XmlPullParser.END_DOCUMENT && !(inner == XmlPullParser.END_TAG && parser.depth <= capDepth)) {
                                if (inner == XmlPullParser.START_TAG && parser.name == TAG_CAPABILITY) {
                                    val name = parser.getAttributeValue(null, ATTR_NAME)
                                    if (!name.isNullOrEmpty()) {
                                        capabilities.add(name)
                                    }
                                }
                                inner = parser.next()
                            }
                        }
                        TAG_EVENTS_SERVICE -> {
                            eventsService = resolveSubServiceComponent(
                                packageName,
                                parser.getAttributeValue(null, ATTR_CLASS_NAME),
                                packageManager,
                            )
                        }
                        TAG_DEVICE_SETUP_SERVICE -> {
                            deviceSetupService = resolveSubServiceComponent(
                                packageName,
                                parser.getAttributeValue(null, ATTR_CLASS_NAME),
                                packageManager,
                            )
                        }
                    }
                }
                event = parser.next()
            }
        } catch (e: IOException) {
            Log.w(DISCOVERY_TAG, "IO error parsing credential-provider XML for $packageName", e)
        } catch (e: XmlPullParserException) {
            Log.w(DISCOVERY_TAG, "XML parse error in credential-provider XML for $packageName", e)
        }

        return ParsedProviderMetadata(
            capabilities = capabilities.toList(),
            eventsServiceComponent = eventsService,
            deviceSetupServiceComponent = deviceSetupService,
        )
    }

    fun resolveSubServiceComponent(
        packageName: String,
        rawClassName: String?,
        packageManager: PackageManager? = null,
    ): ComponentName? {
        if (rawClassName.isNullOrBlank()) return null
        val trimmed = rawClassName.trim()
        val primaryCandidate = when {
            trimmed.startsWith(".") -> ComponentName(packageName, "$packageName$trimmed")
            trimmed.startsWith("$packageName.") -> ComponentName(packageName, trimmed)
            else -> ComponentName(packageName, "$packageName.$trimmed")
        }
        if (packageManager == null || primaryCandidate.className == trimmed || !trimmed.contains('.')) {
            return primaryCandidate
        }
        if (hasService(packageManager, primaryCandidate)) {
            return primaryCandidate
        }
        val literalCandidate = ComponentName(packageName, trimmed)
        return if (hasService(packageManager, literalCandidate)) literalCandidate else primaryCandidate
    }

    private fun hasService(packageManager: PackageManager, component: ComponentName): Boolean =
        runCatching { packageManager.getServiceInfo(component, 0) != null }.getOrDefault(false)
}
