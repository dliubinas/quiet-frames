package com.cy01.data.db

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import java.util.concurrent.atomic.AtomicLong

/**
 * An in-memory, zero-dependency fake implementation of [UtteranceDao].
 *
 * Allows controllers, viewmodels, and higher-level tests in `:app` and other modules
 * to exercise transcription storage and search without spinning up Room or SQLite.
 */
class FakeUtteranceDao : UtteranceDao() {

    private val nextId = AtomicLong(1L)
    private val _entities = MutableStateFlow<List<UtteranceEntity>>(emptyList())
    val entities: Flow<List<UtteranceEntity>> = _entities.asStateFlow()

    override suspend fun insert(entity: UtteranceEntity): Long {
        val id = if (entity.id == 0L) nextId.getAndIncrement() else entity.id
        val stored = entity.copy(id = id)
        _entities.value = listOf(stored) + _entities.value
        return id
    }

    override suspend fun update(entity: UtteranceEntity) {
        _entities.value = _entities.value.map { if (it.id == entity.id) entity else it }
    }

    override suspend fun delete(entity: UtteranceEntity) {
        _entities.value = _entities.value.filterNot { it.id == entity.id }
    }

    override suspend fun getById(id: Long): UtteranceEntity? =
        _entities.value.firstOrNull { it.id == id }

    override fun observeAll(): Flow<List<UtteranceEntity>> = entities

    override fun search(query: String): Flow<List<UtteranceEntity>> {
        // Simple token-based matching for fake testing
        val searchTokens = query.replace("*", "").trim().lowercase()
            .split(Regex("\\s+")).filter { it.isNotBlank() }
        return _entities.map { list ->
            if (searchTokens.isEmpty()) {
                emptyList()
            } else {
                list.filter { entity ->
                    val textLower = entity.text.lowercase()
                    searchTokens.all { token -> textLower.contains(token) }
                }
            }
        }
    }

    override fun searchSanitized(rawQuery: String): Flow<List<UtteranceEntity>> {
        val sanitized = sanitizeFtsQuery(rawQuery)
        if (sanitized.isBlank()) return kotlinx.coroutines.flow.flowOf(emptyList())
        return search(sanitized)
    }

    override suspend fun countSentToCloud(residency: String): Int =
        _entities.value.count { it.residency == residency && it.sentToCloud }

    // Unused protected Room methods
    override suspend fun insertUtteranceRow(entity: UtteranceEntity): Long = entity.id
    override suspend fun insertFtsRow(entity: UtteranceFtsEntity) {}
    override suspend fun updateUtteranceRow(entity: UtteranceEntity) {}
    override suspend fun updateFtsRow(id: Long, text: String) {}
    override suspend fun deleteUtteranceRow(entity: UtteranceEntity) {}
    override suspend fun deleteFtsRow(id: Long) {}
}
