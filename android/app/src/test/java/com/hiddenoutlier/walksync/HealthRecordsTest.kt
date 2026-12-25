package com.hiddenoutlier.walksync

import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.StepsRecord
import com.hiddenoutlier.walksync.core.RecordIds
import com.hiddenoutlier.walksync.data.SaveStatus
import com.hiddenoutlier.walksync.data.WalkEntity
import com.hiddenoutlier.walksync.health.HealthWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthRecordsTest {
    private val walk = WalkEntity("abc", 1_766_600_000_000L, 1_766_600_278_000L, -28800, -28800,
        0, 0, 0, 488, 300, 278, SaveStatus.PENDING)

    /** Mimics Health Connect: one record per (app, client record ID); writing an existing ID replaces it. */
    private class FakeHealthConnect {
        val store = linkedMapOf<String, Record>()
        var failNext = false
        fun insert(records: List<Record>) {
            if (failNext) { failNext = false; throw IllegalStateException("Health Connect busy") }
            records.forEach { store[it.metadata.clientRecordId!!] = it }
        }
    }

    @Test fun recordsHaveStableIdsAndCorrectValues() {
        val r = HealthWriter.records(walk)
        assertEquals(RecordIds.all("abc"), r.map { it.metadata.clientRecordId })
        val steps = r.filterIsInstance<StepsRecord>().single()
        assertEquals(488L, steps.count)
        assertEquals(-28800, steps.startZoneOffset!!.totalSeconds)
        assertEquals(300.0, r.filterIsInstance<DistanceRecord>().single().distance.inMeters, 0.0)
        assertEquals(ExerciseSessionRecord.EXERCISE_TYPE_WALKING, r.filterIsInstance<ExerciseSessionRecord>().single().exerciseType)
        assertEquals(HealthWriter.records(walk).map { it.metadata.clientRecordId }, r.map { it.metadata.clientRecordId })
    }

    @Test fun retryingAFailedSaveCreatesNoDuplicates() {
        val hc = FakeHealthConnect()
        hc.failNext = true
        runCatching { hc.insert(HealthWriter.records(walk)) } // first attempt fails
        hc.insert(HealthWriter.records(walk))                 // retry
        hc.insert(HealthWriter.records(walk))                 // a second retry by mistake
        assertEquals(3, hc.store.size)
        assertEquals(488L, hc.store.values.filterIsInstance<StepsRecord>().sumOf { it.count })
    }

    @Test fun noCaloriesAreWritten() {
        assertTrue(HealthWriter.records(walk).none { it.javaClass.simpleName.contains("Calories") })
    }
}
