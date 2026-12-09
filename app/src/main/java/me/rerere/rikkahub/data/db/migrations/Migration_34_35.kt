package me.rerere.rikkahub.data.db.migrations

import android.util.Log
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import me.rerere.rikkahub.data.db.DatabaseMigrationTracker

private const val TAG = "Migration_34_35"

/**
 * 删掉媒体生成功能留下的表：生图记录 GenMediaEntity 和创作会话的三张表。
 * 功能已经整体移除，表里的数据没有读取方了。记录表引用节点表、节点表引用会话表，按依赖倒序删。
 */
val Migration_34_35 = object : Migration(34, 35) {
    override fun migrate(db: SupportSQLiteDatabase) {
        Log.i(TAG, "migrate: start migrate from 34 to 35 (drop media generation tables)")
        DatabaseMigrationTracker.onMigrationStart(34, 35)
        try {
            db.execSQL("DROP TABLE IF EXISTS `media_creation_record`")
            db.execSQL("DROP TABLE IF EXISTS `media_creation_node`")
            db.execSQL("DROP TABLE IF EXISTS `media_creation_session`")
            db.execSQL("DROP TABLE IF EXISTS `GenMediaEntity`")
            Log.i(TAG, "migrate: migrate from 34 to 35 success")
        } finally {
            DatabaseMigrationTracker.onMigrationEnd()
        }
    }
}
