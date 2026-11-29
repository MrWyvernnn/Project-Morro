package com.morro.alarm

import android.content.Context
import android.content.SharedPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SolveTelemetryTest {

    private lateinit var mockContext: Context
    private val storage = mutableMapOf<String, Any?>()

    @Before
    fun setUp() {
        storage.clear()
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val theUnsafeField = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafeObj = theUnsafeField.get(null)
        val allocateMethod = unsafeClass.getMethod("allocateInstance", Class::class.java)
        mockContext = allocateMethod.invoke(unsafeObj, android.content.ContextWrapper::class.java) as Context
        SolveTelemetry.prefsOpener = { _, _ -> InMemPrefs(storage) }
    }

    @After
    fun tearDown() {
        SolveTelemetry.prefsOpener = null
    }

    @Test
    fun `records entries newest first and caps at 30 slots`() {
        repeat(35) { idx ->
            SolveTelemetry.record(
                context = mockContext,
                family = "MATE_IN_1_$idx",
                elapsedMs = 1000L + idx,
                wrongAttempts = idx % 4,
                hintUsed = idx % 2 == 0,
                atMillis = 10_000L + idx,
            )
        }

        val list = SolveTelemetry.entries(mockContext)
        assertEquals(SolveTelemetry.TELEMETRY_CAPACITY, list.size)
        assertEquals("MATE_IN_1_34", list.first().family)
        assertEquals(1034L, list.first().elapsedMs)
        assertEquals("MATE_IN_1_5", list.last().family)
        assertEquals(1005L, list.last().elapsedMs)
    }

    @Test
    fun `clear removes all slots and resets count`() {
        SolveTelemetry.record(mockContext, "SUDOKU_MEDIUM", 5000L, 1, false)
        assertEquals(1, SolveTelemetry.entries(mockContext).size)

        SolveTelemetry.clear(mockContext)
        assertTrue(SolveTelemetry.entries(mockContext).isEmpty())
    }

    @Test
    fun `negative wrong attempts or elapsedMs are clamped to zero`() {
        SolveTelemetry.record(mockContext, "WIN_MATERIAL", -100L, -3, true)
        val entry = SolveTelemetry.entries(mockContext).single()
        assertEquals(0L, entry.elapsedMs)
        assertEquals(0, entry.wrongAttempts)
        assertTrue(entry.hintUsed)
    }

    @Test
    fun `SolveTelemetry holds no Context or Activity references`() {
        for (field in SolveTelemetry::class.java.declaredFields) {
            assertFalse(Context::class.java.isAssignableFrom(field.type))
            assertFalse(android.app.Activity::class.java.isAssignableFrom(field.type))
        }
    }

    private class InMemPrefs(private val data: MutableMap<String, Any?>) : SharedPreferences {
        override fun getAll(): MutableMap<String, *> = data
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private val removed = mutableSetOf<String>()
            override fun putString(k: String?, v: String?) = apply { if (k != null) pending[k] = v }
            override fun putStringSet(k: String?, v: MutableSet<String>?) = apply { if (k != null) pending[k] = v }
            override fun putInt(k: String?, v: Int) = apply { if (k != null) pending[k] = v }
            override fun putLong(k: String?, v: Long) = apply { if (k != null) pending[k] = v }
            override fun putFloat(k: String?, v: Float) = apply { if (k != null) pending[k] = v }
            override fun putBoolean(k: String?, v: Boolean) = apply { if (k != null) pending[k] = v }
            override fun remove(k: String?) = apply { if (k != null) removed.add(k) }
            override fun clear() = apply { data.clear(); pending.clear() }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                removed.forEach { data.remove(it) }
                data.putAll(pending)
            }
        }
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }
}
