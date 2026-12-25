package com.hiddenoutlier.walksync.data

import android.content.Context
import com.hiddenoutlier.walksync.core.Walk
import com.hiddenoutlier.walksync.core.WalkEvent
import com.hiddenoutlier.walksync.health.HealthWriter
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.ZoneId

/** Stores walks as they happen (so a crash loses nothing) and sends finished ones to Health Connect. */
class WalkRepo private constructor(ctx: Context) {
    private val dao = AppDb.get(ctx).walks()
    val health = HealthWriter(ctx.applicationContext)
    private val saveLock = Mutex()

    val walks = dao.observeAll()

    suspend fun recording(): WalkEntity? = dao.recording()

    suspend fun apply(e: WalkEvent) {
        when (e) {
            is WalkEvent.Started, is WalkEvent.Updated -> dao.upsert(entity(e.walk, SaveStatus.RECORDING))
            is WalkEvent.Ended -> {
                val status = if (e.walk.totals.steps > 0) SaveStatus.PENDING else SaveStatus.NO_STEPS
                dao.upsert(entity(e.walk, status))
                if (status == SaveStatus.PENDING) save(e.walk.id)
            }
        }
    }

    /** Saves one walk to Health Connect; marks it saved or failed with the reason. Safe to call again (retry). */
    suspend fun save(id: String) = saveLock.withLock {
        val w = dao.get(id) ?: return@withLock
        if (w.status == SaveStatus.RECORDING || w.status == SaveStatus.NO_STEPS) return@withLock
        try {
            if (!health.grantedAll()) throw IllegalStateException("Health Connect permission not granted")
            health.save(w)
            dao.setStatus(id, SaveStatus.SAVED, null)
        } catch (t: Throwable) {
            dao.setStatus(id, SaveStatus.FAILED, t.message ?: t.javaClass.simpleName)
        }
    }

    suspend fun retryUnsaved() = dao.unsaved().forEach { save(it.id) }

    suspend fun all() = dao.all()

    suspend fun deleteAll(alsoHealthConnect: Boolean) {
        if (alsoHealthConnect) runCatching { health.deleteWalks(dao.all().filter { it.status == SaveStatus.SAVED }.map { it.id }) }
        dao.deleteAll()
    }

    private fun entity(w: Walk, status: SaveStatus): WalkEntity {
        val rules = ZoneId.systemDefault().rules
        return WalkEntity.from(w, status,
            rules.getOffset(Instant.ofEpochMilli(w.startMs)).totalSeconds,
            rules.getOffset(Instant.ofEpochMilli(w.endMs)).totalSeconds)
    }

    companion object {
        @Volatile private var instance: WalkRepo? = null
        fun get(ctx: Context) = instance ?: synchronized(this) { instance ?: WalkRepo(ctx.applicationContext).also { instance = it } }
    }
}
