package pt.sharancare.clean

import org.junit.Assert.*
import org.junit.Test
import pt.sharancare.clean.domain.TripHistory
import pt.sharancare.clean.domain.TripSummary
import pt.sharancare.clean.domain.TripType

class LastTrips307Test {
    private fun trip(start: Long, dist: Double = 20.0, durMin: Double = 30.0,
                     avg: Double = 0.0, litres: Double = 1.7) = TripSummary(
        id = "t$start", startedAtMs = start, endedAtMs = start + 1,
        distanceKm = dist, durationMin = durMin, avgSpeedKmh = avg,
        maxSpeedKmh = 90.0, stops = 2, litresEstimated = litres,
        type = TripType.MISTO, urbanPct = 40.0, roadPct = 40.0,
        motorwayPct = 20.0, origin = "teste", calcVersion = 3)

    @Test fun ultimas4MaisRecentesPrimeiro() {
        val trips = (1L..7L).map { trip(it * 1000) }.shuffled()
        val last = TripHistory.last(trips)
        assertEquals(4, last.size)
        assertEquals(listOf(7000L, 6000L, 5000L, 4000L), last.map { it.startedAtMs })
    }

    @Test fun menosDe4EVazio() {
        assertEquals(2, TripHistory.last(listOf(trip(1), trip(2))).size)
        assertTrue(TripHistory.last(emptyList()).isEmpty())
    }

    @Test fun velocidadeGuardadaManda() {
        assertEquals(42.0, TripHistory.avgSpeedKmh(trip(1, avg = 42.0))!!, 0.001)
    }

    @Test fun velocidadeDerivaDistanciaDuracao() {
        // 20 km em 30 min = 40 km/h
        assertEquals(40.0, TripHistory.avgSpeedKmh(trip(1))!!, 0.001)
    }

    @Test fun semDadosSemInventar() {
        assertNull(TripHistory.avgSpeedKmh(trip(1, dist = 0.0, durMin = 0.0)))
        assertNull(TripHistory.avgSpeedKmh(trip(1, dist = 10.0, durMin = 0.0)))
        assertNull(trip(1, dist = 0.0).consumptionL100)
    }

    @Test fun consumoMedioViagem() {
        // 1,7 L em 20 km = 8,5 L/100
        assertEquals(8.5, trip(1).consumptionL100!!, 0.001)
    }
}
