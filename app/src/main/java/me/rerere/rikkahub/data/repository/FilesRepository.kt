package me.rerere.rikkahub.data.repository

import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.dao.ManagedFileDAO
import me.rerere.rikkahub.data.db.entity.ManagedFileEntity

class FilesRepository(
    private val dao: ManagedFileDAO,
) {
    suspend fun insert(file: ManagedFileEntity): ManagedFileEntity {
        val id = dao.insert(file)
        return file.copy(id = id)
    }

    suspend fun insertAll(files: List<ManagedFileEntity>) {
        if (files.isNotEmpty()) dao.insertAll(files)
    }

    suspend fun update(file: ManagedFileEntity) {
        dao.update(file)
    }

    suspend fun getById(id: Long): ManagedFileEntity? = dao.getById(id)

    suspend fun getByPath(relativePath: String): ManagedFileEntity? = dao.getByPath(relativePath)

    fun listByFolder(folder: String): Flow<List<ManagedFileEntity>> = dao.listByFolder(folder)

    suspend fun listByFolderSnapshot(folder: String): List<ManagedFileEntity> =
        dao.listByFolderSnapshot(folder)

    suspend fun deleteById(id: Long): Int = dao.deleteById(id)

    suspend fun deleteByIds(ids: Collection<Long>): Int =
        ids.chunked(MAX_SQL_VARIABLES).sumOf { dao.deleteByIds(it) }

    suspend fun deleteByPath(relativePath: String): Int = dao.deleteByPath(relativePath)

    suspend fun deleteByPaths(relativePaths: List<String>): Int {
        return relativePaths.chunked(MAX_SQL_VARIABLES).sumOf { dao.deleteByPaths(it) }
    }

    suspend fun deleteByFolder(folder: String): Int = dao.deleteByFolder(folder)

    private companion object {
        const val MAX_SQL_VARIABLES = 500
    }
}
