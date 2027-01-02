package org.aprsdroid.app.data.local

import androidx.room3.Database
import androidx.room3.RoomDatabase

@Database(
    entities = [PostRow::class, StationRow::class, PositionRow::class, MessageRow::class],
    version = 8,
    exportSchema = true,
)
abstract class AprsDatabase : RoomDatabase() {
    abstract fun posts(): PostDao
    abstract fun stations(): StationDao
    abstract fun positions(): PositionDao
    abstract fun messages(): MessageDao
}
