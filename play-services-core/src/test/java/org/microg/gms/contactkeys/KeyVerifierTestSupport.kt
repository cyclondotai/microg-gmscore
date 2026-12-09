/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.contactkeys

import android.app.Activity
import android.content.Context
import android.content.res.Resources
import android.view.View
import com.google.android.gms.R
import com.google.android.gms.contactkeys.E2eeSelfKeyParcelable
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowResources
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.io.File
import java.util.concurrent.Executor
import javax.xml.parsers.DocumentBuilderFactory

/** Stands in for the camera: tests hand it the text a QR code would hold. */
internal class FakeScanner(context: Context) : QrScanner {
    override val view: View = View(context)
    private var onText: ((String) -> Unit)? = null
    private var onError: ((Exception) -> Unit)? = null
    val started: Boolean get() = onText != null
    override fun start(onText: (String) -> Unit, onError: (Exception) -> Unit) {
        this.onText = onText
        this.onError = onError
    }

    fun sees(text: String) = onText!!.invoke(text)
    fun fail(error: Exception) = onError!!.invoke(error)
}

/** The screens' environment on an in-memory database, running database work right away, with fake scanners. */
internal class KeyVerifierTestEnvironment : AutoCloseable {
    val database = memoryDatabase()
    val store = ContactKeyStore(database)
    val listeners = AccountKeyListeners(store)
    val scanners = mutableListOf<FakeScanner>()

    init {
        KeyVerifierEnvironment.override = KeyVerifierEnvironment(store, listeners, Executor { it.run() }) { activity ->
            FakeScanner(activity).also { scanners += it }
        }
    }

    override fun close() {
        KeyVerifierEnvironment.override = null
        database.close()
    }
}

/** The contact's phone: its self keys, which its code lists. */
internal fun theirKey(deviceId: String, accountId: String, keyValue: ByteArray, owner: String = MESSAGES) =
    E2eeSelfKeyParcelable(deviceId, accountId, owner, 0L, keyValue, 0)

internal fun codeText(vararg keys: E2eeSelfKeyParcelable) = ContactKeyQrCodec.encode(keys.toList()).single().text

@Suppress("UNCHECKED_CAST")
internal fun <T : View> Activity.viewWithTag(tag: String): T =
    window.decorView.findViewWithTag<View>(tag) as T? ?: throw AssertionError("No view tagged $tag")

/**
 * Serves real `res/values/strings.xml` entries to `@Config(manifest = Config.NONE)` Robolectric tests so the Key
 * Verifier activities resolve `R.string.contactkeys_verifier_*` without turning on `includeAndroidResources` globally
 * (which breaks legacy `sdk = [25]`/`[28]` tests against `minSdkVersion 33`).
 */
@Implements(Resources::class)
class KeyVerifierResourcesShadow : ShadowResources() {
    @RealObject
    private lateinit var realResources: Resources

    @Implementation
    fun getText(id: Int): CharSequence =
        STRINGS_BY_ID[id] ?: Shadow.directlyOn(
            realResources,
            Resources::class.java,
            "getText",
            ClassParameter.from(Int::class.javaPrimitiveType, id),
        )

    private companion object {
        val STRINGS_BY_ID: Map<Int, String> by lazy { loadStringsXml() }

        private fun loadStringsXml(): Map<Int, String> {
            val file = listOf(
                File("src/main/res/values/strings.xml"),
                File("play-services-core/src/main/res/values/strings.xml"),
            ).firstOrNull { it.isFile } ?: error("Could not locate strings.xml")

            val xmlValues = mutableMapOf<String, String>()
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
            val nodes = doc.getElementsByTagName("string")
            for (i in 0 until nodes.length) {
                val node = nodes.item(i)
                val name = node.attributes?.getNamedItem("name")?.nodeValue ?: continue
                xmlValues[name] = unescapeAndroidString(node.textContent)
            }

            val byId = mutableMapOf<Int, String>()
            for (field in R.string::class.java.fields) {
                val value = xmlValues[field.name] ?: continue
                byId[field.getInt(null)] = value
            }
            return byId
        }

        private fun unescapeAndroidString(raw: String): String =
            raw.replace("\\'", "'").replace("\\\"", "\"").replace("\\n", "\n")
    }
}
