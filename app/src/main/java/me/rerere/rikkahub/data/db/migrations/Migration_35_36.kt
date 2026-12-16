package me.rerere.rikkahub.data.db.migrations

import android.util.Log
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import me.rerere.rikkahub.data.db.DatabaseMigrationTracker

private const val TAG = "Migration_35_36"

val Migration_35_36 = object : Migration(35, 36) {
    override fun migrate(db: SupportSQLiteDatabase) {
        Log.i(TAG, "migrate: start migrate from 35 to 36 (drop memory tables)")
        DatabaseMigrationTracker.onMigrationStart(35, 36)
        try {
            db.execSQL("DROP TABLE IF EXISTS `memory_file`")
            db.execSQL("DROP TABLE IF EXISTS `memory_consolidation`")
            db.execSQL("DROP TABLE IF EXISTS `MemoryEntity`")
            Log.i(TAG, "migrate: migrate from 35 to 36 success")
        } finally {
            DatabaseMigrationTracker.onMigrationEnd()
        }
    }
}
