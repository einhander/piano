package com.piano.sequencer

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * In-memory SharedPreferences storing one value per key, exactly like the
 * real store: `getFloat` on a key that holds a Boolean throws
 * ClassCastException, and vice versa — the behaviour that crashed app start
 * when the group mute and the group level shared one key name.
 */
private class FakePrefs : SharedPreferences {
    private val values = HashMap<String, Any>()

    /** Seed raw storage bypassing the type checks (for corruption tests). */
    fun putRaw(key: String, value: Any) { values[key] = value }

    override fun getAll(): MutableMap<String, *> = HashMap(values)
    override fun getString(key: String, defValue: String?): String? =
        values[key] as? String ?: defValue
    override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = null
    override fun getInt(key: String, defValue: Int): Int =
        (values[key] as? Int) ?: (values[key] as? Float)?.toInt() ?: defValue
    override fun getLong(key: String, defValue: Long): Long =
        (values[key] as? Long) ?: (values[key] as? Float)?.toLong() ?: defValue

    @Suppress("UNCHECKED_CAST")
    override fun getFloat(key: String, defValue: Float): Float = when (val v = values[key]) {
        is Float -> v
        is Boolean -> throw ClassCastException("Cannot cast $v to Float")
        else -> defValue
    }

    @Suppress("UNCHECKED_CAST")
    override fun getBoolean(key: String, defValue: Boolean): Boolean = when (val v = values[key]) {
        is Boolean -> v
        is Float -> throw ClassCastException("Cannot cast $v to Boolean")
        else -> defValue
    }

    override fun contains(key: String): Boolean = values.containsKey(key)

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        override fun putString(key: String, value: String?): SharedPreferences.Editor { values[key] = value!!; return this }
        override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor = this
        override fun putInt(key: String, value: Int): SharedPreferences.Editor { values[key] = value; return this }
        override fun putLong(key: String, value: Long): SharedPreferences.Editor { values[key] = value; return this }
        override fun putFloat(key: String, value: Float): SharedPreferences.Editor { values[key] = value; return this }
        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor { values[key] = value; return this }
        override fun remove(key: String): SharedPreferences.Editor { values.remove(key); return this }
        override fun clear(): SharedPreferences.Editor { values.clear(); return this }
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
        assertEquals("mix_group_level_0", MixerPreferences.groupLevelKey(0))
        assertEquals("mix_group_level_7", MixerPreferences.groupLevelKey(7))
        assertEquals("mix_group_mute_0", MixerPreferences.groupMuteKey(0))
        assertEquals("mix_group_mute_7", MixerPreferences.groupMuteKey(7))
        assertEquals("mix_inst_level_0", MixerPreferences.instrumentLevelKey(0))
        assertEquals("mix_inst_level_127", MixerPreferences.instrumentLevelKey(127))
        assertEquals("mix_inst_mute_0", MixerPreferences.instrumentMuteKey(0))
        assertEquals("mix_inst_mute_127", MixerPreferences.instrumentMuteKey(127))
        // The regression: a mute write must never poison the level read —
        // every level and mute key differs in its role segment.
        assertNotEquals(MixerPreferences.groupLevelKey(0), MixerPreferences.groupMuteKey(0))
        assertNotEquals(MixerPreferences.instrumentLevelKey(0), MixerPreferences.instrumentMuteKey(0))
        assertNotEquals("mix_group_0", MixerPreferences.groupLevelKey(0))
        assertNotEquals("mix_group_0", MixerPreferences.groupMuteKey(0))
        // No collision with other preference families (fx_*, chan_*, master_gain).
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
        assertEquals(1.1f, MixerPreferences.clampMaster(2f))
        assertEquals(0.42f, MixerPreferences.clampMaster(0.42f))
        assertEquals(1.1f, MixerPreferences.clampMaster(1.1f))
        assertEquals(1.1f, MixerPreferences.clampLevel(9f))
        assertEquals(0f, MixerPreferences.clampLevel(-0.5f))
        assertEquals(1.05f, MixerPreferences.clampLevel(1.05f))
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
        assertEquals(1.1f, MixerPreferences.readMasterLevel(p))
        MixerPreferences.saveMasterLevel(p, 1.1f)
        assertEquals(1.1f, MixerPreferences.readMasterLevel(p))
        MixerPreferences.saveGroupLevel(p, 2, 1.2f)
        assertEquals(1.1f, MixerPreferences.readGroupLevel(p, 2))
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

    @Test fun muteAndLevelCoexistOnDistinctKeys() {
        // The crash scenario from 23.12: write a group mute, then read the
        // group level. With the retired shared key this threw ClassCastException
        // (Boolean stored where the reader expected Float — or the mirror of
        // it, Float stored where getBoolean was called during isUnity).
        val p = prefs()
        MixerPreferences.saveGroupMute(p, 0, true)
        assertEquals(1f, MixerPreferences.readGroupLevel(p, 0))
        assertTrue(MixerPreferences.readGroupMute(p, 0))
        MixerPreferences.saveGroupLevel(p, 0, 0.3f)
        assertEquals(0.3f, MixerPreferences.readGroupLevel(p, 0))
        assertTrue(MixerPreferences.readGroupMute(p, 0))
        assertFalse(MixerPreferences.isUnity(p))   // must not throw
        MixerPreferences.applyAllInto(p)           // must not throw
    }

    @Test fun wrongTypedStoredValueSelfHeals() {
        val p = prefs()
        // A Float living where a Boolean is read (the retired-layout store).
        p.putRaw(MixerPreferences.groupMuteKey(2), 0.7f)
        assertFalse(MixerPreferences.readGroupMute(p, 2))
        assertFalse(p.contains(MixerPreferences.groupMuteKey(2)))  // repaired
        // And the mirror case: Boolean where a Float is read.
        p.putRaw(MixerPreferences.instrumentLevelKey(9), true)
        assertEquals(1f, MixerPreferences.readInstrumentLevel(p, 9))
        assertFalse(p.contains(MixerPreferences.instrumentLevelKey(9)))
    }

    @Test fun sanitizeRemovesRetiredCorruptAndAlienMixKeys() {
        val p = prefs()
        val retiredGroupMute = "mix_group_5"                 // retired: bare group key
        val retiredInstMute = "mix_mute_5"                    // retired: instrument mute
        val retiredInstLevel = "mix_5"                        // retired: instrument level
        p.putRaw(retiredGroupMute, true)
        p.putRaw(retiredInstMute, true)
        p.putRaw(retiredInstLevel, 0.5f)
        p.putRaw("mix_inst_level_3", "not-a-float-any-more") // alien type
        p.putRaw("mix_master_level", Float.NaN)               // non-finite float
        p.putRaw("mix_group_level_1", 0.4f)                   // valid, must survive
        p.putRaw("not_ours", 1)                               // outside family: untouched
        val removed = MixerPreferences.sanitize(p)
        assertEquals(5, removed)
        assertFalse(p.contains(retiredGroupMute))
        assertFalse(p.contains(retiredInstMute))
        assertFalse(p.contains(retiredInstLevel))
        assertFalse(p.contains("mix_inst_level_3"))
        assertFalse(p.contains("mix_master_level"))           // NaN purged → default
        assertEquals(0.4f, MixerPreferences.readGroupLevel(p, 1))
        assertTrue(p.contains("not_ours"))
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
        p.putRaw("mix_master_level", Float.NaN)
        assertEquals(1f, MixerPreferences.readMasterLevel(p))
        p.putRaw(MixerPreferences.groupLevelKey(0), Float.POSITIVE_INFINITY)
        assertEquals(1f, MixerPreferences.readGroupLevel(p, 0))
        p.putRaw(MixerPreferences.instrumentLevelKey(9), Float.NEGATIVE_INFINITY)
        assertEquals(1f, MixerPreferences.readInstrumentLevel(p, 9))
    }

    @Test fun writeInstrumentStatePersistsBothFieldsInOneEdit() {
        val p = prefs()
        val level = MixerPreferences.writeInstrumentState(p, 42, 0.6f, true)
        assertEquals(0.6f, level)
        assertEquals(0.6f, MixerPreferences.readInstrumentLevel(p, 42))
        assertTrue(MixerPreferences.readInstrumentMute(p, 42))
        MixerPreferences.writeInstrumentState(p, 42, 1.2f, false)
        assertEquals(1.1f, MixerPreferences.readInstrumentLevel(p, 42))
        assertFalse(MixerPreferences.readInstrumentMute(p, 42))
    }

    @Test fun resetAllClearsEveryNonUnityState() {
        val p = prefs()
        MixerPreferences.saveMasterMute(p, true)
        MixerPreferences.saveGroupLevel(p, 3, 0.2f)
        MixerPreferences.saveInstrumentLevel(p, 100, 0.0f)
        MixerPreferences.saveInstrumentMute(p, 100, true)
        assertFalse(MixerPreferences.isUnity(p))
        MixerPreferences.resetAll(p)
        assertTrue(MixerPreferences.isUnity(p))
        assertEquals(1f, MixerPreferences.readGroupLevel(p, 3))
    }

    @Test fun purgeUnusedRemovesOnlyOutsideKeepSets() {
        val p = prefs()
        MixerPreferences.saveMasterLevel(p, 0.6f)
        MixerPreferences.saveGroupLevel(p, 0, 0.4f)    // main group: kept by group keep-set
        MixerPreferences.saveGroupLevel(p, 2, 0.3f)    // not used: purged
        MixerPreferences.saveGroupMute(p, 2, true)
        MixerPreferences.saveInstrumentLevel(p, 0, 0.9f)   // kept channel
        MixerPreferences.saveInstrumentMute(p, 20, true)   // channel outside keep: purged
        MixerPreferences.saveInstrumentLevel(p, 20, 0.2f)
        val changed = MixerPreferences.purgeUnused(p, keepChannels = setOf(0), keepGroups = setOf(0))
        assertTrue(changed)
        assertEquals(0.6f, MixerPreferences.readMasterLevel(p))          // master untouched
        assertEquals(0.4f, MixerPreferences.readGroupLevel(p, 0))
        assertEquals(1f, MixerPreferences.readGroupLevel(p, 2))          // purged -> default unity
        assertFalse(p.contains(MixerPreferences.groupMuteKey(2)))
        assertEquals(0.9f, MixerPreferences.readInstrumentLevel(p, 0))
        assertFalse(p.contains(MixerPreferences.instrumentMuteKey(20)))
        assertFalse(p.contains(MixerPreferences.instrumentLevelKey(20)))
        // Idempotent: nothing left to purge.
        assertFalse(MixerPreferences.purgeUnused(p, keepChannels = setOf(0), keepGroups = setOf(0)))
    }
}
