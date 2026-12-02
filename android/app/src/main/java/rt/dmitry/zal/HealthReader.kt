package rt.dmitry.zal

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ElevationGainedRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.SpeedRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.math.roundToInt
import kotlin.reflect.KClass
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

object HealthReader {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var reading = false

    private val stepsPermission = HealthPermission.getReadPermission(StepsRecord::class)
    private val distancePermission = HealthPermission.getReadPermission(DistanceRecord::class)
    private val caloriesPermission = HealthPermission.getReadPermission(ActiveCaloriesBurnedRecord::class)
    private val exercisePermission = HealthPermission.getReadPermission(ExerciseSessionRecord::class)
    private val heartPermission = HealthPermission.getReadPermission(HeartRateRecord::class)
    private val speedPermission = HealthPermission.getReadPermission(SpeedRecord::class)
    private val elevationPermission = HealthPermission.getReadPermission(ElevationGainedRecord::class)
    private val sleepPermission = HealthPermission.getReadPermission(SleepSessionRecord::class)

    @JvmField
    val permissions: Set<String> = setOf(
        stepsPermission,
        distancePermission,
        caloriesPermission,
        exercisePermission,
        heartPermission,
        speedPermission,
        elevationPermission,
        sleepPermission
    )

    private val kinds = mapOf(
        ExerciseSessionRecord.EXERCISE_TYPE_BIKING to "bike",
        ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY to "bike",
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING to "run",
        ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL to "run",
        ExerciseSessionRecord.EXERCISE_TYPE_WALKING to "walk",
        ExerciseSessionRecord.EXERCISE_TYPE_HIKING to "walk",
        ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL to "pool",
        ExerciseSessionRecord.EXERCISE_TYPE_SNOWBOARDING to "snowboard",
        ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING to "gym",
        ExerciseSessionRecord.EXERCISE_TYPE_BOXING to "boxing",
        ExerciseSessionRecord.EXERCISE_TYPE_WEIGHTLIFTING to "gym",
        ExerciseSessionRecord.EXERCISE_TYPE_CALISTHENICS to "bars",
        ExerciseSessionRecord.EXERCISE_TYPE_MARTIAL_ARTS to "wrestling",
        ExerciseSessionRecord.EXERCISE_TYPE_PADDLING to "sup",
        ExerciseSessionRecord.EXERCISE_TYPE_ELLIPTICAL to "cardio",
        ExerciseSessionRecord.EXERCISE_TYPE_HIGH_INTENSITY_INTERVAL_TRAINING to "cardio",
        ExerciseSessionRecord.EXERCISE_TYPE_STAIR_CLIMBING to "cardio",
        ExerciseSessionRecord.EXERCISE_TYPE_STAIR_CLIMBING_MACHINE to "cardio"
    )

    private val lapKinds = setOf("snowboard", "wakeboard", "enduro", "pool")

    @JvmStatic
    fun pull(activity: MainActivity) {
        if (reading) return
        reading = true
        val samsung = activity.resources.getBoolean(R.bool.samsung_health)
        scope.launch {
            try {
                val status = HealthConnectClient.getSdkStatus(activity)
                if (status != HealthConnectClient.SDK_AVAILABLE) {
                    val needsInstall = status == HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED
                    val message = when {
                        samsung && needsInstall -> "Обновите Health Connect, чтобы увидеть данные Samsung Health"
                        samsung -> "Включите Health Connect в Samsung Health"
                        needsInstall -> "Обновите приложение Health Connect"
                        else -> "На телефоне нет Health Connect"
                    }
                    activity.showHealthNote(message)
                    if (samsung && !activity.isHealthSetupOpened()) {
                        activity.markHealthSetupOpened()
                        activity.openHealthConnect(needsInstall)
                    }
                    return@launch
                }
                val client = HealthConnectClient.getOrCreate(activity)
                val granted = client.permissionController.getGrantedPermissions()
                if (!granted.containsAll(permissions) && !activity.isHealthPromptDone()) {
                    activity.markHealthPromptDone()
                    activity.launchHealthPermission(permissions)
                    return@launch
                }
                val json = withContext(Dispatchers.IO) { readPayload(client, granted, samsung) }
                if (samsung) {
                    val parsed = JSONObject(json)
                    val daysEmpty = parsed.optJSONObject("days")?.length() ?: 0
                    val activitiesEmpty = parsed.optJSONArray("activities")?.length() ?: 0
                    if (daysEmpty == 0 && activitiesEmpty == 0) activity.noteSamsungSyncOnce()
                }
                activity.deliverHealth(json)
            } catch (_: Exception) {
                activity.showHealthNote(if (samsung) "Samsung Health не отдал данные" else "Health Connect не отдал данные")
            } finally {
                reading = false
            }
        }
    }

    private suspend fun readPayload(client: HealthConnectClient, granted: Set<String>, samsung: Boolean): String {
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val start = today.minusDays(27).atStartOfDay(zone).toInstant()
        val end = today.plusDays(1).atStartOfDay(zone).toInstant()
        val days = linkedMapOf<LocalDate, JSONObject>()

        fun day(date: LocalDate): JSONObject = days.getOrPut(date) { JSONObject() }

        if (granted.contains(stepsPermission)) {
            putDaily(readAll(client, StepsRecord::class, start, end), zone, ::day, "steps", 1.0..200000.0, { it.count.toDouble() }, { it.startTime to it.endTime }, { it.metadata.dataOrigin.packageName })
        }
        if (granted.contains(distancePermission)) {
            putDaily(readAll(client, DistanceRecord::class, start, end), zone, ::day, "distanceM", 1.0..200000.0, { it.distance.inMeters }, { it.startTime to it.endTime }, { it.metadata.dataOrigin.packageName })
        }
        if (granted.contains(caloriesPermission)) {
            putDaily(readAll(client, ActiveCaloriesBurnedRecord::class, start, end), zone, ::day, "activeCalories", 1.0..20000.0, { it.energy.inKilocalories }, { it.startTime to it.endTime }, { it.metadata.dataOrigin.packageName })
        }
        if (granted.contains(sleepPermission)) {
            val sleepStart = today.minusDays(28).atStartOfDay(zone).toInstant()
            putSleep(readAll(client, SleepSessionRecord::class, sleepStart, end), zone, today, ::day)
        }

        val activities = JSONArray()
        if (granted.contains(exercisePermission)) {
            val sessions = readAll(client, ExerciseSessionRecord::class, start, end)
            val heart = if (granted.contains(heartPermission)) readAll(client, HeartRateRecord::class, start, end) else emptyList()
            val speed = if (granted.contains(speedPermission)) readAll(client, SpeedRecord::class, start, end) else emptyList()
            val sessionDistance = if (granted.contains(distancePermission)) readAll(client, DistanceRecord::class, start, end) else emptyList()
            val sessionCalories = if (granted.contains(caloriesPermission)) readAll(client, ActiveCaloriesBurnedRecord::class, start, end) else emptyList()
            val elevation = if (granted.contains(elevationPermission)) readAll(client, ElevationGainedRecord::class, start, end) else emptyList()
            sessions.forEach { session ->
                val item = activityJson(session, zone, heart, speed, sessionDistance, sessionCalories, elevation, samsung) ?: return@forEach
                activities.put(item)
            }
        }

        val daysJson = JSONObject()
        days.toSortedMap().forEach { (date, obj) ->
            if (obj.length() > 0) daysJson.put(date.toString(), obj)
        }
        return JSONObject()
            .put("source", "samsung-health")
            .put("days", daysJson)
            .put("activities", activities)
            .toString()
    }

    private fun putSleep(
        sessions: List<SleepSessionRecord>,
        zone: ZoneId,
        today: LocalDate,
        day: (LocalDate) -> JSONObject
    ) {
        val earliest = today.minusDays(27)
        val byOrigin = HashMap<Pair<LocalDate, String>, Int>()
        sessions.forEach { session ->
            val minutes = asleepMinutes(session)
            if (minutes <= 0) return@forEach
            val wake = if (session.endZoneOffset != null) {
                session.endTime.atOffset(session.endZoneOffset).toLocalDate()
            } else {
                session.endTime.atZone(zone).toLocalDate()
            }
            if (wake.isBefore(earliest) || wake.isAfter(today)) return@forEach
            val origin = session.metadata.dataOrigin.packageName.ifEmpty { "unknown" }
            val bucket = wake to origin
            byOrigin[bucket] = (byOrigin[bucket] ?: 0) + minutes
        }
        val best = HashMap<LocalDate, Int>()
        byOrigin.forEach { (bucket, minutes) ->
            val current = best[bucket.first]
            if (current == null || minutes > current) best[bucket.first] = minutes
        }
        best.forEach { (date, minutes) ->
            val capped = minutes.coerceIn(1, 24 * 60)
            day(date).put("sleepMin", capped)
        }
    }

    private fun asleepMinutes(session: SleepSessionRecord): Int {
        val stages = session.stages
        val asleep = stages.filter { stage ->
            stage.stage == SleepSessionRecord.STAGE_TYPE_SLEEPING ||
                stage.stage == SleepSessionRecord.STAGE_TYPE_LIGHT ||
                stage.stage == SleepSessionRecord.STAGE_TYPE_DEEP ||
                stage.stage == SleepSessionRecord.STAGE_TYPE_REM
        }
        val seconds = if (asleep.isNotEmpty()) {
            asleep.sumOf { stage -> ChronoUnit.SECONDS.between(stage.startTime, stage.endTime).coerceAtLeast(0) }
        } else if (stages.isEmpty() || stages.all { it.stage == SleepSessionRecord.STAGE_TYPE_UNKNOWN }) {
            ChronoUnit.SECONDS.between(session.startTime, session.endTime).coerceAtLeast(0)
        } else {
            0L
        }
        return (seconds / 60.0).roundToInt().coerceIn(0, 24 * 60)
    }

    private fun <T> putDaily(
        records: List<T>,
        zone: ZoneId,
        day: (LocalDate) -> JSONObject,
        key: String,
        allowed: ClosedFloatingPointRange<Double>,
        amountOf: (T) -> Double,
        spanOf: (T) -> Pair<Instant, Instant>,
        originOf: (T) -> String
    ) {
        maxByOrigin(records, zone, amountOf, spanOf, originOf).forEach { (date, value) ->
            if (value in allowed) day(date).put(key, value.roundToInt())
        }
    }

    private fun <T> maxByOrigin(
        records: List<T>,
        zone: ZoneId,
        amountOf: (T) -> Double,
        spanOf: (T) -> Pair<Instant, Instant>,
        originOf: (T) -> String
    ): Map<LocalDate, Double> {
        val byOrigin = HashMap<Pair<LocalDate, String>, Double>()
        records.forEach { record ->
            val amount = amountOf(record)
            if (amount <= 0.0) return@forEach
            val (start, end) = spanOf(record)
            if (!end.isAfter(start)) return@forEach
            val origin = originOf(record).ifEmpty { "unknown" }
            val startDate = start.atZone(zone).toLocalDate()
            val endDate = end.minusMillis(1).atZone(zone).toLocalDate()
            val whole = end.toEpochMilli() - start.toEpochMilli()
            var cursor = startDate
            while (!cursor.isAfter(endDate)) {
                val from = maxOf(start, cursor.atStartOfDay(zone).toInstant()).toEpochMilli()
                val to = minOf(end, cursor.plusDays(1).atStartOfDay(zone).toInstant()).toEpochMilli()
                if (to > from) {
                    val share = if (startDate == endDate) amount else amount * (to - from).toDouble() / whole.toDouble()
                    val bucket = cursor to origin
                    byOrigin[bucket] = (byOrigin[bucket] ?: 0.0) + share
                }
                cursor = cursor.plusDays(1)
            }
        }
        val out = HashMap<LocalDate, Double>()
        byOrigin.forEach { (bucket, value) ->
            val current = out[bucket.first]
            if (current == null || value > current) out[bucket.first] = value
        }
        return out
    }

    private fun activityJson(
        session: ExerciseSessionRecord,
        zone: ZoneId,
        heart: List<HeartRateRecord>,
        speed: List<SpeedRecord>,
        distance: List<DistanceRecord>,
        calories: List<ActiveCaloriesBurnedRecord>,
        elevation: List<ElevationGainedRecord>,
        samsung: Boolean
    ): JSONObject? {
        val typeId = if (samsung && session.exerciseType == ExerciseSessionRecord.EXERCISE_TYPE_BOXING) {
            "boxing"
        } else {
            kinds[session.exerciseType]
        } ?: return null
        val id = session.metadata.id.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(80)
        if (id.isEmpty()) return null
        val local = if (session.startZoneOffset != null) {
            session.startTime.atOffset(session.startZoneOffset).toLocalDateTime()
        } else {
            session.startTime.atZone(zone).toLocalDateTime()
        }
        val stats = JSONObject()
        stats.put("start", "%02d:%02d".format(local.hour, local.minute))
        val duration = ChronoUnit.SECONDS.between(session.startTime, session.endTime)
        if (duration in 1..86400) stats.put("durationSec", duration)
        val meters = overlapping(distance, session.startTime, session.endTime) { Triple(it.startTime, it.endTime, it.distance.inMeters) }
        if (meters in 1.0..500000.0) stats.put("distanceM", meters.roundToInt())
        val kcal = overlapping(calories, session.startTime, session.endTime) { Triple(it.startTime, it.endTime, it.energy.inKilocalories) }
        if (kcal in 1.0..20000.0) stats.put("calories", kcal.roundToInt())
        val beats = heart.flatMap { record -> record.samples }
            .filter { sample -> !sample.time.isBefore(session.startTime) && sample.time.isBefore(session.endTime) }
            .map { it.beatsPerMinute }
        if (beats.isNotEmpty()) {
            val avg = beats.average().roundToInt()
            val max = beats.maxOrNull() ?: 0
            if (avg in 30..230) stats.put("avgHr", avg)
            if (max in 30..230) stats.put("maxHr", max)
        }
        val speeds = speed.flatMap { record -> record.samples }
            .filter { sample -> !sample.time.isBefore(session.startTime) && sample.time.isBefore(session.endTime) }
            .map { it.speed.inMetersPerSecond }
            .filter { it in 0.1..120.0 }
        if (speeds.isNotEmpty()) {
            stats.put("avgSpeed", (speeds.average() * 100).roundToInt() / 100.0)
            stats.put("maxSpeed", (speeds.max() * 100).roundToInt() / 100.0)
        }
        val gain = overlapping(elevation, session.startTime, session.endTime) { Triple(it.startTime, it.endTime, it.elevation.inMeters) }
        if (gain in 1.0..20000.0) stats.put("elevationGainM", gain.roundToInt())
        if (typeId in lapKinds && session.laps.isNotEmpty()) {
            val laps = session.laps.size
            if (laps in 1..500) stats.put("laps", laps)
        }
        return JSONObject()
            .put("garminId", id)
            .put("date", local.toLocalDate().toString())
            .put("typeId", typeId)
            .put("stats", stats)
    }

    private fun <T> overlapping(
        records: List<T>,
        start: Instant,
        end: Instant,
        span: (T) -> Triple<Instant, Instant, Double>
    ): Double {
        var total = 0.0
        records.forEach { record ->
            val (recordStart, recordEnd, value) = span(record)
            if (!recordEnd.isAfter(start) || !recordStart.isBefore(end) || value <= 0.0) return@forEach
            val whole = recordEnd.toEpochMilli() - recordStart.toEpochMilli()
            if (whole <= 0L) {
                total += value
                return@forEach
            }
            val from = maxOf(recordStart, start).toEpochMilli()
            val to = minOf(recordEnd, end).toEpochMilli()
            if (to > from) total += value * (to - from).toDouble() / whole.toDouble()
        }
        return total
    }

    private suspend fun <T : Record> readAll(
        client: HealthConnectClient,
        type: KClass<T>,
        start: Instant,
        end: Instant
    ): List<T> {
        val out = mutableListOf<T>()
        var token: String? = null
        do {
            val page = client.readRecords(
                ReadRecordsRequest(
                    recordType = type,
                    timeRangeFilter = TimeRangeFilter.between(start, end),
                    pageToken = token
                )
            )
            out += page.records
            token = page.pageToken
        } while (!token.isNullOrEmpty())
        return out
    }
}
