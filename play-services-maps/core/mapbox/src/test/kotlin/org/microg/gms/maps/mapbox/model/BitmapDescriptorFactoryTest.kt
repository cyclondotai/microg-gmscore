/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.maps.mapbox.model

import android.graphics.Bitmap
import android.os.Looper
import com.google.android.gms.dynamic.unwrap
import com.mapbox.mapboxsdk.location.LocationComponent
import com.mapbox.mapboxsdk.maps.Image
import com.mapbox.mapboxsdk.maps.MapboxMap
import com.mapbox.mapboxsdk.maps.Style
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class BitmapDescriptorFactoryTest {

    private val registeredMaps = mutableListOf<MapboxMap>()
    private val retainedWrappers = CopyOnWriteArrayList<Any>()

    @After
    fun tearDown() {
        for (map in registeredMaps) {
            BitmapDescriptorFactoryImpl.unregisterMap(map)
        }
        registeredMaps.clear()
        retainedWrappers.clear()
    }

    @Test
    fun backgroundRegisterBitmapDoesNotCrashWhenStyleChangesBeforeMainLooperDrains() {
        val harness = TestMapHarness()
        val map = harness.map
        registeredMaps.add(map)

        harness.startStyleLoad()
        BitmapDescriptorFactoryImpl.registerMap(map)
        harness.finishStyleLoad()

        // Create a bitmap descriptor on a background thread while style #1 is loaded.
        val bitmap = uniqueBitmap()
        val id = runOffMainThread {
            val wrapper = BitmapDescriptorFactoryImpl.fromBitmap(bitmap)
            retainedWrappers.add(wrapper)
            wrapper.unwrap<BitmapDescriptorImpl>()!!.id
        }

        // Before the main looper drains the posted sync, replace the style (like setMapType / setMapStyle),
        // which clears style #1 (setting fullyLoaded = false) and starts loading style #2.
        harness.startStyleLoad()
        BitmapDescriptorFactoryImpl.registerMap(map)

        // Draining the main looper must not touch the superseded style #1 (which would throw
        // IllegalStateException: Calling addImage when a newer style is loading/has loaded).
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(harness.offMainThreadNativeAccess)

        // When style #2 finishes loading, the bitmap is installed on the new style.
        harness.finishStyleLoad()
        assertTrue("expected $id in style #2 images: ${harness.currentImages}", id in harness.currentImages)

        BitmapDescriptorFactoryImpl.disposeDescriptor(id)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun backgroundRegisterBitmapDoesNotTouchMapUnregisteredBeforeMainLooperDrains() {
        val harness = TestMapHarness()
        val map = harness.map
        registeredMaps.add(map)

        harness.startStyleLoad()
        BitmapDescriptorFactoryImpl.registerMap(map)
        harness.finishStyleLoad()

        val bitmap = uniqueBitmap()
        val id = runOffMainThread {
            val wrapper = BitmapDescriptorFactoryImpl.fromBitmap(bitmap)
            retainedWrappers.add(wrapper)
            wrapper.unwrap<BitmapDescriptorImpl>()!!.id
        }

        // Destroy/unregister the map before the main looper processes the posted sync.
        BitmapDescriptorFactoryImpl.unregisterMap(map)
        harness.destroy()

        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(harness.offMainThreadNativeAccess)
        assertFalse("unregistered map should not receive $id", id in harness.currentImages)

        BitmapDescriptorFactoryImpl.disposeDescriptor(id)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun backgroundDisposeReconcilesAndDoesNotCrashWhenStyleChangesBeforeMainLooperDrains() {
        val harness = TestMapHarness()
        val map = harness.map
        registeredMaps.add(map)

        harness.startStyleLoad()
        BitmapDescriptorFactoryImpl.registerMap(map)
        harness.finishStyleLoad()

        val bitmap = uniqueBitmap()
        val wrapper = BitmapDescriptorFactoryImpl.fromBitmap(bitmap)
        retainedWrappers.add(wrapper)
        val id = wrapper.unwrap<BitmapDescriptorImpl>()!!.id
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(id in harness.currentImages)

        // Simulate FinalizerDaemon disposing the descriptor off the main thread.
        runOffMainThread {
            BitmapDescriptorFactoryImpl.disposeDescriptor(id)
        }

        // Replace style before the posted removal runs on the main looper.
        harness.startStyleLoad()
        BitmapDescriptorFactoryImpl.registerMap(map)
        shadowOf(Looper.getMainLooper()).idle()
        harness.finishStyleLoad()

        assertFalse(harness.offMainThreadNativeAccess)
        assertFalse("disposed $id must not be present in new style", id in harness.currentImages)
    }

    @Test
    fun disposeBeforeQueuedAddDrainDoesNotReAddRemovedBitmap() {
        val harness = TestMapHarness()
        val map = harness.map
        registeredMaps.add(map)

        harness.startStyleLoad()
        BitmapDescriptorFactoryImpl.registerMap(map)
        harness.finishStyleLoad()

        val bitmap = uniqueBitmap()
        val id = runOffMainThread {
            val wrapper = BitmapDescriptorFactoryImpl.fromBitmap(bitmap)
            retainedWrappers.add(wrapper)
            val descriptorId = wrapper.unwrap<BitmapDescriptorImpl>()!!.id
            BitmapDescriptorFactoryImpl.disposeDescriptor(descriptorId)
            descriptorId
        }

        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("disposed $id should not be added by stale queued sync", id in harness.addedImages)
        assertFalse("disposed $id should not be present in style", id in harness.currentImages)
        assertTrue("expected removeImage for $id", id in harness.removedImages)
    }

    @Test
    fun reregisterBeforeQueuedRemoveDrainKeepsBitmapInStyle() {
        val harness = TestMapHarness()
        val map = harness.map
        registeredMaps.add(map)

        harness.startStyleLoad()
        BitmapDescriptorFactoryImpl.registerMap(map)
        harness.finishStyleLoad()

        val bitmap = uniqueBitmap()
        val firstWrapper = BitmapDescriptorFactoryImpl.fromBitmap(bitmap)
        retainedWrappers.add(firstWrapper)
        val id = firstWrapper.unwrap<BitmapDescriptorImpl>()!!.id
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(id in harness.currentImages)
        harness.removedImages.clear()

        // Dispose and immediately re-register the same bitmap off-thread before main looper drains.
        runOffMainThread {
            BitmapDescriptorFactoryImpl.disposeDescriptor(id)
            val secondWrapper = BitmapDescriptorFactoryImpl.fromBitmap(bitmap)
            retainedWrappers.add(secondWrapper)
        }

        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("re-registered $id must stay in style", id in harness.currentImages)
        assertFalse("stale queued removal must not remove re-registered $id", id in harness.removedImages)

        BitmapDescriptorFactoryImpl.disposeDescriptor(id)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun supersededStyleDuringNotifyStyleLoadedIsSkippedWithoutThrowing() {
        val harness = TestMapHarness()
        val map = harness.map
        registeredMaps.add(map)

        // Queue an earlier style listener that replaces the style mid-notification, leaving the
        // passed Style with isFullyLoaded == false when later awaitingStyleGetters callbacks run.
        var replaced = false
        harness.startStyleLoad(onStyleLoaded = {
            if (!replaced) {
                replaced = true
                harness.startStyleLoad()
            }
        })
        BitmapDescriptorFactoryImpl.registerMap(map)

        val bitmap = uniqueBitmap()
        val wrapper = BitmapDescriptorFactoryImpl.fromBitmap(bitmap)
        retainedWrappers.add(wrapper)
        val id = wrapper.unwrap<BitmapDescriptorImpl>()!!.id
        shadowOf(Looper.getMainLooper()).idle()

        // First finish triggers onStyleLoaded, which starts style #2 before awaitingStyleGetters runs.
        // MapLibre passes the unloaded style #2 to the awaiting callbacks; both registerMap and
        // syncImageToMaps must skip it without throwing IllegalStateException and requeue for style #2.
        harness.finishStyleLoad()
        assertTrue("unloaded style #2 must not receive addImages yet", harness.addedImages.isEmpty())

        // Once the requeued reconciliation attaches on the next main-looper turn and style #2
        // finishes loading, the image is installed cleanly even without another registerMap call.
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("unloaded style #2 must still not receive addImages before loading", harness.addedImages.isEmpty())
        harness.finishStyleLoad()
        assertTrue("expected $id in style #2 images", id in harness.currentImages)

        BitmapDescriptorFactoryImpl.disposeDescriptor(id)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun styleReplacedAndRegisteredInsideOnStyleLoadedReceivesAllImages() {
        val harness = TestMapHarness()
        val map = harness.map
        registeredMaps.add(map)

        val bitmap1 = uniqueBitmap()
        val wrapper1 = BitmapDescriptorFactoryImpl.fromBitmap(bitmap1)
        retainedWrappers.add(wrapper1)
        val id1 = wrapper1.unwrap<BitmapDescriptorImpl>()!!.id

        var id3: String? = null
        var replaced = false
        harness.startStyleLoad(onStyleLoaded = {
            if (!replaced) {
                replaced = true
                // Replace the style and synchronously re-register the map (and add a new bitmap)
                // inside style #1's onStyleLoaded callback, while MapboxMap.notifyStyleLoaded()
                // is about to drain and clear awaitingStyleGetters.
                harness.startStyleLoad()
                BitmapDescriptorFactoryImpl.registerMap(map)
                val wrapper3 = BitmapDescriptorFactoryImpl.fromBitmap(uniqueBitmap())
                retainedWrappers.add(wrapper3)
                id3 = wrapper3.unwrap<BitmapDescriptorImpl>()!!.id
            }
        })
        BitmapDescriptorFactoryImpl.registerMap(map)

        val bitmap2 = uniqueBitmap()
        val wrapper2 = BitmapDescriptorFactoryImpl.fromBitmap(bitmap2)
        retainedWrappers.add(wrapper2)
        val id2 = wrapper2.unwrap<BitmapDescriptorImpl>()!!.id
        shadowOf(Looper.getMainLooper()).idle()

        // Style #1 completes -> onStyleLoaded replaces with style #2 and calls registerMap(map)
        // before notifyStyleLoaded() drains and clears awaitingStyleGetters.
        harness.finishStyleLoad()
        assertTrue("unloaded style #2 must not receive images during style #1 drain", harness.addedImages.isEmpty())

        // Drain the queued reconciliation onto style #2, then complete style #2.
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("unloaded style #2 must still not receive images before finishing", harness.addedImages.isEmpty())
        harness.finishStyleLoad()
        shadowOf(Looper.getMainLooper()).idle()

        val thirdId = id3!!
        assertTrue("expected $id1 in replacement style images: ${harness.currentImages}", id1 in harness.currentImages)
        assertTrue("expected $id2 in replacement style images: ${harness.currentImages}", id2 in harness.currentImages)
        assertTrue("expected $thirdId in replacement style images: ${harness.currentImages}", thirdId in harness.currentImages)

        BitmapDescriptorFactoryImpl.disposeDescriptor(id1)
        BitmapDescriptorFactoryImpl.disposeDescriptor(id2)
        BitmapDescriptorFactoryImpl.disposeDescriptor(thirdId)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun styleReplacedInsideOnStyleLoadedReceivesImagesEvenIfReplacementFinishesBeforeLooperDrain() {
        val harness = TestMapHarness()
        val map = harness.map
        registeredMaps.add(map)

        val wrapper = BitmapDescriptorFactoryImpl.fromBitmap(uniqueBitmap())
        retainedWrappers.add(wrapper)
        val id = wrapper.unwrap<BitmapDescriptorImpl>()!!.id

        var replaced = false
        harness.startStyleLoad(onStyleLoaded = {
            if (!replaced) {
                replaced = true
                harness.startStyleLoad()
                BitmapDescriptorFactoryImpl.registerMap(map)
            }
        })
        BitmapDescriptorFactoryImpl.registerMap(map)
        shadowOf(Looper.getMainLooper()).idle()

        // Style #1 finishes and swaps to style #2; style #2 finishes before the main looper drains.
        harness.finishStyleLoad()
        assertTrue("unloaded style #2 must not receive images during drain", harness.addedImages.isEmpty())
        harness.finishStyleLoad()
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue("expected $id in already-loaded replacement style: ${harness.currentImages}", id in harness.currentImages)

        BitmapDescriptorFactoryImpl.disposeDescriptor(id)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun styleReplacedInsideAwaitingStyleGetterDoesNotThrowOrDropImages() {
        val harness = TestMapHarness()
        val map = harness.map
        registeredMaps.add(map)

        val wrapper1 = BitmapDescriptorFactoryImpl.fromBitmap(uniqueBitmap())
        retainedWrappers.add(wrapper1)
        val id1 = wrapper1.unwrap<BitmapDescriptorImpl>()!!.id

        harness.startStyleLoad()

        // Register an earlier awaitingStyleGetters callback that replaces the style and calls
        // registerMap / fromBitmap while notifyStyleLoaded() is iterating awaitingStyleGetters.
        var id2: String? = null
        var replaced = false
        map.getStyle {
            if (!replaced) {
                replaced = true
                harness.startStyleLoad()
                BitmapDescriptorFactoryImpl.registerMap(map)
                val wrapper2 = BitmapDescriptorFactoryImpl.fromBitmap(uniqueBitmap())
                retainedWrappers.add(wrapper2)
                id2 = wrapper2.unwrap<BitmapDescriptorImpl>()!!.id
            }
        }
        BitmapDescriptorFactoryImpl.registerMap(map)
        shadowOf(Looper.getMainLooper()).idle()

        // Must not throw ConcurrentModificationException while iterating awaitingStyleGetters.
        harness.finishStyleLoad()
        assertTrue("unloaded style #2 must not receive images during drain", harness.addedImages.isEmpty())

        shadowOf(Looper.getMainLooper()).idle()
        harness.finishStyleLoad()
        shadowOf(Looper.getMainLooper()).idle()

        val secondId = id2!!
        assertTrue("expected $id1 in replacement style images: ${harness.currentImages}", id1 in harness.currentImages)
        assertTrue("expected $secondId in replacement style images: ${harness.currentImages}", secondId in harness.currentImages)

        BitmapDescriptorFactoryImpl.disposeDescriptor(id1)
        BitmapDescriptorFactoryImpl.disposeDescriptor(secondId)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun styleExceptionDuringImageSyncIsCaughtCleanly() {
        val harness = TestMapHarness()
        val map = harness.map
        registeredMaps.add(map)

        harness.startStyleLoad()
        BitmapDescriptorFactoryImpl.registerMap(map)
        harness.finishStyleLoad()

        harness.throwOnAddImages = true
        harness.throwOnRemoveImage = true

        val bitmap = uniqueBitmap()
        val wrapper = BitmapDescriptorFactoryImpl.fromBitmap(bitmap)
        retainedWrappers.add(wrapper)
        val id = wrapper.unwrap<BitmapDescriptorImpl>()!!.id
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("expected addImages attempt to be made and caught", harness.addImageFailures >= 1)

        // Also verify registerMap catches exceptions from style.addImages on style load.
        harness.startStyleLoad()
        BitmapDescriptorFactoryImpl.registerMap(map)
        shadowOf(Looper.getMainLooper()).idle()
        harness.finishStyleLoad()
        assertTrue("expected registerMap addImages failure to be caught", harness.addImageFailures >= 2)

        assertNotNull(id)
        BitmapDescriptorFactoryImpl.disposeDescriptor(id)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("expected removeImage failure to be caught", harness.removeImageFailures >= 1)
    }

    @Test
    fun concurrentMapAndBitmapMutationsDoNotThrow() {
        val harnesses = List(4) { TestMapHarness() }
        harnesses.forEach {
            registeredMaps.add(it.map)
            it.startStyleLoad()
            it.finishStyleLoad()
        }

        val executor = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        val errors = CopyOnWriteArrayList<Throwable>()
        val createdIds = CopyOnWriteArrayList<String>()

        try {
            val futures = List(4) { worker ->
                executor.submit {
                    try {
                        assertTrue(start.await(5, TimeUnit.SECONDS))
                        repeat(25) { i ->
                            val map = harnesses[(worker + i) % harnesses.size].map
                            if (i % 2 == 0) {
                                BitmapDescriptorFactoryImpl.registerMap(map)
                            } else {
                                BitmapDescriptorFactoryImpl.unregisterMap(map)
                            }
                            val wrapper = BitmapDescriptorFactoryImpl.fromBitmap(uniqueBitmap())
                            retainedWrappers.add(wrapper)
                            val id = wrapper.unwrap<BitmapDescriptorImpl>()!!.id
                            createdIds.add(id)
                            BitmapDescriptorFactoryImpl.bitmapSize(id)
                        }
                    } catch (t: Throwable) {
                        errors.add(t)
                    }
                }
            }
            start.countDown()
            futures.forEach { it.get(15, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }

        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("unexpected concurrent errors: $errors", emptyList<Throwable>(), errors)

        createdIds.forEach { BitmapDescriptorFactoryImpl.disposeDescriptor(it) }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun uniqueBitmap(): Bitmap {
        val color = 0xFF000000.toInt() or nextPixelColor.incrementAndGet()
        return Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply {
            setPixel(0, 0, color)
        }
    }

    private fun <T> runOffMainThread(block: () -> T): T {
        val executor = Executors.newSingleThreadExecutor()
        try {
            return executor.submit<T> {
                assertFalse(Looper.myLooper() == Looper.getMainLooper())
                block()
            }.get(10, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }
    }

    private class TestMapHarness(
        @Volatile var throwOnAddImages: Boolean = false,
        @Volatile var throwOnRemoveImage: Boolean = false,
    ) {
        val currentImages = LinkedHashSet<String>()
        val addedImages = mutableListOf<String>()
        val removedImages = mutableListOf<String>()
        @Volatile var addImageFailures = 0
        @Volatile var removeImageFailures = 0
        @Volatile var offMainThreadNativeAccess = false
        private var destroyed = false

        val map: MapboxMap

        init {
            val nativeMapClass = Class.forName("com.mapbox.mapboxsdk.maps.NativeMap")
            val nativeMap = Proxy.newProxyInstance(
                nativeMapClass.classLoader,
                arrayOf(nativeMapClass),
            ) { _, method, args ->
                if (Looper.myLooper() != Looper.getMainLooper()) {
                    offMainThreadNativeAccess = true
                }
                when (method.name) {
                    "isDestroyed" -> destroyed
                    "destroy" -> {
                        destroyed = true
                        null
                    }
                    "addImages" -> {
                        if (throwOnAddImages) {
                            addImageFailures++
                            throw IllegalStateException("synthetic native addImages failure")
                        }
                        @Suppress("UNCHECKED_CAST")
                        val images = args?.get(0) as? Array<Image>
                        images?.forEach { image ->
                            val nameField = Image::class.java.getDeclaredField("name")
                            nameField.isAccessible = true
                            val name = nameField.get(image) as String
                            currentImages.add(name)
                            addedImages.add(name)
                        }
                        null
                    }
                    "removeImage" -> {
                        if (throwOnRemoveImage) {
                            removeImageFailures++
                            throw IllegalStateException("synthetic native removeImage failure")
                        }
                        val id = args?.get(0) as String
                        currentImages.remove(id)
                        removedImages.add(id)
                        null
                    }
                    "setStyleJson", "setStyleUri" -> {
                        currentImages.clear()
                        null
                    }
                    "isFullyLoaded" -> true
                    else -> defaultValue(method.returnType)
                }
            }

            val ctor = MapboxMap::class.java.declaredConstructors.single()
            ctor.isAccessible = true
            map = ctor.newInstance(nativeMap, null, null, null, null, null, mutableListOf<Any>()) as MapboxMap

            val locationCtor = LocationComponent::class.java.getDeclaredConstructor()
            locationCtor.isAccessible = true
            val locationComponent = locationCtor.newInstance()
            val locationField = MapboxMap::class.java.getDeclaredField("locationComponent")
            locationField.isAccessible = true
            locationField.set(map, locationComponent)
        }

        fun startStyleLoad(onStyleLoaded: Style.OnStyleLoaded? = null) {
            map.setStyle(Style.Builder().fromJson("{}"), onStyleLoaded)
        }

        fun finishStyleLoad() {
            val notify = MapboxMap::class.java.getDeclaredMethod("notifyStyleLoaded")
            notify.isAccessible = true
            notify.invoke(map)
        }

        fun destroy() {
            destroyed = true
            val styleField = MapboxMap::class.java.getDeclaredField("style")
            styleField.isAccessible = true
            val style = styleField.get(map) as? Style
            if (style != null) {
                val clear = Style::class.java.getDeclaredMethod("clear")
                clear.isAccessible = true
                clear.invoke(style)
            }
        }

        private fun defaultValue(returnType: Class<*>): Any? = when (returnType) {
            Boolean::class.javaPrimitiveType -> false
            Byte::class.javaPrimitiveType -> 0.toByte()
            Short::class.javaPrimitiveType -> 0.toShort()
            Int::class.javaPrimitiveType -> 0
            Long::class.javaPrimitiveType -> 0L
            Float::class.javaPrimitiveType -> 0f
            Double::class.javaPrimitiveType -> 0.0
            Char::class.javaPrimitiveType -> '\u0000'
            else -> null
        }
    }

    companion object {
        private val nextPixelColor = AtomicInteger(0)
    }
}
