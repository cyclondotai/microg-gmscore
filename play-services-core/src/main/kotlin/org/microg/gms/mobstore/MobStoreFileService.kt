/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.mobstore

import android.content.Context
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.util.Log
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.Feature
import com.google.android.gms.common.api.ApiMetadata
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import com.google.android.gms.mobstore.DeleteFileRequest
import com.google.android.gms.mobstore.IMobStoreFileCallbacks
import com.google.android.gms.mobstore.IMobStoreFileService
import com.google.android.gms.mobstore.OpenFileDescriptorRequest
import com.google.android.gms.mobstore.OpenFileDescriptorResponse
import com.google.android.gms.mobstore.RenameRequest
import org.microg.gms.BaseService
import org.microg.gms.common.GmsService
import org.microg.gms.common.PackageUtils
import java.io.FileNotFoundException

private const val TAG = "MobStoreFileService"

// Matches stock GMS 26.11.36 MobStore features (cfdc.java).
internal val MOBSTORE_FEATURES: Array<Feature>
    get() = arrayOf(
        Feature("mdd_download_right_now", 1L),
        Feature("mdd_delayed_download", 1L),
        Feature("mobstore_write_api", 1L),
        Feature("mobstore_rename", 1L),
        Feature("icing_get_document", 1L)
    )

/**
 * GMS MobStore file service (`com.google.android.mobstore.service.START`, service ID 160).
 *
 * Serves read-only (and allowlisted write/delete/rename) ParcelFileDescriptors for GMS-managed
 * MobStore URIs, including OneGoogle's `/managed/mdisync/<account>/profilesync/public/` files.
 */
class MobStoreFileService : BaseService(TAG, GmsService.MOBSTORE_FILE) {
    override fun handleServiceRequest(callback: IGmsCallbacks, request: GetServiceRequest, service: GmsService) {
        val packageName = try {
            PackageUtils.getAndCheckCallingPackage(this, request.packageName)
                ?: throw SecurityException("Missing package name")
        } catch (e: SecurityException) {
            Log.w(TAG, "Rejecting MobStore bind for mismatched package ${request.packageName}", e)
            callback.onPostInitComplete(ConnectionResult.DEVELOPER_ERROR, null, null)
            return
        }
        val binder = MobStoreFileServiceImpl(
            context = applicationContext ?: this,
            packageName = packageName,
            callerUid = Binder.getCallingUid()
        )
        callback.onPostInitCompleteWithConnectionInfo(
            ConnectionResult.SUCCESS,
            binder.asBinder(),
            ConnectionInfo().apply { features = MOBSTORE_FEATURES }
        )
    }
}

internal class MobStoreFileServiceImpl(
    private val context: Context,
    private val packageName: String,
    private val callerUid: Int,
    private val isGoogleCallerProvider: (Context, String) -> Boolean = MobStoreUriResolver::isGoogleOrPlatformCaller
) : IMobStoreFileService.Stub() {

    private fun checkCallerUid() {
        val actualUid = Binder.getCallingUid()
        if (actualUid != callerUid) {
            throw SecurityException("MobStore binder belongs to uid $callerUid, not $actualUid")
        }
    }

    private fun replyMetadata(requestMetadata: ApiMetadata?): ApiMetadata =
        if (requestMetadata === ApiMetadata.SKIP) ApiMetadata.SKIP else ApiMetadata.DEFAULT

    override fun openFileDescriptor(
        callbacks: IMobStoreFileCallbacks?,
        request: OpenFileDescriptorRequest?,
        apiMetadata: ApiMetadata?
    ) {
        checkCallerUid()
        if (callbacks == null) return
        val replyMeta = replyMetadata(apiMetadata)
        val uri = request?.uri
        val mode = request?.mode ?: -1
        try {
            MobStoreUriResolver.validateUri(uri)
            val safeUri = uri!!
            val isGoogle = isGoogleCallerProvider(context, packageName)
            when (mode) {
                OpenFileDescriptorRequest.MODE_READ -> {
                    MobStoreUriResolver.assertReadAllowed(context, packageName, safeUri, isGoogle)
                }
                OpenFileDescriptorRequest.MODE_WRITE -> {
                    MobStoreUriResolver.assertWriteAllowed(context, packageName, safeUri, isGoogle)
                }
                else -> {
                    deliverOpen(
                        callbacks,
                        Status(CommonStatusCodes.DEVELOPER_ERROR, "Open Type not supported (yet): $safeUri"),
                        null,
                        replyMeta
                    )
                    return
                }
            }
            val file = MobStoreUriResolver.resolveFile(context, safeUri)
            val pfdMode = when (mode) {
                OpenFileDescriptorRequest.MODE_READ -> {
                    if (!file.exists() || file.isDirectory) {
                        deliverOpen(
                            callbacks,
                            Status(MOBSTORE_STATUS_FILE_NOT_FOUND, "File not found: $safeUri"),
                            null,
                            replyMeta
                        )
                        return
                    }
                    ParcelFileDescriptor.MODE_READ_ONLY
                }
                OpenFileDescriptorRequest.MODE_WRITE -> {
                    file.parentFile?.mkdirs()
                    ParcelFileDescriptor.MODE_WRITE_ONLY or
                        ParcelFileDescriptor.MODE_CREATE or
                        ParcelFileDescriptor.MODE_TRUNCATE
                }
                else -> return
            }
            val pfd = try {
                ParcelFileDescriptor.open(file, pfdMode)
            } catch (_: FileNotFoundException) {
                val status = if (!file.exists()) {
                    Status(MOBSTORE_STATUS_FILE_NOT_FOUND, "File not found: $safeUri")
                } else {
                    Status(CommonStatusCodes.DEVELOPER_ERROR, "Access denied to uri (fnf but exists): $safeUri")
                }
                deliverOpen(callbacks, status, null, replyMeta)
                return
            }
            val response = OpenFileDescriptorResponse(pfd)
            try {
                callbacks.onFileDescriptorOpened(Status.SUCCESS, response, replyMeta)
            } catch (e: RemoteException) {
                runCatching { pfd.close() }
                Log.w(TAG, "Client died during openFileDescriptor for $packageName", e)
            }
        } catch (e: MobStoreAccessException) {
            deliverOpen(callbacks, e.status, null, replyMeta)
        } catch (e: Exception) {
            Log.w(TAG, "openFileDescriptor failed for $packageName", e)
            deliverOpen(
                callbacks,
                Status(CommonStatusCodes.ERROR, "Unable to open file: ${e.message}"),
                null,
                replyMeta
            )
        }
    }

    override fun deleteFile(
        callbacks: IMobStoreFileCallbacks?,
        request: DeleteFileRequest?,
        apiMetadata: ApiMetadata?
    ) {
        checkCallerUid()
        if (callbacks == null) return
        val replyMeta = replyMetadata(apiMetadata)
        val uri = request?.uri
        val status = try {
            MobStoreUriResolver.validateUri(uri)
            val safeUri = uri!!
            MobStoreUriResolver.assertWriteAllowed(context, packageName, safeUri, isGoogleCallerProvider(context, packageName))
            val file = MobStoreUriResolver.resolveFile(context, safeUri)
            when {
                !file.exists() -> Status(CommonStatusCodes.DEVELOPER_ERROR, "File not found: $safeUri")
                file.isDirectory -> Status(CommonStatusCodes.DEVELOPER_ERROR, "Uri is not a file: $safeUri")
                file.delete() -> Status.SUCCESS
                else -> Status(CommonStatusCodes.ERROR, "Unable to delete file: $safeUri")
            }
        } catch (e: MobStoreAccessException) {
            e.status
        } catch (e: Exception) {
            Log.w(TAG, "deleteFile failed for $packageName", e)
            Status(CommonStatusCodes.ERROR, "Unable to delete file: ${e.message}")
        }
        try {
            callbacks.onFileDeleted(status, replyMeta)
        } catch (e: RemoteException) {
            Log.w(TAG, "Client died during deleteFile for $packageName", e)
        }
    }

    override fun rename(
        callbacks: IMobStoreFileCallbacks?,
        request: RenameRequest?,
        apiMetadata: ApiMetadata?
    ) {
        checkCallerUid()
        if (callbacks == null) return
        val replyMeta = replyMetadata(apiMetadata)
        val fromUri = request?.fromUri
        val toUri = request?.toUri
        val status = try {
            MobStoreUriResolver.validateUri(fromUri)
            MobStoreUriResolver.validateUri(toUri)
            val safeFrom = fromUri!!
            val safeTo = toUri!!
            val isGoogle = isGoogleCallerProvider(context, packageName)
            MobStoreUriResolver.assertWriteAllowed(context, packageName, safeFrom, isGoogle)
            MobStoreUriResolver.assertWriteAllowed(context, packageName, safeTo, isGoogle)
            val fromFile = MobStoreUriResolver.resolveFile(context, safeFrom)
            val toFile = MobStoreUriResolver.resolveFile(context, safeTo)
            when {
                !fromFile.exists() -> Status(MOBSTORE_STATUS_FILE_NOT_FOUND, "File not found: $safeFrom")
                fromFile.renameTo(toFile) -> Status.SUCCESS
                else -> Status(CommonStatusCodes.ERROR, "Unable to rename $safeFrom to $safeTo")
            }
        } catch (e: MobStoreAccessException) {
            e.status
        } catch (e: Exception) {
            Log.w(TAG, "rename failed for $packageName", e)
            Status(CommonStatusCodes.ERROR, "Unable to rename file: ${e.message}")
        }
        try {
            callbacks.onRenamed(status, replyMeta)
        } catch (e: RemoteException) {
            Log.w(TAG, "Client died during rename for $packageName", e)
        }
    }

    private fun deliverOpen(
        callbacks: IMobStoreFileCallbacks,
        status: Status,
        response: OpenFileDescriptorResponse?,
        apiMetadata: ApiMetadata
    ) {
        try {
            callbacks.onFileDescriptorOpened(status, response, apiMetadata)
        } catch (e: RemoteException) {
            Log.w(TAG, "Client died delivering openFileDescriptor status for $packageName", e)
        }
    }
}
