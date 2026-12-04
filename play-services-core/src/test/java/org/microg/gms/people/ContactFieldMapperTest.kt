/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.people

import android.app.Application
import android.content.ContentValues
import android.provider.ContactsContract.CommonDataKinds.Im
import android.provider.ContactsContract.CommonDataKinds.Organization
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.Data
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [28])
class ContactFieldMapperTest {
    private fun row(mime: String, vararg values: Pair<String, Any>) = ContentValues().apply {
        put(Data.MIMETYPE, mime)
        for ((column, value) in values) when (value) {
            is Int -> put(column, value)
            is String -> put(column, value)
            else -> error(column)
        }
    }
    private fun items(row: ContentValues, field: String) = JSONArray(ContactFieldMapper.fields(listOf(row)).getValue(field))

    @Test fun itemsWithoutAValueProjectToNothingAndLoseNothing() {
        for (spec in ContactFieldMapper.specs) {
            val described = row(spec.mime, *listOfNotNull(spec.typeColumn?.let { it to (spec.types["other"] ?: 0) },
                spec.labelColumn?.let { it to "" }, Data.IS_PRIMARY to 1).toTypedArray())
            assertEquals(spec.field, 0, items(described, spec.field).length())
            assertTrue(spec.field, ContactFieldMapper.losslessImport(described))
        }
        // The shape phone transfers write for a contact without a company now equals a contact without organizations.
        val name = row(StructuredName.CONTENT_ITEM_TYPE, StructuredName.GIVEN_NAME to "Synthetic")
        val organization = row(Organization.CONTENT_ITEM_TYPE, Organization.TYPE to Organization.TYPE_OTHER)
        assertEquals(ContactFieldMapper.fields(listOf(name)), ContactFieldMapper.fields(listOf(name, organization)))
        assertEquals(0, items(row(Im.CONTENT_ITEM_TYPE, Im.PROTOCOL to Im.PROTOCOL_SKYPE), "imClients").length())
        assertTrue(ContactFieldMapper.losslessImport(row(Im.CONTENT_ITEM_TYPE, Im.PROTOCOL to Im.PROTOCOL_CUSTOM, Im.CUSTOM_PROTOCOL to "Other")))
        assertTrue(ContactFieldMapper.losslessImport(row(Organization.CONTENT_ITEM_TYPE, Organization.TYPE to Organization.TYPE_CUSTOM,
            Organization.LABEL to "Board", Data.IS_SUPER_PRIMARY to 1)))
    }

    @Test fun everySingleValueStillProjects() {
        for (spec in ContactFieldMapper.specs) for ((key, column) in spec.columns) {
            val single = row(spec.mime, column to "x")
            val projected = items(single, spec.field)
            assertEquals("${spec.field}.$key", 1, projected.length())
            assertEquals("${spec.field}.$key", "x", projected.getJSONObject(0).getString(key))
            assertTrue("${spec.field}.$key", ContactFieldMapper.losslessImport(single))
        }
        assertEquals("Display only", items(row(StructuredName.CONTENT_ITEM_TYPE, StructuredName.DISPLAY_NAME to "Display only"), "names")
            .getJSONObject(0).getString("unstructuredName"))
    }

    @Test fun anItemWithoutAValueButOtherDataIsStillLossy() {
        assertFalse(ContactFieldMapper.losslessImport(row(Organization.CONTENT_ITEM_TYPE, Organization.TYPE to Organization.TYPE_OTHER,
            Organization.OFFICE_LOCATION to "Floor 4")))
        assertFalse(ContactFieldMapper.losslessImport(row(Organization.CONTENT_ITEM_TYPE, Data.SYNC1 to "another app")))
        assertFalse(ContactFieldMapper.losslessImport(row(Phone.CONTENT_ITEM_TYPE, Phone.TYPE to Phone.TYPE_MOBILE, Data.DATA14 to "unmapped")))
    }

    @Test fun derivedNormalizedNumberNeverMakesAPhoneLossy() {
        val phone = row(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to "0491 570 156", Phone.TYPE to Phone.TYPE_MOBILE)
        for (normalized in listOf("+61491570156", "+44491570156", "0491570156")) {
            assertTrue(normalized, ContactFieldMapper.losslessImport(ContentValues(phone).apply { put(Phone.NORMALIZED_NUMBER, normalized) }))
        }
        // Every other value still has to survive.
        assertFalse(ContactFieldMapper.losslessImport(ContentValues(phone).apply {
            put(Phone.NORMALIZED_NUMBER, "+61491570156"); put(Phone.TYPE, Phone.TYPE_CAR)
        }))
    }
}
