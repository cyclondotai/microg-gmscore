/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.test.adshield

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import com.google.android.gms.common.internal.safeparcel.SafeParcelReader as Reader
import com.google.android.gms.common.internal.safeparcel.SafeParcelWriter as Writer
import com.google.crypto.tink.shaded.protobuf.CodedInputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

internal inline fun <T> IBinder.request(code: Int, write: Parcel.() -> Unit, read: Parcel.() -> T): T {
    val data = Parcel.obtain()
    val reply = Parcel.obtain()
    try {
        data.writeInterfaceToken(checkNotNull(interfaceDescriptor))
        data.write()
        check(transact(code, data, reply, 0))
        reply.readException()
        return reply.read()
    } finally {
        data.recycle()
        reply.recycle()
    }
}

private fun Parcel.writeObject(fields: Parcel.() -> Unit) {
    writeInt(1)
    val start = Writer.beginObjectHeader(this)
    fields()
    Writer.finishObjectHeader(this, start)
}

private fun Parcel.readObject(field: (Int, Int) -> Boolean) {
    check(readInt() != 0)
    val end = Reader.validateObjectHeader(this)
    while (dataPosition() < end) {
        val header = Reader.readHeader(this)
        if (!field(Reader.getFieldId(header), header)) Reader.skipUnknownField(this, header)
    }
    Reader.ensureAtEnd(this, end)
}

private fun Context.serviceIntent(action: String, local: Boolean): Intent {
    // Stock App Set is served by a dynamic Chimera component on newer builds.
    if (!local && action == APP_SET) {
        val args = Bundle().apply { putString("serviceActionBundleKey", action) }
        val response = contentResolver.call(Uri.parse("content://$GMS.chimera"), "serviceIntentCall", null, args)
        response?.getParcelable("serviceResponseIntentKey", Intent::class.java)?.let { return it }
    }
    return Intent(action).setPackage(GMS)
}

private fun <T> Context.withService(action: String, id: Int, local: Boolean, query: (IBinder) -> T): T {
    val broker = CompletableFuture<IBinder>()
    val service = CompletableFuture<IBinder>()
    val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (name.packageName == (if (local) packageName else GMS)) broker.complete(binder)
            else broker.completeExceptionally(IllegalStateException("Unexpected service"))
        }
        override fun onServiceDisconnected(name: ComponentName) = Unit
    }
    check(bindService(serviceIntent(action, local), connection, Context.BIND_AUTO_CREATE))
    try {
        val callback = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code != 1 && code != 3) return super.onTransact(code, data, reply, flags)
                data.enforceInterface("$GMS.common.internal.IGmsCallbacks")
                val status = data.readInt()
                val binder = data.readStrongBinder()
                if (status == 0 && binder != null) service.complete(binder)
                else service.completeExceptionally(IllegalStateException("Broker status $status"))
                reply?.writeNoException()
                return true
            }
        }
        val remote = broker.get(15, TimeUnit.SECONDS)
        check(remote.interfaceDescriptor == "$GMS.common.internal.IGmsServiceBroker")
        remote.request(46, {
            writeStrongBinder(callback)
            writeObject {
                Writer.writeInt(this, 1, 6)
                Writer.writeInt(this, 2, id)
                Writer.writeInt(this, 3, 12451000)
                Writer.writeString(this, 4, packageName, false)
                Writer.writeInt(this, 12, 1)
            }
        }, {})
        return query(service.get(15, TimeUnit.SECONDS))
    } finally {
        unbindService(connection)
    }
}

private fun appSet(service: IBinder): Pair<String, Int> {
    check(service.interfaceDescriptor == "$GMS.appset.internal.IAppSetService")
    val value = CompletableFuture<Pair<String, Int>>()
    val callback = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != 1) return super.onTransact(code, data, reply, flags)
            data.enforceInterface("$GMS.appset.internal.IAppSetIdCallback")
            var status = -1
            var scope = 0
            var id: String? = null
            data.readObject { field, header ->
                if (field == 1) status = Reader.readInt(data, header)
                field == 1
            }
            if (status == 0) data.readObject { field, header ->
                when (field) {
                    1 -> id = Reader.createString(data, header)
                    2 -> scope = Reader.readInt(data, header)
                }
                field == 1 || field == 2
            }
            if (id.isNullOrBlank() || scope !in 1..2) value.completeExceptionally(IllegalStateException("App Set status $status"))
            else value.complete(checkNotNull(id) to scope)
            reply?.writeNoException()
            return true
        }
    }
    service.request(1, {
        writeObject {}
        writeStrongBinder(callback)
    }, {})
    return value.get(15, TimeUnit.SECONDS)
}

private fun Context.gass(service: IBinder, result: Bundle) {
    check(service.interfaceDescriptor == "$GMS.gass.internal.IGassService")
    val version = packageManager.getPackageInfo(packageName, 0).longVersionCode.toString()
    val bytes = service.request(1, {
        writeObject {
            Writer.writeInt(this, 1, 1)
            Writer.writeString(this, 2, packageName, false)
            Writer.writeString(this, 3, version, false)
        }
    }, {
        var response: ByteArray? = null
        readObject { field, header ->
            if (field == 2) response = Reader.createByteArray(this, header)
            field == 2
        }
        checkNotNull(response)
    })
    val sha = MessageDigest.getInstance("SHA-256")
    File(packageCodePath).forEachBlock(65536) { bytes, count -> sha.update(bytes, 0, count) }
    val digest = sha.digest().joinToString("") { "%02x".format(it) }
    val input = CodedInputStream.newInstance(bytes)
    while (!input.isAtEnd) {
        when (val tag = input.readTag()) {
            27 * 8 + 2 -> result.putBoolean("digestMatches", input.readString() == digest)
            58 * 8 -> result.putLong("gassVersion", input.readInt64())
            71 * 8 -> result.putBoolean("usagePresent", input.readInt64() >= 0)
            201 * 8 + 2 -> {
                val record = CodedInputStream.newInstance(input.readByteArray())
                result.putBoolean("attestationUnavailable", record.readTag() == 8 && record.readInt64() == -2L)
            }
            else -> check(input.skipField(tag))
        }
    }
    check(result.getBoolean("digestMatches") && result.getLong("gassVersion") > 0)
}

internal fun Context.probeServices(local: Boolean, result: Bundle) {
    val first = withService(APP_SET, 300, local) { service ->
        appSet(service).also { check(it == appSet(service)) }
    }
    check(first == withService(APP_SET, 300, local, ::appSet))
    result.putInt("scope", first.second)
    result.putBoolean("stableRebind", true)
    // Keep only a local verifier between publisher restarts, isolated per provider.
    val prefs = getSharedPreferences("appset", Context.MODE_PRIVATE)
    val key = if (local) "fixture" else "installed"
    val hash = MessageDigest.getInstance("SHA-256").digest(first.first.toByteArray())
        .joinToString("") { "%02x".format(it) }
    if (prefs.contains(key)) result.putBoolean("stableRestart", prefs.getString(key, null) == hash)
    check(prefs.edit().putString(key, hash).commit())
    withService(GASS, 116, local) { gass(it, result) }
}

// Give the remote creator a sibling loader with either the packaged SDK or
// only Android framework classes. No publisher Application or Activity is launched.
internal fun probeLegacy(
    remote: Context, publisher: Context, sdk: ClassLoader?, result: Bundle, samples: Int
): IBinder {
    val isolated = object : ContextWrapper(publisher) {
        override fun getApplicationContext() = this
        override fun getClassLoader(): ClassLoader = sdk ?: publisher.classLoader.parent!!
    }
    if (sdk == null) check(isolated.classLoader.getResource("play-services-pal.properties") == null)
    else check(sdk.loadClass("$GMS.internal.pal.zzfn").classLoader === sdk)
    val type = remote.classLoader.loadClass("$GMS.ads.adshield.AdShieldCreatorImpl")
    val creator = type.getConstructor().newInstance() as IBinder
    check(creator.interfaceDescriptor == "$GMS.ads.adshield.internal.IAdShieldCreator")
    val client = creator.request(2, {
        writeString("h.3.2.2/n.android.3.2.2")
        writeStrongBinder(Wrapper(isolated))
    }, { checkNotNull(readStrongBinder()) })
    check(client.interfaceDescriptor == "$GMS.ads.adshield.internal.IAdShieldClient")
    result.putBoolean("ready", client.request(18, {}, { readBoolean() }))
    result.putInt("signalType", client.request(20, {}, { readInt() }))
    val blocks = sortedMapOf<Int, Int>()
    repeat(samples) {
        val signal = client.request(12, {
            writeStrongBinder(Wrapper(isolated))
            writeByteArray(null)
        }, { readString() })
        val count = if (signal.isNullOrEmpty()) 0 else parseSignalStructure(signal).blockCount
        blocks.merge(count, 1, Int::plus)
        if (sdk != null) check(count > 0)
    }
    result.putString(if (sdk == null) "withoutSdk" else "packagedSdk", blocks.histogram())
    return client
}
