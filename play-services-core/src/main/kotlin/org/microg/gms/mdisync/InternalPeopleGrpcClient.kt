/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.mdisync

import android.accounts.Account
import android.content.Context
import android.util.Log
import com.google.android.gms.common.api.CommonStatusCodes
import com.squareup.wire.GrpcClient
import com.squareup.wire.GrpcException
import com.squareup.wire.GrpcStatus
import okhttp3.OkHttpClient
import okhttp3.Protocol
import org.microg.gms.auth.AuthManager
import org.microg.gms.common.Constants
import org.microg.gms.common.NotOkayException
import org.microg.gms.mdisync.proto.InternalPeopleServiceClient
import org.microg.gms.mdisync.proto.MdiClientVersion
import org.microg.gms.mdisync.proto.MdiExtensionSet
import org.microg.gms.mdisync.proto.MdiFieldMask
import org.microg.gms.mdisync.proto.MdiGetPeopleRequest
import org.microg.gms.mdisync.proto.MdiGetPeopleResponse
import org.microg.gms.mdisync.proto.MdiMergedPersonSourceOptions
import org.microg.gms.mdisync.proto.MdiPhotoOptions
import org.microg.gms.mdisync.proto.MdiRequestMask
import org.microg.gms.mdisync.proto.MdiUpdatePersonPhotoRequest
import org.microg.gms.mdisync.proto.MdiUpdatePersonPhotoResponse
import org.microg.gms.mdisync.proto.MdiUpdatePersonRequest
import org.microg.gms.mdisync.proto.MdiUpdatePersonResponse
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val TAG = "MdiPeopleGrpc"

private const val PEOPLE_GRPC_BASE_URL = "https://people-pa.googleapis.com"
private const val SCOPE_PEOPLE_READONLY = "oauth2:https://www.googleapis.com/auth/peopleapi.readonly"
private const val SCOPE_PEOPLE_READWRITE = "oauth2:https://www.googleapis.com/auth/peopleapi.readwrite"
private const val GRPC_TIMEOUT_SECONDS = 15L
private const val GRPC_UPLOAD_TIMEOUT_SECONDS = 30L

// Stock GMS ibps container enum values used by dcgo.java: ACCOUNT(5), DOMAIN_PROFILE(7), PROFILE(1).
private val STOCK_CONTAINERS = listOf(5, 7, 1)

// Stock GMS dcgo.java field mask plus age_range so Person field 50 is populated when available.
private val STOCK_INCLUDE_FIELDS = listOf(
    "person.email",
    "person.name",
    "person.photo",
    "person.read_only_profile_info",
    "person.age_range"
)

internal interface MdiPeopleRpcClient {
    @Throws(MdiSyncException::class)
    fun getPeopleMe(context: Context, account: Account): MdiGetPeopleResponse

    @Throws(MdiSyncException::class)
    fun updatePerson(context: Context, account: Account, requestBytes: ByteArray): MdiUpdatePersonResponse

    @Throws(MdiSyncException::class)
    fun updatePersonPhoto(context: Context, account: Account, requestBytes: ByteArray): MdiUpdatePersonPhotoResponse
}

/**
 * gRPC client for `google.internal.people.v2.InternalPeopleService` on `people-pa.googleapis.com`,
 * matching stock GMS 26.11.36 (`dcgo` / `gbtz.c`, `gbtz.f`, `gbtz.g`).
 */
internal object InternalPeopleGrpcClient : MdiPeopleRpcClient {
    private val sharedOkHttp: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectTimeout(GRPC_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(GRPC_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(GRPC_UPLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Matches stock GMS 26.11.36 `dcgo.a()` base `GetPeopleRequest` embedded into `GetPeople`,
     * `UpdatePersonRequest` (field 13), and `UpdatePersonPhotoRequest` (field 10).
     */
    internal fun baseGetPeopleRequest(): MdiGetPeopleRequest = MdiGetPeopleRequest(
        request_mask = MdiRequestMask(
            include_field = MdiFieldMask(paths = STOCK_INCLUDE_FIELDS),
            include_container = STOCK_CONTAINERS
        ),
        merged_person_source_options = MdiMergedPersonSourceOptions(
            client_version = MdiClientVersion(
                client_type = "profile-sync-client",
                client_agent = "1"
            )
        ),
        extension_set = MdiExtensionSet(
            photo_options = MdiPhotoOptions(private_photo_url_format = 2) // EMBEDDED_CREDENTIAL
        )
    )

    internal fun enrichUpdatePersonRequest(requestBytes: ByteArray): MdiUpdatePersonRequest {
        val parsed = try {
            MdiUpdatePersonRequest.ADAPTER.decode(requestBytes)
        } catch (e: IOException) {
            throw MdiSyncException(MDI_STATUS_MALFORMED_REQUEST, "Given request is malformed!", e)
        }
        // Wire preserves unknownFields on copy(), matching stock GMS gbtz.f (skip_get_people=false, base get_people_request).
        return parsed.copy(
            skip_get_people = false,
            get_people_request = baseGetPeopleRequest()
        )
    }

    internal fun enrichUpdatePersonPhotoRequest(requestBytes: ByteArray): MdiUpdatePersonPhotoRequest {
        val parsed = try {
            MdiUpdatePersonPhotoRequest.ADAPTER.decode(requestBytes)
        } catch (e: IOException) {
            throw MdiSyncException(MDI_STATUS_MALFORMED_REQUEST, "Given request is malformed!", e)
        }
        // Wire preserves unknownFields on copy(), matching stock GMS gbtz.g (skip_get_people=false, base get_people_request).
        return parsed.copy(
            skip_get_people = false,
            get_people_request = baseGetPeopleRequest()
        )
    }

    @Throws(MdiSyncException::class)
    override fun getPeopleMe(context: Context, account: Account): MdiGetPeopleResponse {
        val request = baseGetPeopleRequest().copy(person_id = listOf("me"))
        return executeWithAuthRetry(context, account, SCOPE_PEOPLE_READONLY) { client ->
            client.GetPeople().executeBlocking(request)
        }
    }

    @Throws(MdiSyncException::class)
    override fun updatePerson(context: Context, account: Account, requestBytes: ByteArray): MdiUpdatePersonResponse {
        val enriched = enrichUpdatePersonRequest(requestBytes)
        return executeWithAuthRetry(context, account, SCOPE_PEOPLE_READWRITE) { client ->
            client.UpdatePerson().executeBlocking(enriched)
        }
    }

    @Throws(MdiSyncException::class)
    override fun updatePersonPhoto(context: Context, account: Account, requestBytes: ByteArray): MdiUpdatePersonPhotoResponse {
        val enriched = enrichUpdatePersonPhotoRequest(requestBytes)
        return executeWithAuthRetry(context, account, SCOPE_PEOPLE_READWRITE) { client ->
            client.UpdatePersonPhoto().executeBlocking(enriched)
        }
    }

    private fun <T> executeWithAuthRetry(
        context: Context,
        account: Account,
        scope: String,
        call: (InternalPeopleServiceClient) -> T
    ): T {
        val firstToken = requestToken(context, account, scope, forceRefresh = false)
        return try {
            call(createClient(firstToken))
        } catch (e: GrpcException) {
            if (e.grpcStatus == GrpcStatus.UNAUTHENTICATED) {
                Log.d(TAG, "People gRPC returned UNAUTHENTICATED, refreshing OAuth token once")
                AuthManager(context, account.name, Constants.GMS_PACKAGE_NAME, scope).invalidateAuthToken()
                val refreshedToken = requestToken(context, account, scope, forceRefresh = true)
                try {
                    call(createClient(refreshedToken))
                } catch (retryError: Throwable) {
                    throw mapRpcFailure(retryError)
                }
            } else {
                throw mapRpcFailure(e)
            }
        } catch (t: Throwable) {
            throw mapRpcFailure(t)
        }
    }

    private fun requestToken(
        context: Context,
        account: Account,
        scope: String,
        forceRefresh: Boolean
    ): String {
        val authManager = AuthManager(context, account.name, Constants.GMS_PACKAGE_NAME, scope)
        authManager.setPermitted(true)
        var token = if (forceRefresh) null else authManager.getAuthToken()
        if (token.isNullOrEmpty()) {
            try {
                token = authManager.requestAuth(false).auth
            } catch (e: NotOkayException) {
                if (e.httpStatus >= 500 || e.httpStatus == 429) {
                    throw MdiSyncException(CommonStatusCodes.NETWORK_ERROR, "Sync failed with a network error!", e)
                }
                throw MdiSyncException(MDI_STATUS_AUTH_ERROR, "Sync failed with an authentication error!", e)
            } catch (e: IOException) {
                throw MdiSyncException(CommonStatusCodes.NETWORK_ERROR, "Sync failed with a network error!", e)
            }
        }
        if (token.isNullOrEmpty()) {
            throw MdiSyncException(MDI_STATUS_AUTH_ERROR, "Sync failed with an authentication error!")
        }
        return token
    }

    private fun createClient(oauthToken: String): InternalPeopleServiceClient {
        val authedHttp = sharedOkHttp.newBuilder()
            .addInterceptor { chain ->
                val req = chain.request().newBuilder()
                    .header("authorization", "Bearer $oauthToken")
                    .removeHeader("grpc-trace-bin")
                    .build()
                chain.proceed(req)
            }
            .build()
        val grpcClient = GrpcClient.Builder()
            .client(authedHttp)
            .baseUrl(PEOPLE_GRPC_BASE_URL)
            .minMessageToCompress(Long.MAX_VALUE)
            .build()
        return grpcClient.create(InternalPeopleServiceClient::class)
    }

    internal fun mapRpcFailure(t: Throwable): MdiSyncException {
        if (t is MdiSyncException) return t
        if (t is GrpcException) {
            return when (t.grpcStatus) {
                GrpcStatus.UNAUTHENTICATED, GrpcStatus.PERMISSION_DENIED ->
                    MdiSyncException(MDI_STATUS_AUTH_ERROR, "Sync failed with an authentication error!", t)
                GrpcStatus.INVALID_ARGUMENT ->
                    MdiSyncException(MDI_STATUS_MALFORMED_REQUEST, "Given request is malformed!", t)
                GrpcStatus.FAILED_PRECONDITION ->
                    MdiSyncException(MDI_STATUS_PRECONDITION_FAILED, "Sync was rejected by the server due to a failing precondition!", t)
                GrpcStatus.UNAVAILABLE, GrpcStatus.DEADLINE_EXCEEDED, GrpcStatus.RESOURCE_EXHAUSTED ->
                    MdiSyncException(CommonStatusCodes.NETWORK_ERROR, "Sync failed with a network error!", t)
                GrpcStatus.CANCELLED ->
                    MdiSyncException(CommonStatusCodes.INTERRUPTED, "Sync was interrupted!", t)
                else ->
                    MdiSyncException(CommonStatusCodes.INTERNAL_ERROR, "Sync failed with an internal error!", t)
            }
        }
        if (t is IOException) {
            return MdiSyncException(CommonStatusCodes.NETWORK_ERROR, "Sync failed with a network error!", t)
        }
        return MdiSyncException(CommonStatusCodes.INTERNAL_ERROR, "Sync failed with an internal error!", t)
    }
}
