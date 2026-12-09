package com.ohadsam.findmycar

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Uses org.json, so it needs Robolectric's real implementation on the plain JVM classpath. */
@RunWith(RobolectricTestRunner::class)
class ParkingProviderTest {
    private val mirror = """[
        {"id":"a","name":"Mazda","icon":"🚙","hasParking":true,"address":"Herzl 5, Haifa","lat":32.8,"lng":34.99,"timestamp":"2026-12-09T10:00:00Z","bluetoothDevice":"secret-car-radio"},
        {"id":"b","name":"Bike","hasParking":false,"address":"nowhere"}]"""

    @Test fun onlyParkedVehiclesAreExposed() {
        val out = JSONArray(ParkingProvider.publicJson(mirror))
        assertEquals(1, out.length())
        assertEquals("Mazda", out.getJSONObject(0).getString("name"))
        assertEquals("Herzl 5, Haifa", out.getJSONObject(0).getString("address"))
        assertEquals(32.8, out.getJSONObject(0).getDouble("lat"), 0.0001)
    }

    @Test fun settingsAndBluetoothDetailsNeverLeave() {
        val o = JSONArray(ParkingProvider.publicJson(mirror)).getJSONObject(0)
        assertFalse(o.has("bluetoothDevice")); assertFalse(o.has("bluetoothAutoStart"))
    }

    @Test fun corruptMirrorReadsAsNothingParked() {
        assertEquals("[]", ParkingProvider.publicJson("not json"))
        assertEquals("[]", ParkingProvider.publicJson("[]"))
    }
}
