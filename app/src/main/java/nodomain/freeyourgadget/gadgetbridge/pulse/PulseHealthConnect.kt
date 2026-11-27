package nodomain.freeyourgadget.gadgetbridge.pulse

import android.content.Context
import androidx.core.content.edit
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.NutritionRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import kotlinx.coroutines.runBlocking
import nodomain.freeyourgadget.gadgetbridge.GBApplication
import org.json.JSONArray
import org.json.JSONObject
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import kotlin.reflect.KClass

/**
 * Health Connect connector: reads what other apps put in Health Connect (food, weight, body fat,
 * workouts) and hands it to the upload as pulsematrix-healthconnect.json (see app/healthconnect.py).
 * Only after the user switched it on in Settings and granted the permissions; never what this app
 * (Gadgetbridge inside PulseMatrix) wrote there itself.
 */
object PulseHealthConnect {
    private val LOG = LoggerFactory.getLogger(PulseHealthConnect::class.java)
    const val PREF_ENABLED = "pulse_hc_enabled"
    const val PREF_FULL_DONE = "pulse_hc_full_done"
    const val FILENAME = "pulsematrix-healthconnect.json"

    private val TYPES: List<KClass<out Record>> = listOf(
        NutritionRecord::class, WeightRecord::class, BodyFatRecord::class, ExerciseSessionRecord::class,
        HeartRateRecord::class, DistanceRecord::class, TotalCaloriesBurnedRecord::class, ActiveCaloriesBurnedRecord::class,
    )

    fun client(ctx: Context): HealthConnectClient? =
        if (HealthConnectClient.getSdkStatus(ctx) == HealthConnectClient.SDK_AVAILABLE) HealthConnectClient.getOrCreate(ctx) else null

    fun available(ctx: Context) = client(ctx) != null

    /** Everything PulseMatrix asks for; the background and history permissions only where this phone has them. */
    fun permissions(ctx: Context): Set<String> {
        val out = TYPES.map { HealthPermission.getReadPermission(it) }.toMutableSet()
        val c = client(ctx) ?: return out
        try {
            val f = c.features
            if (f.getFeatureStatus(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND) == HealthConnectFeatures.FEATURE_STATUS_AVAILABLE)
                out += HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND
            if (f.getFeatureStatus(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_HISTORY) == HealthConnectFeatures.FEATURE_STATUS_AVAILABLE)
                out += HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY
        } catch (e: Throwable) {
            LOG.debug("Health Connect features: {}", e.toString())
        }
        return out
    }

    fun enabled() = GBApplication.getPrefs().getBoolean(PREF_ENABLED, false)

    fun setEnabled(on: Boolean) = GBApplication.getPrefs().preferences.edit {
        putBoolean(PREF_ENABLED, on)
        if (!on) putBoolean(PREF_FULL_DONE, false)
    }

    fun granted(ctx: Context): Set<String> {
        val c = client(ctx) ?: return emptySet()
        return try { runBlocking { c.permissionController.getGrantedPermissions() } } catch (e: Exception) { emptySet() }
    }

    fun statusJson(ctx: Context): String {
        val g = granted(ctx)
        val what = listOfNotNull(
            "food".takeIf { HealthPermission.getReadPermission(NutritionRecord::class) in g },
            "weight".takeIf { HealthPermission.getReadPermission(WeightRecord::class) in g },
            "body fat".takeIf { HealthPermission.getReadPermission(BodyFatRecord::class) in g },
            "workouts".takeIf { HealthPermission.getReadPermission(ExerciseSessionRecord::class) in g },
        )
        return JSONObject().put("available", available(ctx)).put("enabled", enabled())
            .put("granted", what.isNotEmpty()).put("what", what.joinToString(", ")).toString()
    }

    /** The file for the upload, or null when switched off / nothing granted. */
    fun export(ctx: Context): String? {
        if (!enabled()) return null
        val c = client(ctx) ?: return null
        return try {
            runBlocking { build(ctx, c) }
        } catch (e: Exception) {
            LOG.warn("Pulse: Health Connect read failed", e)
            null
        }
    }

    fun markFullDone() = GBApplication.getPrefs().preferences.edit { putBoolean(PREF_FULL_DONE, true) }

    private suspend fun build(ctx: Context, c: HealthConnectClient): String? {
        val g = c.permissionController.getGrantedPermissions()
        fun ok(t: KClass<out Record>) = HealthPermission.getReadPermission(t) in g
        if (TYPES.none { ok(it) }) return null
        val to = Instant.now()
        // the first upload takes a year (if the phone allows reading that far back), after that 30 days
        val days = if (GBApplication.getPrefs().getBoolean(PREF_FULL_DONE, false)) 30L else 365L
        val from = to.minus(Duration.ofDays(days))
        val range = TimeRangeFilter.between(from, to)
        val own = ctx.packageName
        val out = JSONObject().put("version", 1).put("from", from.toEpochMilli()).put("to", to.toEpochMilli())

        suspend fun <T : Record> all(t: KClass<T>, r: TimeRangeFilter = range, origin: String? = null): List<T> {
            if (!ok(t)) return emptyList()
            val list = mutableListOf<T>()
            var token: String? = null
            do {
                val res = c.readRecords(ReadRecordsRequest(t, r,
                    dataOriginFilter = origin?.let { setOf(DataOrigin(it)) } ?: emptySet(), pageSize = 1000, pageToken = token))
                list += res.records.filter { it.metadata.dataOrigin.packageName != own }
                token = res.pageToken
            } while (token != null)
            return list
        }

        out.put("nutrition", JSONArray().apply {
            for (n in all(NutritionRecord::class)) put(JSONObject()
                .put("id", n.metadata.id).put("start", n.startTime.toEpochMilli()).put("end", n.endTime.toEpochMilli())
                .put("kcal", n.energy?.inKilocalories ?: 0.0).put("protein", n.protein?.inGrams ?: 0.0)
                .put("carbs", n.totalCarbohydrate?.inGrams ?: 0.0).put("fat", n.totalFat?.inGrams ?: 0.0)
                .put("origin", n.metadata.dataOrigin.packageName))
        })
        out.put("weight", JSONArray().apply {
            for (w in all(WeightRecord::class)) put(JSONObject().put("id", w.metadata.id).put("time", w.time.toEpochMilli())
                .put("kg", w.weight.inKilograms).put("origin", w.metadata.dataOrigin.packageName))
        })
        out.put("body_fat", JSONArray().apply {
            for (b in all(BodyFatRecord::class)) put(JSONObject().put("id", b.metadata.id).put("time", b.time.toEpochMilli())
                .put("percent", b.percentage.value).put("origin", b.metadata.dataOrigin.packageName))
        })
        out.put("exercise", JSONArray().apply {
            for (e in all(ExerciseSessionRecord::class)) {
                val origin = e.metadata.dataOrigin.packageName
                val r = TimeRangeFilter.between(e.startTime, e.endTime)
                val hr = JSONArray()
                for (h in all(HeartRateRecord::class, r, origin)) for (s in h.samples) hr.put(JSONArray().put(s.time.toEpochMilli()).put(s.beatsPerMinute))
                var dist: Double? = null
                var kcal: Double? = null
                try {
                    val metrics = buildSet {
                        if (ok(DistanceRecord::class)) add(DistanceRecord.DISTANCE_TOTAL)
                        if (ok(TotalCaloriesBurnedRecord::class)) add(TotalCaloriesBurnedRecord.ENERGY_TOTAL)
                        if (ok(ActiveCaloriesBurnedRecord::class)) add(ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL)
                    }
                    if (metrics.isNotEmpty()) {
                        val a = c.aggregate(AggregateRequest(metrics, r, setOf(DataOrigin(origin))))
                        dist = a[DistanceRecord.DISTANCE_TOTAL]?.inMeters
                        kcal = (a[TotalCaloriesBurnedRecord.ENERGY_TOTAL] ?: a[ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL])?.inKilocalories
                    }
                } catch (ex: Exception) {
                    LOG.debug("Health Connect aggregate: {}", ex.toString())
                }
                put(JSONObject().put("id", e.metadata.id).put("start", e.startTime.toEpochMilli()).put("end", e.endTime.toEpochMilli())
                    .put("sport", sport(e.exerciseType)).put("title", e.title ?: JSONObject.NULL).put("origin", origin)
                    .put("distance", dist ?: JSONObject.NULL).put("kcal", kcal ?: JSONObject.NULL).put("hr", hr))
            }
        })
        return out.toString()
    }

    private fun sport(t: Int): String = when (t) {
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING -> "running"
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL -> "treadmill"
        ExerciseSessionRecord.EXERCISE_TYPE_WALKING -> "walking"
        ExerciseSessionRecord.EXERCISE_TYPE_HIKING -> "hiking"
        ExerciseSessionRecord.EXERCISE_TYPE_BIKING -> "cycling"
        ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY -> "indoor_cycling"
        ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL -> "swimming"
        ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_OPEN_WATER -> "open_water"
        ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING, ExerciseSessionRecord.EXERCISE_TYPE_WEIGHTLIFTING,
        ExerciseSessionRecord.EXERCISE_TYPE_CALISTHENICS -> "strength"
        ExerciseSessionRecord.EXERCISE_TYPE_HIGH_INTENSITY_INTERVAL_TRAINING -> "hiit"
        ExerciseSessionRecord.EXERCISE_TYPE_YOGA, ExerciseSessionRecord.EXERCISE_TYPE_PILATES -> "yoga"
        ExerciseSessionRecord.EXERCISE_TYPE_ROWING, ExerciseSessionRecord.EXERCISE_TYPE_ROWING_MACHINE -> "rowing"
        ExerciseSessionRecord.EXERCISE_TYPE_ELLIPTICAL -> "elliptical"
        else -> "other"
    }
}
