/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.serviceentitlement

import org.json.JSONException
import org.json.JSONObject
import org.w3c.dom.Element
import org.xml.sax.ErrorHandler
import org.xml.sax.InputSource
import org.xml.sax.SAXParseException
import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/** Reads TS.43 entitlement configurations: OMA-DM style XML (`wap-provisioningdoc`) or the JSON equivalent. */
object Ts43ResponseParser {
    private val BARE_AMPERSAND = Regex("&(?!(?:amp|lt|gt|quot|apos|#[0-9]+|#x[0-9a-fA-F]+);)")

    /**
     * The authentication token: XML `characteristic type="TOKEN"` / `parm name="token"`, else JSON `Token.token`.
     * Returns null when the configuration holds none.
     */
    fun authenticationToken(body: String): String? {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("<")) {
            parseXml(trimmed)?.let { characteristics ->
                characteristics.entries
                    .sortedBy { it.key.size }
                    .firstNotNullOfOrNull { (path, parms) -> if (path.last().equals("TOKEN", true)) parms.findIgnoreCase("token") else null }
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { return it }
            }
        }
        return jsonToken(trimmed)
    }

    /**
     * Every `characteristic` by its path of `type` attributes (outermost first) with its `parm` name/value pairs.
     * Returns null for a body that is not well-formed XML even after escaping bare ampersands, which carrier servers
     * often leave in URLs.
     */
    fun parseXml(body: String): Map<List<String>, Map<String, String>>? {
        val result = LinkedHashMap<List<String>, MutableMap<String, String>>()
        for ((path, fields) in blocks(body) ?: return null) {
            result.getOrPut(path) { LinkedHashMap() }.putAll(fields)
        }
        return result
    }

    // Sibling APPLICATIONs share a path. Their token, result and AppID must come from the same block.
    internal fun application(body: String, appId: String): Map<String, String>? =
        blocks(body)?.singleOrNull { (path, fields) ->
            path == listOf("APPLICATION") && fields["AppID"] == appId
        }?.second

    private fun blocks(body: String): List<Pair<List<String>, Map<String, String>>>? {
        val document = try {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = false
                isExpandEntityReferences = false
                runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            }
            factory.newDocumentBuilder().apply { setErrorHandler(QuietErrorHandler) }
                .parse(InputSource(StringReader(BARE_AMPERSAND.replace(body, "&amp;"))))
        } catch (e: Exception) {
            return null
        }
        val result = mutableListOf<Pair<List<String>, Map<String, String>>>()
        fun walk(element: Element, path: List<String>, fields: MutableMap<String, String>?) {
            val children = element.childNodes
            for (i in 0 until children.length) {
                val child = children.item(i) as? Element ?: continue
                when (child.tagName.lowercase()) {
                    "characteristic" -> {
                        val childPath = path + child.getAttribute("type")
                        val childFields = linkedMapOf<String, String>()
                        result.add(childPath to childFields)
                        walk(child, childPath, childFields)
                    }
                    "parm" -> fields?.put(child.getAttribute("name"), child.getAttribute("value"))
                    else -> walk(child, path, fields)
                }
            }
        }
        walk(document.documentElement, emptyList(), null)
        return result
    }

    private fun jsonToken(body: String): String? = try {
        val root = JSONObject(body)
        val token = root.keys().asSequence().firstOrNull { it.equals("Token", true) }?.let { root.optJSONObject(it) }
        token?.keys()?.asSequence()?.firstOrNull { it.equals("token", true) }?.let { token.optString(it) }?.takeIf { it.isNotEmpty() }
    } catch (e: JSONException) {
        null
    }

    private fun Map<String, String>.findIgnoreCase(name: String) = entries.firstOrNull { it.key.equals(name, true) }?.value

    /** Fails on errors without the default handler's console output. */
    private object QuietErrorHandler : ErrorHandler {
        override fun warning(exception: SAXParseException) = Unit
        override fun error(exception: SAXParseException) = throw exception
        override fun fatalError(exception: SAXParseException) = throw exception
    }
}
