/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.people

import android.content.ContentProviderClient
import android.content.ContentValues
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.StructuredName

/** Read-only reconstruction from mapped inputs, never from the values being verified. */
internal class ContactProviderNormalization(private val provider: ContentProviderClient) {
    fun reconstruct(mime: String?, values: ContentValues): ContentValues? = when (mime) {
        StructuredName.CONTENT_ITEM_TYPE -> name(values)
        else -> null // Phone.NORMALIZED_NUMBER is provider-derived and ignored by ContactFieldMapper.losslessImport.
    }

    private fun name(values: ContentValues): ContentValues? {
        // LineageOS lineage-23.0 ContactsProvider2.completeName invokes the same
        // fixStructuredNameComponents as insertion, without touching the database.
        // Do not submit existing display/style values omitted by the mapper.
        val uri = ContactsContract.AUTHORITY_URI.buildUpon().appendPath("complete_name")
        for (column in (1..9).map { "data$it" }) values.getAsString(column)?.let { uri.appendQueryParameter(column, it) }
        return try {
            provider.query(uri.build(), (1..11).map { "data$it" }.toTypedArray(), null, null, null)?.use {
                ContactFieldMapper.readRows(it).singleOrNull()
            }
        } catch (error: IllegalArgumentException) { null } // A different provider may not implement completion.
        catch (error: UnsupportedOperationException) { null }
    }
}
