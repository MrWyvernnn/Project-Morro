package com.morro.alarm

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AlarmVolumeGuardTest {

    @Test
    fun `isTooQuiet flags low alarm ratios and ignores invalid max`() {
        assertTrue(isTooQuiet(volume = 2, max = 16))
        assertTrue(isTooQuiet(volume = 0, max = 16))
        assertTrue(isTooQuiet(volume = 6, max = 16))
        assertFalse(isTooQuiet(volume = 7, max = 16))
        assertFalse(isTooQuiet(volume = 16, max = 16))
        assertFalse(isTooQuiet(volume = 0, max = 0))
    }

    @Test
    fun `floorRestoreTarget restores drops and ignores equal or higher levels`() {
        assertEquals(6, floorRestoreTarget(current = 2, floor = 6, max = 16))
        assertEquals(6, floorRestoreTarget(current = 0, floor = 6, max = 16))
        assertNull(floorRestoreTarget(current = 6, floor = 6, max = 16))
        assertNull(floorRestoreTarget(current = 12, floor = 6, max = 16))
    }

    @Test
    fun `floorRestoreTarget clamps floor to max and handles zero max safely`() {
        assertEquals(16, floorRestoreTarget(current = 10, floor = 20, max = 16))
        assertNull(floorRestoreTarget(current = 16, floor = 20, max = 16))
        assertNull(floorRestoreTarget(current = 0, floor = 5, max = 0))
        assertNull(floorRestoreTarget(current = 0, floor = 5, max = -1))
    }

    @Test
    fun `stale persisted floor 12 does not boost new ring started at volume 4`() {
        val prefs = inMemoryPrefs()
        val store = RingFloorStore(prefs)

        // Yesterday's ring ended abnormally with floor 12 still persisted on disk.
        store.save(ringId = "ring-yesterday", floorVolume = 12, route = "speaker:1")

        // Today the user has STREAM_ALARM at 4/16 on the same route; a new ring starts.
        val chosenFloor = store.captureOrRestore(
            ringId = "ring-today",
            currentVolume = 4,
            maxVolume = 16,
            currentRoute = "speaker:1",
        )
        assertEquals(4, chosenFloor)

        // Watchdog ticks at current=4, dropped=2, and raised=6 must never emit > 4.
        val writes = mutableListOf<Int>()
        listOf(4, 2, 3, 6).forEach { observed ->
            floorRestoreTarget(current = observed, floor = chosenFloor, max = 16)?.let { target ->
                writes.add(target)
            }
        }
        assertEquals(listOf(4, 4), writes)
        assertTrue("No setStreamVolume target may exceed 4: $writes", writes.all { it <= 4 })
    }

    @Test
    fun `same ring restarting on same route restores its floor and clear wipes disk keys`() {
        val prefs = inMemoryPrefs()
        val store = RingFloorStore(prefs)

        val initial = store.captureOrRestore(
            ringId = "ring-active",
            currentVolume = 6,
            maxVolume = 16,
            currentRoute = "speaker:1",
        )
        assertEquals(6, initial)

        // Same ring recovers after process restart when current volume dropped to 1.
        val restored = store.captureOrRestore(
            ringId = "ring-active",
            currentVolume = 1,
            maxVolume = 16,
            currentRoute = "speaker:1",
        )
        assertEquals(6, restored)

        store.clear()
        assertNull(prefs.getString(RingFloorStore.KEY_RING_FLOOR_RING_ID, null))
        assertEquals(-1, prefs.getInt(RingFloorStore.KEY_RING_FLOOR_VOLUME, -1))
    }

    @Suppress("UNCHECKED_CAST")
    private fun inMemoryPrefs(): SharedPreferences {
        val map = mutableMapOf<String, Any?>()
        val editorProxy = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "putString" -> { map[args[0] as String] = args[1]; proxy }
                "putInt" -> { map[args[0] as String] = args[1]; proxy }
                "putBoolean" -> { map[args[0] as String] = args[1]; proxy }
                "putLong" -> { map[args[0] as String] = args[1]; proxy }
                "remove" -> { map.remove(args[0] as String); proxy }
                "clear" -> { map.clear(); proxy }
                "commit" -> true
                "apply" -> Unit
                else -> proxy
            }
        } as SharedPreferences.Editor

        return Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getString" -> map[args[0] as String] as? String ?: args[1] as? String
                "getInt" -> map[args[0] as String] as? Int ?: args[1] as Int
                "getBoolean" -> map[args[0] as String] as? Boolean ?: args[1] as Boolean
                "getLong" -> map[args[0] as String] as? Long ?: args[1] as Long
                "contains" -> map.containsKey(args[0] as String)
                "edit" -> editorProxy
                else -> null
            }
        } as SharedPreferences
    }
}
