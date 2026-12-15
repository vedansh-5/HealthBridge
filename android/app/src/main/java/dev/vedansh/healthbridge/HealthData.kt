package dev.vedansh.healthbridge

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.*
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import java.time.Instant
import kotlin.reflect.KClass
import kotlinx.coroutines.CancellationException

internal data class Category(val type: KClass<out Record>, val label: String) {
    val permission = HealthPermission.getReadPermission(type)
}

internal val categories = listOf(
    Category(SleepSessionRecord::class, "Sleep"),
    Category(ExerciseSessionRecord::class, "Workouts"),
    Category(HeartRateRecord::class, "Heart rate"),
    Category(RestingHeartRateRecord::class, "Resting heart rate"),
    Category(HeartRateVariabilityRmssdRecord::class, "Heart rate variability (RMSSD)"),
    Category(StepsRecord::class, "Steps"),
    Category(DistanceRecord::class, "Distance"),
    Category(ActiveCaloriesBurnedRecord::class, "Active calories"),
    Category(TotalCaloriesBurnedRecord::class, "Total calories"),
    Category(FloorsClimbedRecord::class, "Floors climbed"),
    Category(ElevationGainedRecord::class, "Elevation gain"),
    Category(WeightRecord::class, "Weight"),
    Category(HeightRecord::class, "Height"),
    Category(BodyFatRecord::class, "Body fat"),
    Category(LeanBodyMassRecord::class, "Lean body mass"),
    Category(BoneMassRecord::class, "Bone mass"),
    Category(BodyWaterMassRecord::class, "Body water mass"),
    Category(OxygenSaturationRecord::class, "Oxygen saturation"),
    Category(RespiratoryRateRecord::class, "Respiratory rate"),
    Category(Vo2MaxRecord::class, "VO₂ max"),
    Category(BodyTemperatureRecord::class, "Body temperature"),
    Category(BloodPressureRecord::class, "Blood pressure"),
    Category(BasalMetabolicRateRecord::class, "Basal metabolic rate"),
    Category(SpeedRecord::class, "Speed"),
    Category(PowerRecord::class, "Power"),
    Category(BloodGlucoseRecord::class, "Blood glucose"),
    Category(NutritionRecord::class, "Nutrition"),
)

internal suspend fun HealthConnectClient.forEachRecord(
    type: KClass<out Record>,
    start: Instant,
    end: Instant,
    origins: Set<DataOrigin> = emptySet(),
    visit: (Record) -> Unit,
) {
    var token: String? = null
    do {
        val page = readRecords(ReadRecordsRequest(
            recordType = type, timeRangeFilter = TimeRangeFilter.between(start, end),
            dataOriginFilter = origins, pageSize = 500, pageToken = token,
        ))
        page.records.forEach(visit)
        token = page.pageToken
    } while (token != null)
}

internal class Inventory {
    val sources = sortedMapOf<String, MutableSet<String>>()
    val stagedSleepSources = mutableSetOf<String>()
    val empty = mutableListOf<String>()
    val denied = mutableListOf<String>()
    val failed = mutableListOf<String>()
}

internal suspend fun HealthConnectClient.inventory(start: Instant, end: Instant): Inventory {
    val result = Inventory()
    val granted = permissionController.getGrantedPermissions()
    for (category in categories) {
        if (category.permission !in granted) {
            result.denied.add(category.label)
            continue
        }
        var found = false
        try {
            forEachRecord(category.type, start, end) { record ->
                val source = record.metadata.dataOrigin.packageName
                result.sources.getOrPut(source) { sortedSetOf() }
                    .add(category.label)
                if (record is SleepSessionRecord && record.stages.isNotEmpty()) result.stagedSleepSources.add(source)
                found = true
            }
            if (!found) result.empty.add(category.label)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            result.failed.add(category.label)
        }
    }
    return result
}
