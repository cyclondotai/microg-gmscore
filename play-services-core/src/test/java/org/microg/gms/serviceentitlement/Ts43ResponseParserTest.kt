/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.serviceentitlement

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class Ts43ResponseParserTest {
    @Test
    fun `the token is read from the TOKEN characteristic`() {
        assertEquals("auth-token-1", Ts43ResponseParser.authenticationToken(xmlConfiguration().body))
    }

    @Test
    fun `bare ampersands in carrier XML do not break parsing`() {
        val xml = """<wap-provisioningdoc version="1.1"><characteristic type="APPLICATION"><parm name="AppID" value="ap2004"/>""" +
                """<parm name="ServiceFlow_URL" value="https://carrier.example.test/flow?a=1&b=2&amp;c=3"/></characteristic>""" +
                """<characteristic type="TOKEN"><parm name="token" value="t&amp;1"/></characteristic></wap-provisioningdoc>"""
        assertEquals("t&1", Ts43ResponseParser.authenticationToken(xml))
        val parsed = Ts43ResponseParser.parseXml(xml)!!
        assertEquals("https://carrier.example.test/flow?a=1&b=2&c=3", parsed[listOf("APPLICATION")]!!["ServiceFlow_URL"])
    }

    @Test
    fun `nested characteristics keep their path and a nested TOKEN is found`() {
        val xml = """<?xml version="1.0"?><wap-provisioningdoc><characteristic type="PrimaryConfiguration">""" +
                """<characteristic type="Token"><parm name="Token" value="nested"/></characteristic></characteristic></wap-provisioningdoc>"""
        assertEquals("nested", Ts43ResponseParser.authenticationToken(xml))
        assertEquals(mapOf("Token" to "nested"), Ts43ResponseParser.parseXml(xml)!![listOf("PrimaryConfiguration", "Token")])
    }

    @Test
    fun `a top-level token wins over a nested one`() {
        val xml = """<wap-provisioningdoc><characteristic type="X"><characteristic type="TOKEN"><parm name="token" value="inner"/>""" +
                """</characteristic></characteristic><characteristic type="TOKEN"><parm name="token" value="outer"/></characteristic></wap-provisioningdoc>"""
        assertEquals("outer", Ts43ResponseParser.authenticationToken(xml))
    }

    @Test
    fun `the JSON form is read`() {
        assertEquals("j1", Ts43ResponseParser.authenticationToken("""{"Vers":{"version":"1"},"Token":{"token":"j1","validity":"3600"}}"""))
        assertEquals("j2", Ts43ResponseParser.authenticationToken("""{"TOKEN":{"Token":"j2"}}"""))
    }

    @Test
    fun `no token gives null`() {
        for (body in listOf("", "   ", "<wap-provisioningdoc/>", "<broken", "{}", """{"Token":{}}""", """{"Token":{"token":""}}""", "plain text",
            """<wap-provisioningdoc><characteristic type="TOKEN"><parm name="token" value=""/></characteristic></wap-provisioningdoc>""")) {
            assertNull(body, Ts43ResponseParser.authenticationToken(body))
        }
    }

    @Test
    fun `a document type declaration is not processed`() {
        val xml = """<?xml version="1.0"?><!DOCTYPE d [<!ENTITY e SYSTEM "file:///etc/hostname">]>""" +
                """<wap-provisioningdoc><characteristic type="TOKEN"><parm name="token" value="&e;"/></characteristic></wap-provisioningdoc>"""
        assertNull(Ts43ResponseParser.authenticationToken(xml))
    }
}
