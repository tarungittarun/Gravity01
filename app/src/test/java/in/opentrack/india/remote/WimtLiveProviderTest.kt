package `in`.opentrack.india.remote

import `in`.opentrack.india.model.SegmentRow
import `in`.opentrack.india.model.StopRow
import `in`.opentrack.india.model.StopStatus
import `in`.opentrack.india.model.TrainRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WimtLiveProviderTest {

    private fun stop(seq: Int, code: String, name: String, arr: Int?, dep: Int?, km: Int) = StopRow(
        seq = seq, code = code, name = name, state = "KR", lat = null, lon = null,
        arrivalMin = arr, departureMin = dep, journeyDay = 1, schedKm = km, isHalt = true,
    )

    private val stops = listOf(
        stop(1, "SBC", "KSR BENGALURU", null, 1035, 0),
        stop(2, "YPR", "YESVANTPUR JN", 1045, 1047, 6),
        stop(3, "TK", "TUMAKURU", 1120, 1122, 70),
        stop(4, "BDVT", "BHADRAVATI", 1320, 1322, 250),
        stop(5, "TLGP", "TALGUPPA", 1440, null, 370),
    )

    private val route = TrainRoute(
        trainNo = "12089", trainName = "JAN SHATABDI",
        srcCode = "SBC", srcName = "KSR BENGALURU", dstCode = "TLGP", dstName = "TALGUPPA",
        totalKm = 370, totalMin = 405, runDays = 0x7F, returnNo = "12090",
        stops = stops,
        segments = stops.zipWithNext().mapIndexed { i, (a, b) ->
            SegmentRow(i + 1, a.code, b.code, b.schedKm - a.schedKm, 60)
        },
    )

    private val sampleJson = """
    {
      "distance": 250.0,
      "curStn": "BDVT",
      "lastUpdateIsoDate": "2026-11-09T17:23:22.867110+05:30",
      "source_station": "SBC",
      "destination_station": "TLGP",
      "start_date": "09-11-2026",
      "days_schedule": [
        {
          "station_code": "SBC",
          "station_name": "KSR Bengaluru",
          "departed": true,
          "actual_arrival_tm": 1794225046,
          "actual_departure_time": "17:20",
          "delay_in_departure": 5.0,
          "platform": "3"
        },
        {
          "station_code": "YPR",
          "station_name": "Yesvantpur",
          "departed": true,
          "actual_arrival_time": "17:31",
          "actual_departure_time": "17:33",
          "delay_in_departure": 4.0,
          "platform": "1"
        },
        {
          "station_code": "BDVT",
          "station_name": "Bhadravati",
          "departed": false,
          "actual_arrival_time": "22:05",
          "actual_departure_time": "22:07",
          "delay_in_arrival": 3.0,
          "platform": "2"
        }
      ]
    }
    """.trimIndent()

    @Test
    fun parsesValidWimtScheduleAndSnapshot() {
        val result = WimtLiveProvider.parse(
            body = sampleJson,
            trainNo = "12089",
            route = route,
            originEpochDay = 20767L,
            nowMillis = 1794226000000L,
        )

        assertNotNull(result.snapshot)
        val snap = result.snapshot!!

        assertEquals("12089", snap.trainNo)
        assertEquals("BDVT", snap.atCode)
        assertEquals(StopStatus.ARRIVED, snap.event)
        assertEquals(3, snap.delayMinutes)

        // Check stop actuals
        val sbc = snap.perStop["SBC"]
        assertNotNull(sbc)
        assertEquals(true, sbc!!.departed)
        assertEquals("3", sbc.platform)
        assertEquals(5, sbc.delayDepartureMin)

        val ypr = snap.perStop["YPR"]
        assertNotNull(ypr)
        assertEquals(true, ypr!!.departed)
        assertEquals("1", ypr.platform)

        val bdvt = snap.perStop["BDVT"]
        assertNotNull(bdvt)
        assertEquals(false, bdvt!!.departed)
        assertEquals("2", bdvt.platform)
        assertEquals(3, bdvt.delayArrivalMin)
    }

    @Test
    fun intermediateNonHaltCurStnResolvesToLastCommercialDepartedHalt() {
        val intermediateJson = """
        {
          "distance": 150.0,
          "curStn": "HHL",
          "lastUpdateIsoDate": "2026-11-10T02:30:00+05:30",
          "days_schedule": [
            {
              "station_code": "SBC",
              "departed": true,
              "actual_arrival_time": "10:30",
              "actual_departure_time": "10:35",
              "delay_in_departure": 0
            },
            {
              "station_code": "YPR",
              "departed": true,
              "actual_arrival_time": "10:48",
              "actual_departure_time": "10:50",
              "delay_in_departure": 3.0,
              "platform": "1"
            },
            {
              "station_code": "HHL",
              "curStn": true,
              "stops": false,
              "actual_arrival_time": "11:15",
              "actual_departure_time": "11:15",
              "delay_in_departure": 2.0
            },
            {
              "station_code": "TK",
              "source": "eta",
              "actual_arrival_time": "11:30",
              "actual_departure_time": "11:32",
              "delay_in_arrival": 10.0,
              "platform": "2"
            }
          ]
        }
        """.trimIndent()

        val result = WimtLiveProvider.parse(
            body = intermediateJson,
            trainNo = "12089",
            route = route,
            originEpochDay = 20767L,
            nowMillis = 1794226000000L,
        )

        assertNotNull(result.snapshot)
        val snap = result.snapshot!!

        // Check intermediate
        assertNotNull(result.intermediate)
        assertEquals("HHL", result.intermediate?.code)
        assertEquals("YPR", result.intermediate?.precedingHalt)
        assertEquals("TK", result.intermediate?.followingHalt)

        // HHL is not on route.stops; anchor should resolve to YPR (last departed commercial stop)
        assertEquals("YPR", snap.atCode)
        assertEquals(StopStatus.DEPARTED, snap.event)
        assertEquals(2, snap.delayMinutes)

        // Future stop TK with source="eta" must NOT have actual times
        val tk = snap.perStop["TK"]
        assertNotNull(tk)
        assertNull(tk!!.actualArrivalMin)
        assertNull(tk.actualDepartureMin)
        assertEquals("2", tk.platform)
    }

    @Test
    fun parses16315PassingKetohalliIntermediate() {
        val rStops = listOf(
            stop(1, "MYS", "MYSURU JN", null, 775, 0),
            stop(2, "MYA", "MANDYA", 815, 817, 45),
            stop(3, "MAD", "MADDUR", 834, 835, 64),
            stop(4, "CPT", "CHANNAPATNA", 851, 852, 82),
            stop(5, "RMGM", "RAMANAGARAM", 903, 904, 93),
            stop(6, "KGI", "KENGERI", 942, 943, 126),
            stop(7, "SBC", "KSR BENGALURU", 985, 995, 138),
        )
        val r16315 = TrainRoute(
            trainNo = "16315", trainName = "KOCHUVELI EXP",
            srcCode = "MYS", srcName = "MYSURU JN", dstCode = "KCVL", dstName = "KOCHUVELI",
            totalKm = 964, totalMin = 1380, runDays = 0x7F, returnNo = "16316",
            stops = rStops,
            segments = rStops.zipWithNext().mapIndexed { i, (a, b) ->
                SegmentRow(i + 1, a.code, b.code, b.schedKm - a.schedKm, 60)
            },
        )
        val json = """
        {
          "distance": 106.0,
          "curStn": "KHLL",
          "lastUpdateIsoDate": "2026-11-10T14:50:56+05:30",
          "days_schedule": [
            {
              "station_code": "RMGM",
              "station_name": "Ramanagaram",
              "departed": true,
              "actual_arrival_time": "14:31",
              "actual_departure_time": "14:35",
              "sch_arrival_time": "14:26",
              "sch_departure_time": "14:27",
              "platform": "2"
            },
            {
              "station_code": "KHLL",
              "station_name": "Ketohalli",
              "curStn": true,
              "stops": false,
              "sch_arrival_time": "14:32",
              "sch_departure_time": "14:32",
              "actual_arrival_time": "14:46",
              "actual_departure_time": "14:47",
              "distance_from_source": 106.0
            },
            {
              "station_code": "KGI",
              "station_name": "Kengeri",
              "departed": false,
              "sch_arrival_time": "14:52",
              "sch_departure_time": "14:53",
              "source": "eta",
              "platform": "2"
            }
          ]
        }
        """.trimIndent()

        val result = WimtLiveProvider.parse(
            body = json,
            trainNo = "16315",
            route = r16315,
            originEpochDay = 20768L,
            nowMillis = 1794303056000L,
        )

        assertNotNull(result.snapshot)
        val snap = result.snapshot!!
        assertEquals("RMGM", snap.atCode)
        assertEquals(StopStatus.DEPARTED, snap.event)

        // Ketohalli should be detected as intermediate
        assertNotNull(result.intermediate)
        val inter = result.intermediate!!
        assertEquals("KHLL", inter.code)
        assertEquals("Ketohalli", inter.name)
        assertEquals("RMGM", inter.precedingHalt)
        assertEquals("KGI", inter.followingHalt)
        assertEquals(14, inter.delayMin)
        assertEquals(14 * 60 + 46, inter.actualMinute)
    }

    @Test
    fun handlesInvalidJsonGracefully() {
        val result = WimtLiveProvider.parse(
            body = "<html><body>Error</body></html>",
            trainNo = "12089",
            route = route,
            originEpochDay = 20767L,
            nowMillis = 1794226000000L,
        )

        assertNull(result.snapshot)
        assertTrue(result.detail.contains("Invalid JSON"))
    }

    @Test
    fun midnightWrapComputesPositiveLateDelayAndDay2MonotonicSchedule() {
        val overnightStops = listOf(
            stop(1, "SBC", "KSR BENGALURU", null, 1400, 0),      // 23:20 Day 1
            stop(2, "YPR", "YESVANTPUR JN", 1430, 1432, 6),      // 23:50-23:52 Day 1
            stop(3, "TK", "TUMAKURU", 1470, 1472, 70),           // 00:30-00:32 Day 2
        )
        val overnightRoute = route.copy(stops = overnightStops)
        val json = """
        {
          "curStn": "TK",
          "lastUpdateIsoDate": "2026-12-26T00:45:00+05:30",
          "days_schedule": [
            {
              "station_code": "SBC",
              "departed": true,
              "sch_arrival_time": "23:20",
              "sch_departure_time": "23:20",
              "actual_arrival_time": "23:20",
              "actual_departure_time": "23:25"
            },
            {
              "station_code": "YPR",
              "departed": true,
              "sch_arrival_time": "23:50",
              "sch_departure_time": "23:52",
              "actual_arrival_time": "00:10",
              "actual_departure_time": "00:12"
            },
            {
              "station_code": "TK",
              "curStn": true,
              "departed": false,
              "sch_arrival_time": "00:30",
              "sch_departure_time": "00:32",
              "actual_arrival_time": "00:45",
              "actual_departure_time": "00:32"
            }
          ]
        }
        """.trimIndent()

        val result = WimtLiveProvider.parse(json, "12089", overnightRoute, 20812L, 1798226100000L)
        assertNotNull(result.snapshot)
        // YPR: 23:50 -> 00:10 must be +20 min late, NOT -120 min early
        val ypr = result.snapshot!!.perStop["YPR"]!!
        assertEquals(20, ypr.delayArrivalMin)
        assertEquals(20, ypr.delayDepartureMin)
        assertEquals(1450, ypr.actualArrivalMin)
        assertEquals(1452, ypr.actualDepartureMin)
        // TK schedule must stay on Day 2 (>= 1440), NOT collapse to 30
        assertEquals(1470, result.scheduleHalts["TK"]!!.schArrMin)
        assertEquals(1472, result.scheduleHalts["TK"]!!.schDepMin)
        // TK is curStn with departed=false and echoed 00:32 dep before 00:45 arr -> dep must be dropped
        val tk = result.snapshot!!.perStop["TK"]!!
        assertEquals(false, tk.departed)
        assertEquals(1485, tk.actualArrivalMin)
        assertNull(tk.actualDepartureMin)
        assertNull(tk.delayDepartureMin)
        assertEquals(StopStatus.ARRIVED, result.snapshot!!.event)
    }

    @Test
    fun undepartedIntermediateStationDropsEchoedScheduledDepartureAndFutureNonEtaRows() {
        // Mirrors live 20651 payload captured on 25-12-2026: MLSA arr 16:27, echoed dep 16:08, departed missing.
        val r20651 = route.copy(
            trainNo = "20651",
            stops = listOf(
                stop(1, "SBC", "KSR BENGALURU", null, 900, 0),
                stop(2, "TK", "TUMAKURU", 960, 962, 70),
                stop(3, "TTR", "TIPTUR", 1008, 1010, 140),
            ),
        )
        val json = """
        {
          "curStn": "MLSA",
          "lastUpdateIsoDate": "2026-12-25T16:42:56.614858+05:30",
          "days_schedule": [
            {
              "station_code": "SBC",
              "departed": true,
              "sch_arrival_time": "15:00",
              "sch_departure_time": "15:00",
              "actual_arrival_time": "15:00",
              "actual_departure_time": "15:04",
              "delay_in_departure": 4.0,
              "platform": "9"
            },
            {
              "station_code": "TK",
              "departed": true,
              "sch_arrival_time": "16:00",
              "sch_departure_time": "16:02",
              "actual_arrival_time": "16:21",
              "actual_departure_time": "16:26",
              "delay_in_arrival": 21.0,
              "delay_in_departure": 24.0,
              "platform": "1"
            },
            {
              "station_code": "MLSA",
              "stops": false,
              "sch_arrival_time": "16:08",
              "sch_departure_time": "16:08",
              "actual_arrival_time": "16:27",
              "actual_departure_time": "16:08",
              "delay_in_departure": 0
            },
            {
              "station_code": "TTR",
              "sch_arrival_time": "16:48",
              "sch_departure_time": "16:50",
              "actual_arrival_time": "16:48",
              "actual_departure_time": "16:50",
              "platform": "1"
            }
          ]
        }
        """.trimIndent()

        val result = WimtLiveProvider.parse(json, "20651", r20651, 20812L, 1798197176000L)
        assertNotNull(result.intermediate)
        assertEquals("MLSA", result.intermediate!!.code)
        assertEquals("TK", result.intermediate!!.precedingHalt)
        assertEquals("TTR", result.intermediate!!.followingHalt)
        assertEquals(19, result.intermediate!!.delayMin)
        assertEquals(16 * 60 + 27, result.intermediate!!.actualMinute)
        assertNull(result.snapshot!!.perStop["MLSA"]!!.actualDepartureMin)
        // Future stop after curStnIdx without source="eta" must NOT leak echoed schedule as actual
        assertNull(result.snapshot!!.perStop["TTR"]!!.actualArrivalMin)
        assertNull(result.snapshot!!.perStop["TTR"]!!.actualDepartureMin)
        assertEquals("1", result.snapshot!!.perStop["TTR"]!!.platform)
    }

    @Test
    fun applyWimtScheduleInsertsMissingCommercialHaltsAndUpdatesTimes() {
        val refdbRoute = route.copy(
            trainNo = "20651",
            stops = listOf(
                stop(1, "SMET", "SHIVAMOGGA TOWN", 1180, 1185, 274),
                stop(2, "ANF", "ANANDAPURAM", 1238, 1240, 329),
                stop(3, "TLGP", "TALGUPPA", 1305, null, 371),
            ),
        )
        val wimtHalts = linkedMapOf(
            "SMET" to WimtLiveProvider.WimtScheduleHalt("SMET", 1145, 1150, 274, "1", "Shivamogga Town", stopsHere = true),
            "KMSI" to WimtLiveProvider.WimtScheduleHalt("KMSI", 1170, 1171, null, "1", "Kumsi", stopsHere = true),
            "MLSA" to WimtLiveProvider.WimtScheduleHalt("MLSA", 1178, 1178, null, null, "Mallasandra", stopsHere = false),
            "ANF" to WimtLiveProvider.WimtScheduleHalt("ANF", 1203, 1205, 329, "1", "Anandapuram", stopsHere = true),
            "TLGP" to WimtLiveProvider.WimtScheduleHalt("TLGP", 1305, 1305, 371, "1", "Talguppa", stopsHere = true),
        )
        val synced = `in`.opentrack.india.ui.LiveViewModel.applyWimtSchedule(refdbRoute, wimtHalts)
        // KMSI (commercial halt) inserted between SMET and ANF; MLSA (stopsHere=false) NOT inserted as commercial stop.
        assertEquals(listOf("SMET", "KMSI", "ANF", "TLGP"), synced.stops.map { it.code })
        assertEquals(listOf(1, 2, 3, 4), synced.stops.map { it.seq })
        assertEquals(1145, synced.stops[0].arrivalMin)
        assertEquals(1170, synced.stops[1].arrivalMin)
        assertEquals("Kumsi", synced.stops[1].name)
        assertTrue(synced.stops[1].schedKm in 274..329)
        assertEquals(3, synced.segments.size)
    }
}
