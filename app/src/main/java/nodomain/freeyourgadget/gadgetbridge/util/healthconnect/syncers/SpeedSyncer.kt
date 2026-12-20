/*  Copyright (C) 2026

    This file is part of Gadgetbridge.

    Gadgetbridge is free software: you can redistribute it and/or modify
    it under the terms of the GNU Affero General Public License as published
    by the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    Gadgetbridge is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU Affero General Public License for more details.

    You should have received a copy of the GNU Affero General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>. */
package nodomain.freeyourgadget.gadgetbridge.util.healthconnect.syncers

import androidx.health.connect.client.records.SpeedRecord
import androidx.health.connect.client.units.Velocity
import nodomain.freeyourgadget.gadgetbridge.model.ActivitySample
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import kotlin.reflect.KClass

/**
 * Writes one SpeedRecord per minute with the average speed derived from the
 * samples' distance deltas, isomorphic to [StepsSyncer]: same minute
 * bucketing, same deterministic clientRecordId ("gb-speed-...") so re-emitted
 * windows upsert instead of duplicating.
 */
internal object SpeedSyncer : AbstractActivitySampleSyncer<SpeedRecord>() {
    override val logger: Logger = LoggerFactory.getLogger(SpeedSyncer::class.java)
    override val recordClass: KClass<SpeedRecord> = SpeedRecord::class

    /** Walking ~1.4 m/s, running ~3-5 m/s; anything beyond is bad data. */
    private const val MAX_SPEED_MPS = 10.0

    override fun convertMinute(
        endTs: Instant,
        minuteSamples: List<ActivitySample>,
        offset: ZoneOffset,
        metadata: androidx.health.connect.client.records.metadata.Metadata,
        deviceName: String,
        version: Long
    ): SpeedRecord? {
        val distanceMeters = minuteSamples.sumOf { if (it.distanceCm > 0) it.distanceCm else 0 } / 100.0
        if (distanceMeters <= 0.0) {
            return null
        }

        val speedMps = distanceMeters / 60.0
        if (speedMps > MAX_SPEED_MPS) {
            logger.skipOutOfRange(deviceName, "Speed", "$speedMps m/s", "<= 10 m/s per record")
            return null
        }

        val startTs = endTs.minus(1, ChronoUnit.MINUTES)

        // HC SDK 1.1.0: Sample(time, velocity) — the time marks the minute start.
        return SpeedRecord(
            startTs,
            offset,
            endTs,
            offset,
            listOf(SpeedRecord.Sample(startTs, Velocity.metersPerSecond(speedMps))),
            clientRecordMetadata(metadata, "speed", endTs.epochSecond, version)
        )
    }
}
