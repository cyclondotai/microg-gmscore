/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.auth.folsom

import android.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.auth.folsom.ui.FolsomWebViewHelper
import org.microg.gms.auth.folsom.ui.WebLogin
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The recovery WebView signs in with `weblogin:url=` cookies, as GMS 26.45.31 WebLoginHelper does. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class FolsomWebLoginTest {
    private fun token(result: WebLoginResult) =
        Base64.encodeToString(WebLoginResponse(result = result).encode(), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)

    @Test fun theServiceNamesThePageOrigin() {
        assertEquals("weblogin:url=https://accounts.google.com",
            FolsomWebViewHelper.webLoginService("https://accounts.google.com/encryption/unlock/android?kdi=x&hl=en"))
        assertEquals("weblogin:url=https://passwords.google.com",
            FolsomWebViewHelper.webLoginService("https://passwords.google.com/embedded/encryption/enroll/intro?ilcp=true"))
    }

    @Test fun cookiesAreWrittenLikeSetCookieHeaders() {
        val login = FolsomWebViewHelper.webLoginCookies(token(WebLoginResult(status = 1, cookies = listOf(
            WebLoginCookie(name = "SID", value_ = "v1", domain = ".google.com", path = "/", secure = true, httpOnly = true,
                maxAge = 3600, priority = 3, sameSite = "none", sameParty = "1"),
            WebLoginCookie(name = "HSID", value_ = "v2", host = "accounts.google.com", domain = ".google.com", httpOnly = true, priority = 1),
            WebLoginCookie(name = "LSOLH", value_ = "v3", host = "accounts.google.com", secure = true, maxAge = 0, priority = 7),
            WebLoginCookie(name = "", value_ = "dropped", host = "accounts.google.com"),
            WebLoginCookie(name = "NOVALUE", host = "accounts.google.com"),
            WebLoginCookie(name = "NOHOST", value_ = "dropped"),
        ))))
        assertTrue(login is WebLogin.Cookies)
        assertEquals(listOf(
            "https://.google.com" to "SID=v1;HttpOnly;Secure;Domain=.google.com;Path=/;Max-Age=3600;Priority=HIGH;SameSite=none;SameParty",
            "http://accounts.google.com" to "HSID=v2;HttpOnly;Domain=.google.com;Priority=LOW",
            "https://accounts.google.com" to "LSOLH=v3;Secure;Priority=UNKNOWN_PRIORITY",
        ), (login as WebLogin.Cookies).cookies)
    }

    @Test fun anAccountThatMustSignInAgainIsResolvable() {
        assertSame(WebLogin.SignInAgain, FolsomWebViewHelper.webLoginCookies(token(WebLoginResult(status = 5,
            accounts = listOf(WebLoginAccount(status = 1), WebLoginAccount(status = 2, detail = "reauth"))))))
        assertSame(WebLogin.Failed, FolsomWebViewHelper.webLoginCookies(token(WebLoginResult(status = 5,
            accounts = listOf(WebLoginAccount(status = 3))))))
    }

    @Test fun retriesAndGarbageFail() {
        assertSame(WebLogin.Failed, FolsomWebViewHelper.webLoginCookies(token(WebLoginResult(status = 2))))
        assertSame(WebLogin.Failed, FolsomWebViewHelper.webLoginCookies(token(WebLoginResult())))
        assertSame(WebLogin.Failed, FolsomWebViewHelper.webLoginCookies("https://accounts.google.com/MergeSession?uberauth=x"))
        assertSame(WebLogin.Failed, FolsomWebViewHelper.webLoginCookies(""))
    }
}
