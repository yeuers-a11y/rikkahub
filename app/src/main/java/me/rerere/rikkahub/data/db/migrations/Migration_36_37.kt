package me.rerere.rikkahub.data.db.migrations

import android.util.Log
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import me.rerere.rikkahub.data.db.DatabaseMigrationTracker

private const val TAG = "Migration_36_37"

/**
 * 删掉已移除的收藏功能表 `favorites`，避免无读取方的历史表继续占用空间。
 */
val Migration_36_37 = object : Migration(36, 37) {
    override fun migrate(db: SupportSQLiteDatabase) {
        Log.i(TAG, "migrate: start migrate from 36 to 37 (drop favorites table)")
        DatabaseMigrationTracker.onMigrationStart(36, 37)
        try {
            db.execSQL("DROP TABLE IF EXISTS `favorites`")
            Log.i(TAG, "migrate: migrate from 36 to 37 success")
        } finally {
            DatabaseMigrationTracker.onMigrationEnd()
        }
    }
}
