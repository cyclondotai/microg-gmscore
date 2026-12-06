/*
 * Copyright (C) 2019 microG Project Team
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.microg.gms.maps.mapbox.model

import android.content.res.Resources
import android.graphics.*
import android.os.Looper
import android.os.Parcel
import android.util.Log
import com.google.android.gms.dynamic.IObjectWrapper
import com.google.android.gms.dynamic.ObjectWrapper
import com.google.android.gms.maps.model.internal.IBitmapDescriptorFactoryDelegate
import com.mapbox.mapboxsdk.maps.MapboxMap
import com.mapbox.mapboxsdk.maps.Style
import org.microg.gms.maps.mapbox.R
import org.microg.gms.maps.mapbox.runOnMainLooper
import org.microg.gms.utils.toHexString
import java.nio.ByteBuffer
import java.security.MessageDigest


object BitmapDescriptorFactoryImpl : IBitmapDescriptorFactoryDelegate.Stub() {
    private val TAG = "GmsMapBitmap"
    private var resources: Resources? = null
    private var mapResources: Resources? = null
    private val maps = hashSetOf<MapboxMap>()
    // Guarded by synchronized(maps)
    private val pendingMapSyncs = hashSetOf<MapboxMap>()
    private val bitmaps = hashMapOf<String, Bitmap>()
    // Guarded by synchronized(bitmaps)
    private val refCount = hashMapOf<String, Int>()

    fun initialize(mapResources: Resources?, resources: Resources?) {
        BitmapDescriptorFactoryImpl.mapResources = mapResources ?: resources
        BitmapDescriptorFactoryImpl.resources = resources ?: mapResources
    }

    fun registerMap(map: MapboxMap) {
        Log.d(TAG, "registerMap")
        synchronized(maps) {
            maps.add(map)
        }
        scheduleMapImageSync(map)
    }

    fun unregisterMap(map: MapboxMap?) {
        synchronized(maps) {
            maps.remove(map)
            if (map != null) pendingMapSyncs.remove(map)
        }
    }

    fun put(style: Style.Builder) {
        synchronized(bitmaps) {
            for (bitmap in bitmaps) {
                style.withImage(bitmap.key, bitmap.value)
            }
        }
    }

    fun bitmapSize(id: String): FloatArray =
        synchronized(bitmaps) { bitmaps[id] }?.let { floatArrayOf(it.width.toFloat(), it.height.toFloat()) }
            ?: floatArrayOf(0f, 0f)

    fun disposeDescriptor(id: String) {
        val removed = synchronized(bitmaps) {
            val old = refCount[id]
            if (old != null && old > 1) {
                refCount[id] = old - 1
                return
            }
            refCount.remove(id)
            bitmaps.remove(id) != null
        }
        if (removed) unregisterBitmap(id)
    }

    private fun unregisterBitmap(id: String) {
        syncImageToMaps(id)
    }

    /**
     * Schedules a full bitmap sync for [map] on a subsequent main-looper turn.
     *
     * Posting with `forceQueue = true` keeps [MapboxMap.getStyle] out of an active
     * `MapboxMap.notifyStyleLoaded()` drain: MapLibre iterates and then clears `awaitingStyleGetters`
     * after `styleLoadedCallback` returns, so calling `map.getStyle` inline during `onStyleLoaded`
     * after a replacement `setStyle` would either join the same drain and be discarded or throw
     * `ConcurrentModificationException` if invoked from an awaiting getter.
     */
    private fun scheduleMapImageSync(map: MapboxMap) {
        val shouldPost = synchronized(maps) {
            map in maps && pendingMapSyncs.add(map)
        }
        if (!shouldPost) return
        runOnMainLooper(forceQueue = true) {
            val stillRegistered = synchronized(maps) {
                pendingMapSyncs.remove(map)
                map in maps
            }
            if (!stillRegistered) return@runOnMainLooper
            attachMapImageSync(map)
        }
    }

    private fun attachMapImageSync(map: MapboxMap) {
        map.getStyle { style ->
            if (synchronized(maps) { map !in maps }) return@getStyle
            if (!style.isFullyLoaded) {
                scheduleMapImageSync(map)
                return@getStyle
            }
            applyAllImagesToStyle(style)
        }
    }

    private fun attachImageSyncToMap(map: MapboxMap, id: String) {
        if (synchronized(maps) { map !in maps }) return
        map.getStyle { style ->
            if (synchronized(maps) { map !in maps }) return@getStyle
            if (!style.isFullyLoaded) {
                scheduleMapImageSync(map)
                return@getStyle
            }
            applyImageToStyle(style, id)
        }
    }

    private fun applyAllImagesToStyle(style: Style) {
        try {
            val snapshot = synchronized(bitmaps) { HashMap(bitmaps) }
            if (snapshot.isNotEmpty()) style.addImages(snapshot)
        } catch (e: Exception) {
            Log.w(TAG, e)
        }
    }

    private fun applyImageToStyle(style: Style, id: String) {
        try {
            val bitmap = synchronized(bitmaps) { bitmaps[id] }
            if (bitmap != null) style.addImage(id, bitmap) else style.removeImage(id)
        } catch (e: Exception) {
            Log.w(TAG, e)
        }
    }

    /**
     * Brings every live map's current style in line with [bitmaps] for [id]: adds the image if it is registered,
     * removes it otherwise. Apps create descriptors on any thread, and descriptors are disposed from the finalizer,
     * but MapLibre's maps and styles belong to the main thread: a Style looked up elsewhere can be replaced by
     * setStyle (setMapType / setMapStyle) or destroyed before a post runs, and then throws "Calling addImage when a
     * newer style is loading/has loaded". So the map list, the style and the bitmap are all resolved on the main
     * thread when the change is applied. If a map's style is not yet loaded, attaching a style getter is deferred
     * to the next main-looper turn so it never joins an active `notifyStyleLoaded()` drain, and any callback that
     * receives a superseded/unloaded style requeues a coalesced full sync via [scheduleMapImageSync].
     */
    private fun syncImageToMaps(id: String) {
        val alreadyOnMainLooper = Looper.myLooper() == Looper.getMainLooper()
        runOnMainLooper {
            val snapshot = synchronized(maps) { maps.toList() }
            for (map in snapshot) {
                if (alreadyOnMainLooper) {
                    if (synchronized(maps) { map !in maps }) continue
                    val loadedStyle = map.style
                    if (loadedStyle != null) {
                        applyImageToStyle(loadedStyle, id)
                    } else {
                        runOnMainLooper(forceQueue = true) {
                            attachImageSyncToMap(map, id)
                        }
                    }
                } else {
                    attachImageSyncToMap(map, id)
                }
            }
        }
    }

    private fun registerBitmap(id: String, descriptorCreator: (id: String, size: FloatArray) -> BitmapDescriptorImpl = { id, size -> BitmapDescriptorImpl(id, size) }, bitmapCreator: () -> Bitmap?): IObjectWrapper {
        val (added, size) = synchronized(bitmaps) {
            val existing = bitmaps[id]
            val bitmap = if (existing != null) {
                existing
            } else {
                val created = bitmapCreator()
                if (created == null) {
                    Log.w(TAG, "Failed to register bitmap $id, creator returned null")
                    null
                } else {
                    bitmaps[id] = created
                    created
                }
            }
            refCount[id] = (refCount[id] ?: 0) + 1
            val size = bitmap?.let { floatArrayOf(it.width.toFloat(), it.height.toFloat()) } ?: floatArrayOf(0f, 0f)
            (existing == null && bitmap != null) to size
        }

        if (added) syncImageToMaps(id)

        return ObjectWrapper.wrap(descriptorCreator(id, size))
    }

    override fun fromResource(resourceId: Int): IObjectWrapper = registerBitmap("resource-$resourceId") {
        val bitmap = BitmapFactory.decodeResource(resources, resourceId)
        if (bitmap == null) {
            try {
                Log.d(TAG, "Resource $resourceId not found in $resources (${resources?.getResourceName(resourceId)})")
            } catch (e: Resources.NotFoundException) {
                Log.d(TAG, "Resource $resourceId not found in $resources")
            }
        }
        bitmap
    }

    override fun fromAsset(assetName: String): IObjectWrapper = registerBitmap("asset-$assetName") {
        resources?.assets?.open(assetName)?.let { BitmapFactory.decodeStream(it) }
    }

    override fun fromFile(fileName: String): IObjectWrapper = registerBitmap("file-$fileName") {
        BitmapFactory.decodeFile(fileName)
    }

    override fun defaultMarker(): IObjectWrapper = registerBitmap("marker") {
        BitmapFactory.decodeResource(mapResources, R.drawable.maps_default_marker)
    }

    private fun adjustHue(cm: ColorMatrix, value: Float) {
        var value = value
        value = cleanValue(value, 180f) / 180f * Math.PI.toFloat()
        if (value == 0f) {
            return
        }
        val cosVal = Math.cos(value.toDouble()).toFloat()
        val sinVal = Math.sin(value.toDouble()).toFloat()
        val lumR = 0.213f
        val lumG = 0.715f
        val lumB = 0.072f
        val mat = floatArrayOf(lumR + cosVal * (1 - lumR) + sinVal * -lumR, lumG + cosVal * -lumG + sinVal * -lumG, lumB + cosVal * -lumB + sinVal * (1 - lumB), 0f, 0f, lumR + cosVal * -lumR + sinVal * 0.143f, lumG + cosVal * (1 - lumG) + sinVal * 0.140f, lumB + cosVal * -lumB + sinVal * -0.283f, 0f, 0f, lumR + cosVal * -lumR + sinVal * -(1 - lumR), lumG + cosVal * -lumG + sinVal * lumG, lumB + cosVal * (1 - lumB) + sinVal * lumB, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 1f)
        cm.postConcat(ColorMatrix(mat))
    }

    private fun cleanValue(p_val: Float, p_limit: Float): Float {
        return Math.min(p_limit, Math.max(-p_limit, p_val))
    }

    override fun defaultMarkerWithHue(hue: Float): IObjectWrapper? {
        return registerBitmap("marker-${hue.toInt()}", { id, size -> ColorBitmapDescriptorImpl(id, size, hue) }) {
            val bitmap = BitmapFactory.decodeResource(mapResources, R.drawable.maps_default_marker).copy(Bitmap.Config.ARGB_8888, true)
            val paint = Paint()
            val matrix = ColorMatrix()
            val huex = hue % 360f
            adjustHue(matrix, if (huex > 180f) huex - 360f else huex)
            paint.setColorFilter(ColorMatrixColorFilter(matrix))

            val canvas = Canvas(bitmap)
            canvas.drawBitmap(bitmap, 0f, 0f, paint)
            bitmap
        }
    }

    private fun Bitmap.sha256(): String {
        val bytes = ByteArray(rowBytes * height)
        copyPixelsToBuffer(ByteBuffer.wrap(bytes))
        return MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
    }

    override fun fromBitmap(bitmap: Bitmap): IObjectWrapper = registerBitmap("bitmap-${bitmap.sha256()}") { bitmap }

    override fun fromPath(absolutePath: String): IObjectWrapper = registerBitmap("path-$absolutePath") { BitmapFactory.decodeFile(absolutePath) }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean =
        if (super.onTransact(code, data, reply, flags)) {
            true
        } else {
            Log.d(TAG, "onTransact [unknown]: $code, $data, $flags"); false
        }
}
