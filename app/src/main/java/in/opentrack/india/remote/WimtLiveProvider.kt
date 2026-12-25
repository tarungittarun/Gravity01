package `in`.opentrack.india.remote

import `in`.opentrack.india.core.RailTime
import `in`.opentrack.india.model.LiveSnapshot
import `in`.opentrack.india.model.LiveStopFields
import `in`.opentrack.india.model.SourceKind
import `in`.opentrack.india.model.StopRow
import `in`.opentrack.india.model.StopStatus
import `in`.opentrack.india.model.TrainRoute
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Live provider querying Where Is My Train's active live status API (whereismytrain.in).
 *
 * Provides real-time stop-by-stop actual arrival and departure minutes, delays, platform numbers,
 * current station anchor (including non-commercial intermediate passing stations), and train position along the route.
 */
object WimtLiveProvider {

    const val SOURCE_NAME = "Where Is My Train"

    data class WimtIntermediate(
        val code: String,
        val name: String,
        val precedingHalt: String,
        val followingHalt: String,
        val mapKm: Int = -1,
        val scheduledMinute: Int? = null,
        val actualMinute: Int? = null,
        val delayMin: Int? = null,
        val eventMinute: Int? = null,
    )

    data class WimtScheduleHalt(
        val code: String,
        val schArrMin: Int? = null,
        val schDepMin: Int? = null,
        val distanceKm: Int? = null,
        val platform: String? = null,
        val stationName: String? = null,
        val stopsHere: Boolean = true,
    )

    data class Result(
        val snapshot: LiveSnapshot?,
        val detail: String,
        val stationLines: Map<String, String> = emptyMap(),
        val rawJson: String? = null,
        val intermediate: WimtIntermediate? = null,
        val intermediateStops: List<StopRow> = emptyList(),
        val scheduleHalts: Map<String, WimtScheduleHalt> = emptyMap(),
    )

    fun fetch(
        trainNo: String,
        route: TrainRoute,
        originEpochDay: Long,
        nowMillis: Long = System.currentTimeMillis(),
        stationNameLookup: ((String) -> String?)? = null,
    ): Result {
        if (!trainNo.matches(Regex("[0-9]{4,5}"))) {
            return Result(null, "Invalid train number")
        }
        val dayStr = SimpleDateFormat("dd-MM-yyyy", Locale.ENGLISH).apply {
            timeZone = TimeZone.getTimeZone("Asia/Kolkata")
        }.format(Date(originEpochDay * 86_400_000L))

        val url = "https://whereismytrain.in/cache/live_status?train_no=$trainNo&date=$dayStr&lang=en"

        var lastError: String? = null
        for (attempt in 0..1) {
            try {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8_000
                    readTimeout = 10_000
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36")
                    setRequestProperty("Accept", "application/json")
                }
                try {
                    val code = conn.responseCode
                    if (code == 200) {
                        val response = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                        return parse(response, trainNo, route, originEpochDay, nowMillis, stationNameLookup)
                    }
                    lastError = "WIMT server returned HTTP $code"
                    if (code !in 500..599) return Result(null, lastError)
                } finally {
                    conn.disconnect()
                }
            } catch (e: Exception) {
                lastError = "Network connection to WIMT failed (${e.javaClass.simpleName})"
            }
            if (attempt == 0) runCatching { Thread.sleep(300L) }
        }
        return Result(null, lastError ?: "Network connection to WIMT failed")
    }

    fun parse(
        body: String,
        trainNo: String,
        route: TrainRoute,
        originEpochDay: Long,
        nowMillis: Long,
        stationNameLookup: ((String) -> String?)? = null,
    ): Result {
        val root = try {
            JSONObject(body)
        } catch (e: Exception) {
            return Result(null, "Invalid JSON from WIMT")
        }

        val rows = root.optJSONArray("days_schedule")
            ?: return Result(null, "No schedule in WIMT response")

        val curStnCode = root.optString("curStn").uppercase(Locale.ENGLISH)
        val updateIso = root.optString("lastUpdateIsoDate")
        val updateMillis = parseIsoMillis(updateIso) ?: nowMillis

        // Pre-locate curStn index so rows after curStn (even if missing source="eta")
        // are never misread as observed past arrivals/departures.
        var curStnIdx = -1
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            val code = row.optString("station_code").uppercase(Locale.ENGLISH)
            if (code.isNotBlank() && (code.equals(curStnCode, true) || row.optBoolean("curStn", false))) {
                curStnIdx = i
                break
            }
        }

        val perStop = mutableMapOf<String, LiveStopFields>()
        val lines = mutableMapOf<String, String>()
        val intermediateStops = mutableListOf<StopRow>()
        val scheduleHalts = mutableMapOf<String, WimtScheduleHalt>()

        var curStnDeparted = false
        var lastDepartedRouteCode: String? = null
        var lastArrivedRouteCode: String? = null
        var lastDelay = 0
        var lastSchMin: Int? = null

        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            val code = row.optString("station_code").uppercase(Locale.ENGLISH)
            if (code.isBlank()) continue

            val isCur = i == curStnIdx
            val departed = row.optBoolean("departed", false)
            if (isCur && departed) {
                curStnDeparted = true
            }

            // WIMT marks unreached future halts with source: "eta". Also guard rows strictly
            // after curStnIdx when departed is false so stale/echoed future clocks never leak.
            val isEta = row.optString("source").equals("eta", ignoreCase = true) ||
                (curStnIdx >= 0 && i > curStnIdx && !departed)

            val stopOnRoute = route.stops.firstOrNull { it.code.equals(code, true) }
            val stopsFlag = row.optBoolean("stops", true)

            // Parse scheduled times and keep them monotonic across midnight / Day-2+ runs.
            val schArrHm = RailTime.parseHm(row.optString("sch_arrival_time").takeIf { it.isNotBlank() && it != "null" })
            val schDepHm = RailTime.parseHm(row.optString("sch_departure_time").takeIf { it.isNotBlank() && it != "null" })
            val schArrAligned = schArrHm?.let { alignMonotonic(it, lastSchMin, stopOnRoute?.arrivalMin) }
            val schDepAligned = schDepHm?.let { alignMonotonic(it, schArrAligned ?: lastSchMin, stopOnRoute?.departureMin) }
            lastSchMin = schDepAligned ?: schArrAligned ?: lastSchMin

            // WIMT sets stops=true on non-commercial curStn passing points (e.g. KRNH) without sno/gtfs_sno.
            val isCommercialHalt = stopsFlag && (
                stopOnRoute != null ||
                    row.has("sno") ||
                    row.has("gtfs_sno") ||
                    (schArrAligned != null && schDepAligned != null && schArrAligned != schDepAligned)
                )

            val distKm = (row.opt("distance") as? Number)?.toInt()
                ?: (row.opt("distance_from_source") as? Number)?.toInt()
            val rawStnName = row.optString("station_name").takeIf { it.isNotBlank() && it != "null" }
            val resolvedStnName = rawStnName ?: stopOnRoute?.name ?: stationNameLookup?.invoke(code)
            val pf = row.optString("platform").takeIf { it.isNotBlank() && it != "null" }
                ?: row.optJSONArray("platform_info")?.optJSONObject(0)?.optString("platform_number")
                    ?.takeIf { it.isNotBlank() && it != "null" }
            scheduleHalts[code] = WimtScheduleHalt(
                code = code,
                schArrMin = schArrAligned,
                schDepMin = schDepAligned,
                distanceKm = distKm,
                platform = pf,
                stationName = resolvedStnName,
                stopsHere = isCommercialHalt,
            )

            // Arrival and departure times: only parse as actuals if NOT an ETA forecast.
            val rawArr = if (!isEta) row.optString("actual_arrival_time").takeIf { it.isNotBlank() && it != "null" } else null
            val rawDep = if (!isEta) row.optString("actual_departure_time").takeIf { it.isNotBlank() && it != "null" } else null

            val actArrHm = RailTime.parseHm(rawArr)
            val actDepHm = RailTime.parseHm(rawDep)

            // Align observed clocks against WIMT's own aligned schedule first (not stale refdb).
            val arrAnchor = schArrAligned ?: stopOnRoute?.arrivalMin
            val depAnchor = schDepAligned ?: stopOnRoute?.departureMin
            val arrMin = RailTime.alignClock(actArrHm, arrAnchor)
            val rawDepMin = RailTime.alignClock(actDepHm, depAnchor)

            // WIMT sometimes echoes sch_departure_time inside actual_departure_time for an
            // un-departed current station (e.g. MLSA: arr 16:27, echoed dep 16:08, departed=null).
            // Never treat an un-departed current halt or negative dwell as an observed departure.
            val depIsValid = rawDepMin != null &&
                !(isCur && !departed) &&
                (arrMin == null || rawDepMin >= arrMin)
            val depMin = if (depIsValid) rawDepMin else null

            val rawDelayArr = (row.opt("delay_in_arrival") as? Number)?.toInt()
            val rawDelayDep = (row.opt("delay_in_departure") as? Number)?.toInt()

            val delayArr = rawDelayArr?.takeIf { it != 0 }
                ?: if (actArrHm != null && schArrHm != null) RailTime.clockDelta(actArrHm, schArrHm)
                else if (arrMin != null && arrAnchor != null) arrMin - arrAnchor
                else rawDelayArr
            val delayDep = if (depMin == null) null else rawDelayDep?.takeIf { it != 0 }
                ?: if (actDepHm != null && schDepHm != null) RailTime.clockDelta(actDepHm, schDepHm)
                else if (depAnchor != null) depMin - depAnchor
                else rawDelayDep

            if (stopOnRoute != null) {
                if (departed || (!isCur && depMin != null)) {
                    lastDepartedRouteCode = code
                    if (delayDep != null) lastDelay = delayDep
                    else if (delayArr != null) lastDelay = delayArr
                } else if (!isEta && arrMin != null) {
                    lastArrivedRouteCode = code
                    if (delayArr != null) lastDelay = delayArr
                }
            } else if (!stopsFlag || !route.stops.any { it.code.equals(code, true) }) {
                val rawName = row.optString("station_name").takeIf { it.isNotBlank() && it != "null" }
                val resolvedName = rawName ?: stationNameLookup?.invoke(code) ?: code
                val dist = distKm ?: -1
                intermediateStops.add(StopRow(
                    seq = 0, code = code, name = resolvedName, state = null, lat = null, lon = null,
                    arrivalMin = schArrAligned, departureMin = schDepAligned, journeyDay = 1, schedKm = dist,
                    isHalt = false,
                ))
            }

            val fields = LiveStopFields(
                actualArrivalMin = arrMin,
                actualDepartureMin = depMin,
                delayArrivalMin = delayArr,
                delayDepartureMin = delayDep,
                platform = pf,
                departed = departed,
            )
            perStop[code] = fields

            val lineParts = mutableListOf<String>()
            arrMin?.let { lineParts.add("arr ${RailTime.formatRailMinuteBare(it)}") }
            depMin?.let { lineParts.add("dep ${RailTime.formatRailMinuteBare(it)}") }
            val delayForLine = delayDep ?: delayArr
            delayForLine?.let { if (it != 0) lineParts.add("${if (it > 0) "+$it" else "$it"}m") }
            pf?.let { lineParts.add("PF $it") }
            if (lineParts.isNotEmpty()) {
                lines[code] = "$code · " + lineParts.joinToString(" · ")
            }
        }

        // Check if curStn is an intermediate non-commercial passing halt
        val curStnOnRoute = route.stops.firstOrNull { it.code.equals(curStnCode, true) }
        val wimtIntermediate: WimtIntermediate? = if (curStnCode.isNotBlank() && curStnOnRoute == null && curStnIdx >= 0) {
            val curRow = rows.optJSONObject(curStnIdx)
            var precCode: String? = null
            for (j in curStnIdx - 1 downTo 0) {
                val c = rows.optJSONObject(j)?.optString("station_code")?.uppercase(Locale.ENGLISH) ?: continue
                if (route.stops.any { it.code.equals(c, true) }) {
                    precCode = c
                    break
                }
            }
            var follCode: String? = null
            for (j in curStnIdx + 1 until rows.length()) {
                val c = rows.optJSONObject(j)?.optString("station_code")?.uppercase(Locale.ENGLISH) ?: continue
                if (route.stops.any { it.code.equals(c, true) }) {
                    follCode = c
                    break
                }
            }
            val prec = precCode ?: lastDepartedRouteCode ?: route.stops.first().code
            val foll = follCode ?: route.stops.firstOrNull { it.seq > (route.stops.firstOrNull { s -> s.code.equals(prec, true) }?.seq ?: 1) }?.code ?: prec

            val curSched = scheduleHalts[curStnCode]
            val curFields = perStop[curStnCode]
            val actArrHm = RailTime.parseHm(curRow?.optString("actual_arrival_time")?.takeIf { it.isNotBlank() && it != "null" })
            val schArrHm = RailTime.parseHm(curRow?.optString("sch_arrival_time")?.takeIf { it.isNotBlank() && it != "null" })

            val curDelay = (curRow?.opt("delay_in_arrival") as? Number)?.toInt()?.takeIf { it != 0 }
                ?: (curRow?.opt("delay_in_departure") as? Number)?.toInt()?.takeIf { it != 0 }
                ?: if (actArrHm != null && schArrHm != null) RailTime.clockDelta(actArrHm, schArrHm)
                else curFields?.delayArrivalMin
                ?: lastDelay

            val rawName = curRow?.optString("station_name")?.takeIf { it.isNotBlank() && it != "null" }
            val name = rawName ?: stationNameLookup?.invoke(curStnCode) ?: curStnCode
            val dist = curSched?.distanceKm ?: -1
            val alignedActual = curFields?.actualArrivalMin ?: curFields?.actualDepartureMin

            WimtIntermediate(
                code = curStnCode,
                name = name,
                precedingHalt = prec,
                followingHalt = foll,
                mapKm = dist,
                scheduledMinute = curSched?.schArrMin ?: curSched?.schDepMin,
                actualMinute = alignedActual,
                delayMin = curDelay,
                eventMinute = alignedActual,
            )
        } else null

        val (anchorStop, isDeparted) = when {
            wimtIntermediate != null -> {
                (route.stops.firstOrNull { it.code.equals(wimtIntermediate.precedingHalt, true) }
                    ?: route.stops.first()) to true
            }
            curStnOnRoute != null -> curStnOnRoute to curStnDeparted
            lastDepartedRouteCode != null -> (route.stops.firstOrNull { it.code.equals(lastDepartedRouteCode, true) }
                ?: route.stops.first()) to true
            lastArrivedRouteCode != null -> (route.stops.firstOrNull { it.code.equals(lastArrivedRouteCode, true) }
                ?: route.stops.first()) to false
            else -> (route.stops.firstOrNull() ?: route.stops.first()) to false
        }

        val anchorCode = anchorStop.code
        val anchorSeq = anchorStop.seq
        val anchorSched = scheduleHalts[anchorCode]

        val event = when {
            wimtIntermediate != null -> StopStatus.DEPARTED
            isDeparted -> StopStatus.DEPARTED
            perStop[anchorCode]?.actualArrivalMin != null || curStnCode == anchorCode -> StopStatus.ARRIVED
            else -> StopStatus.UNKNOWN
        }

        val eventMin = if (wimtIntermediate != null) {
            wimtIntermediate.actualMinute ?: perStop[anchorCode]?.actualDepartureMin ?: perStop[anchorCode]?.actualArrivalMin
        } else if (isDeparted) {
            perStop[anchorCode]?.actualDepartureMin ?: perStop[anchorCode]?.actualArrivalMin
        } else {
            perStop[anchorCode]?.actualArrivalMin ?: perStop[anchorCode]?.actualDepartureMin
        }

        val effectiveDelay = wimtIntermediate?.delayMin ?: lastDelay

        val snapshot = LiveSnapshot(
            trainNo = trainNo,
            journeyEpochDay = originEpochDay,
            atCode = anchorCode,
            atSeq = anchorSeq,
            atName = anchorStop.name,
            event = event,
            eventMinute = eventMin,
            scheduledMinuteAtEvent = anchorSched?.schDepMin ?: anchorSched?.schArrMin
                ?: anchorStop.departureMin ?: anchorStop.arrivalMin,
            nextCode = wimtIntermediate?.followingHalt ?: route.stops.firstOrNull { it.seq > anchorSeq }?.code,
            expectedNextMinute = null,
            delayMinutes = effectiveDelay,
            platform = perStop[anchorCode]?.platform,
            perStop = perStop,
            fetchedAtMillis = nowMillis,
            sourceKind = SourceKind.PROVIDER,
            feedStampMillis = updateMillis,
            rawNote = "Where Is My Train · updated ${((nowMillis - updateMillis).coerceAtLeast(0) / 60_000)}m ago",
        )

        val detail = if (wimtIntermediate != null) {
            "near ${wimtIntermediate.name} (passed ${anchorStop.name}), delay ${if (effectiveDelay >= 0) "+$effectiveDelay" else "$effectiveDelay"}m, ${perStop.count { it.value.actualArrivalMin != null || it.value.actualDepartureMin != null }} actual stops"
        } else {
            "at $anchorCode (${if (isDeparted) "departed" else "arrived"}), delay ${if (effectiveDelay >= 0) "+$effectiveDelay" else "$effectiveDelay"}m, ${perStop.count { it.value.actualArrivalMin != null || it.value.actualDepartureMin != null }} actual stops"
        }

        return Result(snapshot, detail, lines, body, wimtIntermediate, intermediateStops, scheduleHalts)
    }

    /**
     * Keep parsed clock-of-day minutes monotonic across midnight/multi-day runs.
     * Prefer the previous row's cumulative minute when present; otherwise align to the
     * commercial timetable stop's minute so Day-2+ stops stay >= 1440.
     */
    private fun alignMonotonic(clockHm: Int, prevMin: Int?, routeRefMin: Int?): Int {
        if (prevMin != null) {
            var v = Math.floorMod(clockHm, RailTime.MINUTES_PER_DAY)
            while (v < prevMin - 120) v += RailTime.MINUTES_PER_DAY
            return v
        }
        return RailTime.alignClock(clockHm, routeRefMin) ?: clockHm
    }

    private fun parseIsoMillis(iso: String?): Long? {
        if (iso.isNullOrBlank()) return null
        return try {
            val trimmed = iso.trim()
            if (trimmed.length < 19) return null
            val core = trimmed.substring(0, 19)
            val tail = trimmed.substring(19)
            val tz = when {
                tail.endsWith("Z", ignoreCase = true) -> TimeZone.getTimeZone("UTC")
                Regex("""([+-]\d{2}:\d{2})$""").find(tail) != null -> {
                    val off = Regex("""([+-]\d{2}:\d{2})$""").find(tail)!!.groupValues[1]
                    TimeZone.getTimeZone("GMT$off")
                }
                else -> TimeZone.getTimeZone("Asia/Kolkata")
            }
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ENGLISH).apply {
                timeZone = tz
            }.parse(core)?.time
        } catch (e: Exception) {
            null
        }
    }
}
