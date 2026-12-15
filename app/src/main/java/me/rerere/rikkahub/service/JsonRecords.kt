package me.rerere.rikkahub.service

import android.util.Log
import kotlinx.serialization.KSerializer
import me.rerere.rikkahub.utils.JsonInstant
import java.io.File
import java.io.IOException

private const val TAG = "JsonRecords"

/** 应用被杀后还要接着处理的事，每条存成 [dir]/<id>.json，读不出来的跳过。都是阻塞 IO */
internal class JsonRecords<T>(
    private val dir: File,
    private val serializer: KSerializer<T>,
    private val idOf: (T) -> String,
) {
    private fun fileOf(id: String) = dir.resolve("$id.json")

    fun load(): List<T> =
        dir.listFiles { file -> file.name.endsWith(".json") }.orEmpty().mapNotNull { file ->
            runCatching { JsonInstant.decodeFromString(serializer, file.readText()) }
                .onFailure { Log.w(TAG, "Failed to read ${file.path}", it) }
                .getOrNull()
        }

    fun save(record: T) {
        dir.mkdirs()
        // 先写临时文件再改名，写到一半被杀不会留下损坏的记录
        val target = fileOf(idOf(record))
        val tmp = dir.resolve("${target.name}.tmp")
        tmp.writeText(JsonInstant.encodeToString(serializer, record))
        if (!tmp.renameTo(target)) throw IOException("Failed to save ${target.path}")
    }

    fun delete(id: String) {
        fileOf(id).delete()
    }
}
