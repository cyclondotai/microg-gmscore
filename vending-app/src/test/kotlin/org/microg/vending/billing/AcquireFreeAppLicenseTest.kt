/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.vending.billing

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.vending.billing.proto.AppDetails
import org.microg.vending.billing.proto.BuyResponse
import org.microg.vending.billing.proto.DetailsResponse
import org.microg.vending.billing.proto.DocumentDetails
import org.microg.vending.billing.proto.Item
import org.microg.vending.billing.proto.Offer
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class AcquireFreeAppLicenseTest {

    private fun details(
        packageName: String = "com.anthropic.claude",
        versionCode: Int? = 26120219,
        offer: Offer? = Offer(micros = 0L, offerType = 1),
    ): DetailsResponse = DetailsResponse(
        item = Item(
            offer = offer,
            details = DocumentDetails(
                appDetails = AppDetails(
                    versionCode = versionCode,
                    packageName = packageName,
                )
            ),
        )
    )

    @Test
    fun rejectsPaidMissingAndIncompleteOffersWithoutCallingPurchase() = runBlocking {
        val cases = listOf(
            null,
            details(offer = null),
            details(offer = Offer(micros = null, offerType = 1)),
            details(offer = Offer(micros = 4_990_000L, offerType = 1)),
            details(offer = Offer(micros = 0L, offerType = null)),
            details(offer = Offer(micros = 0L, offerType = 0)),
            details(packageName = "com.other.app"),
            details(versionCode = null),
        )

        for (case in cases) {
            var purchaseCalls = 0
            val result = acquireFreeAppLicenseWithTransport(
                packageName = "com.anthropic.claude",
                buildHeaders = { emptyMap() },
                fetchDetails = { case },
                submitPurchase = { _, _ ->
                    purchaseCalls++
                    BuyResponse(deliveryToken = "tok")
                },
                uploadConfig = { "cfg-token" },
            )
            assertFalse("Expected rejection for $case", result)
            assertEquals("Purchase must not be called for $case", 0, purchaseCalls)
        }
    }

    @Test
    fun purchasesExplicitZeroPriceOfferWithVerifiedParameters() = runBlocking {
        var capturedParams: Map<String, String>? = null
        val result = acquireFreeAppLicenseWithTransport(
            packageName = "com.anthropic.claude",
            buildHeaders = { token -> if (token == null) mapOf("X-Token" to "initial") else mapOf("X-Token" to token) },
            fetchDetails = { details(versionCode = 26120219, offer = Offer(micros = 0L, offerType = 1)) },
            submitPurchase = { _, params ->
                capturedParams = params
                BuyResponse(deliveryToken = "delivery-ok")
            },
            uploadConfig = { error("uploadConfig should not be called") },
        )

        assertTrue(result)
        assertEquals(
            mapOf("ot" to "1", "doc" to "com.anthropic.claude", "vc" to "26120219"),
            capturedParams,
        )
    }

    @Test
    fun deviceConfigRetryRefreshesDetailsBeforeRetryingPurchase() = runBlocking {
        var detailsCalls = 0
        val purchaseAttempts = mutableListOf<Pair<Map<String, String>, Map<String, String>>>()

        val result = acquireFreeAppLicenseWithTransport(
            packageName = "com.anthropic.claude",
            buildHeaders = { token -> mapOf("X-Device-Config" to (token ?: "none")) },
            fetchDetails = { headers ->
                detailsCalls++
                if (detailsCalls == 1) {
                    assertEquals("none", headers["X-Device-Config"])
                    details(versionCode = 100, offer = Offer(micros = 0L, offerType = 1))
                } else {
                    assertEquals("fresh-cfg", headers["X-Device-Config"])
                    details(versionCode = 101, offer = Offer(micros = 0L, offerType = 1))
                }
            },
            submitPurchase = { headers, params ->
                purchaseAttempts += headers to params
                if (purchaseAttempts.size == 1) {
                    throw IllegalStateException("http 400")
                }
                BuyResponse(deliveryToken = "delivery-ok")
            },
            uploadConfig = { "fresh-cfg" },
            isDeviceConfigRetryable = { it is IllegalStateException && it.message == "http 400" },
        )

        assertTrue(result)
        assertEquals(2, detailsCalls)
        assertEquals(2, purchaseAttempts.size)
        assertEquals("100", purchaseAttempts[0].second["vc"])
        assertEquals("fresh-cfg", purchaseAttempts[1].first["X-Device-Config"])
        assertEquals("101", purchaseAttempts[1].second["vc"])
    }

    @Test
    fun deviceConfigRetryAbortsWhenRefreshedOfferBecomesPaidOrIncomplete() = runBlocking {
        for (refreshed in listOf(
            details(offer = Offer(micros = 1_990_000L, offerType = 1)),
            details(offer = Offer(micros = 0L, offerType = null)),
        )) {
            var detailsCalls = 0
            var purchaseCalls = 0

            val result = acquireFreeAppLicenseWithTransport(
                packageName = "com.anthropic.claude",
                buildHeaders = { token -> mapOf("X-Device-Config" to (token ?: "none")) },
                fetchDetails = {
                    detailsCalls++
                    if (detailsCalls == 1) details(offer = Offer(micros = 0L, offerType = 1)) else refreshed
                },
                submitPurchase = { _, _ ->
                    purchaseCalls++
                    if (purchaseCalls == 1) throw IllegalStateException("http 400")
                    BuyResponse(deliveryToken = "should-never-happen")
                },
                uploadConfig = { "fresh-cfg" },
                isDeviceConfigRetryable = { it is IllegalStateException && it.message == "http 400" },
            )

            assertFalse(result)
            assertEquals(2, detailsCalls)
            assertEquals(1, purchaseCalls)
        }
    }

    @Test
    fun propagatesCancellationException() = runBlocking {
        var cancelled = false
        try {
            acquireFreeAppLicenseWithTransport(
                packageName = "com.anthropic.claude",
                buildHeaders = { emptyMap() },
                fetchDetails = { throw CancellationException("cancelled") },
                submitPurchase = { _, _ -> BuyResponse(deliveryToken = "tok") },
                uploadConfig = { "cfg" },
            )
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }
}
