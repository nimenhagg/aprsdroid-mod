package org.aprsdroid.app

import org.aprsdroid.app.data.local.legacyMigrations
import org.junit.Assert.assertEquals
import org.junit.Test

class StorageDatabaseMigrationPlanTest {
    @Test
    fun eachSupportedVersionGoesDirectlyToV8() {
        val paths = legacyMigrations { Long.MAX_VALUE }.map { it.startVersion to it.endVersion }
        assertEquals((1..7).map { it to 8 }, paths)
    }
}
