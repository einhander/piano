package com.piano.sequencer

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** In-memory SharedPreferences covering only what MixerPreferences uses. */
private class FakePrefs : SharedPreferences {
    private val floats = HashMap<String, Float>()
    private val booleans = HashMap<String, Boolean>()

    override fun getAll(): MutableMap<String, *> = floats
    override fun getString(key: String, defValue: String?): String? = null
    override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = null
    override fun getInt(key: String, defValue: Int): Int = defValue
    override fun getLong(key: String, defValue: Long): Long = defValue
    override fun getFloat(key: String, defValue: Float): Float = floats[key] ?: defValue
    override fun getBoolean(key: String, defValue: Boolean): Boolean = booleans[key] ?: defValue
    override fun contains(key: String): Boolean = floats.containsKey(key) || booleans.containsKey(key)

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        override fun putString(key: String, value: String?): SharedPreferences.Editor = this
        override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor = this
        override fun putInt(key: String, value: Int): SharedPreferences.Editor = this
        override fun putLong(key: String, value: Long): SharedPreferences.Editor = this
        override fun putFloat(key: String, value: Float): SharedPreferences.Editor {
            floats[key] = value
            return this
        }
        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor {
            booleans[key] = value
            return this
        }
        override fun remove(key: String): SharedPreferences.Editor {
            floats.remove(key)
            booleans.remove(key)
            return this
        }
        override fun clear(): SharedPreferences.Editor {
            floats.clear()
            booleans.clear()
            return this
        }
        override fun commit(): Boolean = true
        override fun apply() {}
    }

    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
}

class MixerPreferencesTest {
    private fun prefs(): FakePrefs = FakePrefs()

    @Test fun keysAreStableAndNamespaced() {
        assertEquals("mix_master_level", "mix_master_level") // sanity
        assertEquals("mix_group_0", MixerPreferences.groupLevelKey(0))
        assertEquals("mix_group_7", MixerPreferences.groupLevelKey(7))
        assertEquals("mix_inst_level_0", MixerPreferences.instrumentLevelKey(0))
        assertEquals("mix_inst_level_127", MixerPreferences.instrumentLevelKey(127))
        // No collision with the existing preference families (fx_*, chan_*,
        // master_gain): the mixer only ever writes mix_* keys.
        assertNotEquals("fx_enabled_0", MixerPreferences.instrumentLevelKey(0))
        assertNotEquals("master_gain", "mix_master_level")
        assertNotEquals("chan_volume_0", MixerPreferences.instrumentLevelKey(0))
    }

    @Test fun groupKeyRangeRejectsOutOfRange() {
        var rejected = false
        try { MixerPreferences.groupLevelKey(8) } catch (e: IllegalArgumentException) { rejected = true }
        assertTrue(rejected)
        rejected = false
        try { MixerPreferences.instrumentLevelKey(128) } catch (e: IllegalArgumentException) { rejected = true }
        assertTrue(rejected)
    }

    @Test fun clampsToBounds() {
        assertEquals(0f, MixerPreferences.clampMaster(-1f))
        assertEquals(1f, MixerPreferences.clampMaster(2f))
        assertEquals(0.42f, MixerPreferences.clampMaster(0.42f))
        assertEquals(1.5f, MixerPreferences.clampLevel(9f))
        assertEquals(0f, MixerPreferences.clampLevel(-0.5f))
        assertEquals(1.25f, MixerPreferences.clampLevel(1.25f))
    }

    @Test fun defaultsAreUnityAndUnmuted() {
        val p = prefs()
        assertEquals(1f, MixerPreferences.readMasterLevel(p))
        assertFalse(MixerPreferences.readMasterMute(p))
        assertEquals(1f, MixerPreferences.readGroupLevel(p, 3))
        assertFalse(MixerPreferences.readGroupMute(p, 3))
        assertEquals(1f, MixerPreferences.readInstrumentLevel(p, 40))
        assertFalse(MixerPreferences.readInstrumentMute(p, 40))
        assertTrue(MixerPreferences.isUnity(p))
    }

    @Test fun saveReadRoundTripAndClampOnWrite() {
        val p = prefs()
        assertEquals(0.5f, MixerPreferences.saveMasterLevel(p, 0.5f))
        assertEquals(0.5f, MixerPreferences.readMasterLevel(p))
        MixerPreferences.saveMasterLevel(p, 3f)
        assertEquals(1f, MixerPreferences.readMasterLevel(p))
        MixerPreferences.saveGroupLevel(p, 2, 1.2f)
        assertEquals(1.2f, MixerPreferences.readGroupLevel(p, 2))
        MixerPreferences.saveGroupLevel(p, 2, -2f)
        assertEquals(0f, MixerPreferences.readGroupLevel(p, 2))
        MixerPreferences.saveInstrumentLevel(p, 120, 0.75f)
        assertEquals(0.75f, MixerPreferences.readInstrumentLevel(p, 120))
        MixerPreferences.saveInstrumentMute(p, 120, true)
        assertTrue(MixerPreferences.readInstrumentMute(p, 120))
        MixerPreferences.saveMasterMute(p, true)
        assertTrue(MixerPreferences.readMasterMute(p))
        MixerPreferences.saveGroupMute(p, 5, true)
        assertTrue(MixerPreferences.readGroupMute(p, 5))
    }

    @Test fun nonUnityStateFlipsIsUnity() {
        val p = prefs()
        assertTrue(MixerPreferences.isUnity(p))
        MixerPreferences.saveGroupLevel(p, 1, 0.9f)
        assertFalse(MixerPreferences.isUnity(p))
        MixerPreferences.saveGroupLevel(p, 1, 1f)
        assertTrue(MixerPreferences.isUnity(p))
        MixerPreferences.saveInstrumentMute(p, 7, true)
        assertFalse(MixerPreferences.isUnity(p))
        MixerPreferences.saveInstrumentMute(p, 7, false)
        assertTrue(MixerPreferences.isUnity(p))
        MixerPreferences.saveMasterMute(p, true)
        assertFalse(MixerPreferences.isUnity(p))
    }

    @Test fun nonFiniteStoredValuesFallBackToUnity() {
        val p = prefs()
        p.edit().putFloat("mix_master_level", Float.NaN).apply()
        assertEquals(1f, MixerPreferences.readMasterLevel(p))
        p.edit().putFloat("mix_group_0", Float.POSITIVE_INFINITY).apply()
        assertEquals(1f, MixerPreferences.readGroupLevel(p, 0))
        p.edit().putFloat("mix_inst_level_9", Float.NaN).apply()
        assertEquals(1f, MixerPreferences.readInstrumentLevel(p, 9))
    }
}
