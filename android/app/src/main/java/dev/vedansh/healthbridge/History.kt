package dev.vedansh.healthbridge

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.*
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Find a source's first day without downloading every heart-rate sample. */
internal suspend fun HealthConnectClient.firstAvailableDay(
    source: String, zone: ZoneId, granted: Set<String>, now: Instant = Instant.now(),
): LocalDate? {
    require(HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY in granted) {
        "Allow history access to find the first day."
    }
    var first: Instant? = null
    val origins = setOf(DataOrigin(source))
    for (category in categories) {
        if (category.permission !in granted) continue
        val record = readRecords(ReadRecordsRequest(
            recordType = category.type, timeRangeFilter = TimeRangeFilter.between(Instant.EPOCH, now),
            dataOriginFilter = origins, ascendingOrder = true, pageSize = 1,
        )).records.firstOrNull() ?: continue
        check(record.metadata.dataOrigin.packageName == source)
        val time = when (record) {
            is SleepSessionRecord -> record.startTime
            is ExerciseSessionRecord -> record.startTime
            is HeartRateRecord -> record.startTime
            is StepsRecord -> record.startTime
            is DistanceRecord -> record.startTime
            is ActiveCaloriesBurnedRecord -> record.startTime
            is TotalCaloriesBurnedRecord -> record.startTime
            is FloorsClimbedRecord -> record.startTime
            is ElevationGainedRecord -> record.startTime
            is SpeedRecord -> record.startTime
            is PowerRecord -> record.startTime
            is NutritionRecord -> record.startTime
            is RestingHeartRateRecord -> record.time
            is HeartRateVariabilityRmssdRecord -> record.time
            is WeightRecord -> record.time
            is HeightRecord -> record.time
            is BodyFatRecord -> record.time
            is LeanBodyMassRecord -> record.time
            is BoneMassRecord -> record.time
            is BodyWaterMassRecord -> record.time
            is OxygenSaturationRecord -> record.time
            is RespiratoryRateRecord -> record.time
            is Vo2MaxRecord -> record.time
            is BodyTemperatureRecord -> record.time
            is BloodPressureRecord -> record.time
            is BasalMetabolicRateRecord -> record.time
            is BloodGlucoseRecord -> record.time
            else -> error("Missing start time for a supported record")
        }
        if (first == null || time < first) first = time
    }
    return first?.atZone(zone)?.toLocalDate()
}
