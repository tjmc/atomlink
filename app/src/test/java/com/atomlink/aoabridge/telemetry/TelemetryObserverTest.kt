package com.atomlink.aoabridge.telemetry

import org.junit.Assert.assertNull
import org.junit.Test

class TelemetryObserverTest {

    @Test
    fun resetClearsCachedBattery() {
        val observer = TelemetryObserver(onSnapshot = {})
        val batteryField = TelemetryObserver::class.java.getDeclaredField("battery").apply {
            isAccessible = true
        }

        batteryField.set(
            observer,
            BatteryDataLite(
                batteryType = 1,
                cell1V = 4.1,
                cell2V = 4.1,
                cell3V = 4.1,
                cell4V = 4.1,
                temperatureC = 25.0,
                cycleCount = 10,
                currentMa = 500,
                remainTimeMin = 12,
                remainPct = 75,
            )
        )

        observer.reset()

        assertNull(batteryField.get(observer))
    }
}
