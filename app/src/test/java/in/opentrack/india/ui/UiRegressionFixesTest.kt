package `in`.opentrack.india.ui

import `in`.opentrack.india.domain.RouteBetween
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class UiRegressionFixesTest {
    @Test
    fun stopAdapterAllowsAtMostOneTrainIconAcrossHaltAndProjectedLeg() {
        val adapter = StopAdapter()
        val halt = TableMarker.Halt(code = "ASK", caption = "Reported halt", website = false)
        adapter.haltMarker = halt
        assertEquals("ASK", adapter.haltMarker?.code)

        // Setting a WIMT intermediate leg must clear haltMarker so 2 train icons never coexist.
        val interLeg = RouteBetween.LegProjection(
            from = "Arsikere Jn",
            to = "Kadur Jn",
            fraction = 0.45f,
            nearestPoint = "Ballekere Halt",
            estimateKm = 180,
            fromCode = "ASK",
            toCode = "DRU",
            points = emptyList(),
            markerKind = RouteBetween.MarkerKind.SITE_INTERMEDIATE,
        )
        adapter.setProjectedLeg(interLeg)
        assertNull(adapter.haltMarker)

        // Reinstalling haltMarker on a 60s ageTicker while intermediate leg is active must stay suppressed.
        adapter.haltMarker = halt
        assertNull(adapter.haltMarker)

        // Setting a halted (fraction == 0f, REPORTED_HALT) leg on the SAME station allows haltMarker there,
        // but suppresses haltMarker on any OTHER station.
        val sameStopLeg = interLeg.copy(fraction = 0f, markerKind = RouteBetween.MarkerKind.REPORTED_HALT)
        adapter.setProjectedLeg(sameStopLeg)
        adapter.haltMarker = halt
        assertEquals("ASK", adapter.haltMarker?.code)
        adapter.haltMarker = TableMarker.Halt(code = "DRU", caption = "Other halt", website = false)
        assertNull(adapter.haltMarker)
    }

    @Test
    fun sharedTrainIntakeAcceptsParameterizedTextPlainMime() {
        val preview = SharedTrainIntake.preview(
            action = android.content.Intent.ACTION_SEND,
            mime = "text/plain; charset=utf-8",
            shared = "Train 20651 departed ASK",
        )
        assertNotNull(preview)
        assertEquals("Train 20651 departed ASK", preview?.text)
    }
}
