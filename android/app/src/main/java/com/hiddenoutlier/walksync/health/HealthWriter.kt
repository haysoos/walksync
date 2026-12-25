package com.hiddenoutlier.walksync.health

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Length
import com.hiddenoutlier.walksync.core.RecordIds
import com.hiddenoutlier.walksync.data.WalkEntity
import java.time.Instant
import java.time.ZoneOffset

/**
 * Writes finished walks to Health Connect. Write-only: the app asks for no read permissions.
 * Every record has a stable client record ID, so saving the same walk again updates it instead of duplicating it.
 * No calories in version 1.
 */
class HealthWriter(private val ctx: Context) {
    sealed interface Availability {
        data object Ready : Availability
        data object NeedsInstallOrUpdate : Availability
        data object NotSupported : Availability
    }

    fun availability(): Availability = when (HealthConnectClient.getSdkStatus(ctx)) {
        HealthConnectClient.SDK_AVAILABLE -> Availability.Ready
        HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> Availability.NeedsInstallOrUpdate
        else -> Availability.NotSupported
    }

    private fun client() = HealthConnectClient.getOrCreate(ctx)

    suspend fun grantedAll(): Boolean =
        availability() == Availability.Ready && client().permissionController.getGrantedPermissions().containsAll(PERMISSIONS)

    /** Saves one walk. Throws on failure (missing permission, Health Connect unavailable); the caller records it. */
    suspend fun save(w: WalkEntity) {
        client().insertRecords(records(w))
    }

    /** Removes this app's records for the given walks (used by "Delete all data"). */
    suspend fun deleteWalks(ids: List<String>) {
        if (ids.isEmpty() || availability() != Availability.Ready) return
        val c = client()
        c.deleteRecords(StepsRecord::class, emptyList(), ids.map(RecordIds::steps))
        c.deleteRecords(DistanceRecord::class, emptyList(), ids.map(RecordIds::distance))
        c.deleteRecords(ExerciseSessionRecord::class, emptyList(), ids.map(RecordIds::session))
    }

    companion object {
        /**
         * The Health Connect records for one walk: steps, distance (if any) and a walking session, each with a stable
         * client record ID. Health Connect keeps one record per client ID and app, so writing these again replaces
         * them instead of adding copies.
         */
        fun records(w: WalkEntity): List<Record> {
            require(w.steps > 0) { "No steps to save" }
            val start = Instant.ofEpochMilli(w.startMs)
            val end = Instant.ofEpochMilli(w.endMs)
            val so = ZoneOffset.ofTotalSeconds(w.startOffsetS)
            val eo = ZoneOffset.ofTotalSeconds(w.endOffsetS)
            return buildList {
                add(StepsRecord(start, so, end, eo, w.steps.toLong(), meta(RecordIds.steps(w.id))))
                if (w.distanceM > 0) add(DistanceRecord(start, so, end, eo, Length.meters(w.distanceM.toDouble()), meta(RecordIds.distance(w.id))))
                add(ExerciseSessionRecord(start, so, end, eo, meta(RecordIds.session(w.id)),
                    ExerciseSessionRecord.EXERCISE_TYPE_WALKING, "Treadmill walk", null))
            }
        }

        // Version 1 of each record; bump it if a record's content ever has to be corrected, so the update wins.
        private fun meta(clientId: String) = Metadata.autoRecorded(DEVICE, clientId, 1L)

        val PERMISSIONS = setOf(
            HealthPermission.getWritePermission(StepsRecord::class),
            HealthPermission.getWritePermission(DistanceRecord::class),
            HealthPermission.getWritePermission(ExerciseSessionRecord::class),
        )
        // Health Connect has no treadmill device type.
        private val DEVICE = Device(Device.TYPE_UNKNOWN, "KingSmith", "WalkingPad")
    }
}
