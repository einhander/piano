package com.piano.sequencer

import android.content.Context
import android.content.SharedPreferences
import com.piano.sequencer.service.PlaybackService

/**
 * Persistence for the three-level audio mixer (master → group → instrument).
 *
 * Keys live in the shared "piano_prefs" store:
 *  - `mix_master_level`      Float [0,1.1]    (default 1.0)
 *  - `mix_master_mute`       Boolean          (default false)
 *  - `mix_group_level_<0..7>`  Float [0,1.1]  (default 1.0)
 *  - `mix_group_mute_<0..7>`   Boolean        (default false)
 *  - `mix_inst_level_<0..127>` Float [0,1.1]  (default 1.0)
 *  - `mix_inst_mute_<0..127>`  Boolean        (default false)
 *
 * Every key carries its role in its own name segment (`level_` / `mute_`).
 * The first cut of this file stored the group mute under bare `mix_group_<g>`
 * while the group level used `mix_group_<g>` too — one name, two types — and
 * a written group mute poisoned the level read (ClassCastException: Float →
 * Boolean at startup, unrecoverable via UI). Do not shorten these names.
 *
 * All reads are hostile-data safe: a value of the wrong type or a non-finite
 * float is deleted and falls back to the default, so a corrupted store can
 * never crash app start. `sanitize()` runs the same sweep over the whole
 * family once at load time and also removes the retired key formats
 * (`mix_<digit>`, `mix_mute_<digit>`).
 *
 * Only Main-visible channels (0..15) get default UI rows, but File-set
 * channels (16..127) are restorable through the same keys — the mixer screen
 * exposes them under their groups. Absent keys mean unity/unmuted — the
 * engine's legacy bypass path — so an untouched install keeps byte-identical
 * audio.
 */
object MixerPreferences {
    const val MASTER_MIN = 0f
    const val MASTER_MAX = 1.1f
    const val LEVEL_MIN = 0f
    const val LEVEL_MAX = 1.1f
    const val GROUP_COUNT = 8
    const val CHANNEL_COUNT = 128

    private const val MASTER_LEVEL = "mix_master_level"
    private const val MASTER_MUTE = "mix_master_mute"
    private const val GROUP_PREFIX = "mix_group_"
    private const val INST_PREFIX = "mix_inst_"
    private const val LEVEL_INFIX = "level_"
    private const val MUTE_INFIX = "mute_"

    fun clampMaster(level: Float): Float = level.coerceIn(MASTER_MIN, MASTER_MAX)
    fun clampLevel(level: Float): Float = level.coerceIn(LEVEL_MIN, LEVEL_MAX)

    fun groupLevelKey(group: Int): String {
        require(group in 0 until GROUP_COUNT)
        return "$GROUP_PREFIX$LEVEL_INFIX$group"
    }

    fun groupMuteKey(group: Int): String {
        require(group in 0 until GROUP_COUNT)
        return "$GROUP_PREFIX$MUTE_INFIX$group"
    }

    fun instrumentLevelKey(channel: Int): String {
        require(channel in 0 until CHANNEL_COUNT)
        return "$INST_PREFIX$LEVEL_INFIX$channel"
    }

    fun instrumentMuteKey(channel: Int): String {
        require(channel in 0 until CHANNEL_COUNT)
        return "$INST_PREFIX$MUTE_INFIX$channel"
    }

    // ── Hostile-data-safe primitives ──
    // A type mismatch means the stored value cannot be honoured: drop it and
    // return the default instead of letting SharedPreferences.cast kill the
    // caller (it used to crash MainActivity#restorePersistedState at startup).

    private fun getBooleanSafe(prefs: SharedPreferences, key: String): Boolean =
        try {
            prefs.getBoolean(key, false)
        } catch (e: ClassCastException) {
            prefs.edit().remove(key).apply()
            false
        }

    private fun getFloatSafe(prefs: SharedPreferences, key: String, def: Float): Float =
        try {
            val v = prefs.getFloat(key, def)
            if (v.isFinite()) v else def
        } catch (e: ClassCastException) {
            prefs.edit().remove(key).apply()
            def
        }

    fun readMasterLevel(prefs: SharedPreferences): Float =
        getFloatSafe(prefs, MASTER_LEVEL, 1f).let { clampMaster(it) }

    fun readMasterMute(prefs: SharedPreferences): Boolean =
        getBooleanSafe(prefs, MASTER_MUTE)

    fun readGroupLevel(prefs: SharedPreferences, group: Int): Float =
        getFloatSafe(prefs, groupLevelKey(group), 1f).let { clampLevel(it) }

    fun readGroupMute(prefs: SharedPreferences, group: Int): Boolean =
        getBooleanSafe(prefs, groupMuteKey(group))

    fun readInstrumentLevel(prefs: SharedPreferences, channel: Int): Float =
        getFloatSafe(prefs, instrumentLevelKey(channel), 1f).let { clampLevel(it) }

    fun readInstrumentMute(prefs: SharedPreferences, channel: Int): Boolean =
        getBooleanSafe(prefs, instrumentMuteKey(channel))

    fun saveMasterLevel(prefs: SharedPreferences, level: Float): Float {
        val clamped = clampMaster(level)
        prefs.edit().putFloat(MASTER_LEVEL, clamped).apply()
        return clamped
    }

    fun saveMasterMute(prefs: SharedPreferences, mute: Boolean) {
        prefs.edit().putBoolean(MASTER_MUTE, mute).apply()
    }

    fun saveGroupLevel(prefs: SharedPreferences, group: Int, level: Float): Float {
        val clamped = clampLevel(level)
        prefs.edit().putFloat(groupLevelKey(group), clamped).apply()
        return clamped
    }

    fun saveGroupMute(prefs: SharedPreferences, group: Int, mute: Boolean) {
        prefs.edit().putBoolean(groupMuteKey(group), mute).apply()
    }

    fun saveInstrumentLevel(prefs: SharedPreferences, channel: Int, level: Float): Float {
        val clamped = clampLevel(level)
        prefs.edit().putFloat(instrumentLevelKey(channel), clamped).apply()
        return clamped
    }

    fun saveInstrumentMute(prefs: SharedPreferences, channel: Int, mute: Boolean) {
        prefs.edit().putBoolean(instrumentMuteKey(channel), mute).apply()
    }

    private enum class Kind { LEVEL, MUTE }

    private val CURRENT_TYPES: Map<String, Kind> = buildMap {
        put(MASTER_LEVEL, Kind.LEVEL); put(MASTER_MUTE, Kind.MUTE)
        for (g in 0 until GROUP_COUNT) { put(groupLevelKey(g), Kind.LEVEL); put(groupMuteKey(g), Kind.MUTE) }
        for (ch in 0 until CHANNEL_COUNT) { put(instrumentLevelKey(ch), Kind.LEVEL); put(instrumentMuteKey(ch), Kind.MUTE) }
    }

    /**
     * One-time sweep at load. For each retired key format (the first release
     * shared `mix_group_<g>` between the group level and the group mute —
     * the collision behind the 23.12 startup crash; defensive: stray
     * `mix_<n>` / `mix_mute_<n>` variants): migrate the value to the current
     * key when that slot is still empty, then remove the old key. Current
     * keys holding a wrong type or a non-finite float are removed, so a
     * corrupted store can never crash startup again. Unknown `mix_*` names
     * are left alone (forward compatibility). Returns the number of keys
     * migrated-or-pruned.
     */
    fun sanitize(prefs: SharedPreferences): Int {
        val all = prefs.all
        val ed = prefs.edit()
        var cleaned = 0
        for ((key, value) in all) {
            if (!key.startsWith("mix_")) continue
            val expect = CURRENT_TYPES[key]
            if (expect != null) {
                val ok = when (expect) {
                    Kind.LEVEL -> value is Float && value.isFinite()
                    Kind.MUTE -> value is Boolean
                }
                if (!ok) { ed.remove(key); cleaned++ }
                continue
            }
            val tail = key.removePrefix(GROUP_PREFIX)
            when {
                key.startsWith(GROUP_PREFIX) && tail.isNotEmpty() && tail.all(Char::isDigit) -> {
                    // Retired dual-use group key: route by the value's type.
                    val g = tail.toInt()
                    if (g in 0 until GROUP_COUNT) {
                        if (value is Boolean && !all.containsKey(groupMuteKey(g)))
                            ed.putBoolean(groupMuteKey(g), value)
                        if (value is Float && value.isFinite() && !all.containsKey(groupLevelKey(g)))
                            ed.putFloat(groupLevelKey(g), value)
                    }
                    ed.remove(key); cleaned++
                }
                key.startsWith("mix_mute_") -> {
                    val n = key.removePrefix("mix_mute_").toIntOrNull() ?: -1
                    if (n in 0 until CHANNEL_COUNT && value is Boolean &&
                        !all.containsKey(instrumentMuteKey(n)))
                        ed.putBoolean(instrumentMuteKey(n), value)
                    ed.remove(key); cleaned++
                }
                key.length > 4 && key.substring(4).all(Char::isDigit) -> {
                    val n = key.removePrefix("mix_").toIntOrNull() ?: -1
                    if (n in 0 until CHANNEL_COUNT && value is Float && value.isFinite() &&
                        !all.containsKey(instrumentLevelKey(n)))
                        ed.putFloat(instrumentLevelKey(n), value)
                    ed.remove(key); cleaned++
                }
                else -> { /* unknown mix_* name: leave untouched */ }
            }
        }
        if (cleaned > 0) ed.apply()
        return cleaned
    }

    /** Push the persisted mixer state into the engine (worker thread). */
    fun applyAll(prefs: SharedPreferences, svc: PlaybackService) {
        svc.setMixerMasterLevel(readMasterLevel(prefs))
        svc.setMixerMasterMute(readMasterMute(prefs))
        for (g in 0 until GROUP_COUNT) {
            svc.setMixerGroupLevel(g, readGroupLevel(prefs, g))
            svc.setMixerGroupMute(g, readGroupMute(prefs, g))
        }
        for (ch in 0 until CHANNEL_COUNT) {
            svc.setMixerInstrumentLevel(ch, readInstrumentLevel(prefs, ch))
            svc.setMixerInstrumentMute(ch, readInstrumentMute(prefs, ch))
        }
    }

    /** True when the stored state equals the engine's bypass state. */
    fun isUnity(prefs: SharedPreferences): Boolean {
        if (readMasterMute(prefs) || readMasterLevel(prefs) != 1f) return false
        for (g in 0 until GROUP_COUNT) {
            if (readGroupMute(prefs, g) || readGroupLevel(prefs, g) != 1f) return false
        }
        for (ch in 0 until CHANNEL_COUNT) {
            if (readInstrumentMute(prefs, ch) || readInstrumentLevel(prefs, ch) != 1f) return false
        }
        return true
    }

    /**
     * Load persisted state into the engine at startup. Self-healing: a
     * corrupted store must never take the app down (the original crash was
     * an uncaught ClassCastException out of isUnity here).
     */
    fun loadIntoEngine(context: Context, svc: PlaybackService) {
        val prefs = context.getSharedPreferences("piano_prefs", Context.MODE_PRIVATE)
        try {
            sanitize(prefs)
            if (!isUnity(prefs)) applyAll(prefs, svc)
        } catch (t: Throwable) {
            AppLogger.warn("MixerPreferences", "Mixer state load skipped: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * Same pipeline without the engine, over a given store — the seam the
     * unit tests exercise (a corrupted store must survive sanitize+isUnity+
     * applyAll without throwing, which is exactly the crash path above).
     */
    fun applyAllInto(prefs: SharedPreferences) {
        sanitize(prefs)
        if (isUnity(prefs)) return
        readMasterLevel(prefs); readMasterMute(prefs)
        for (g in 0 until GROUP_COUNT) { readGroupLevel(prefs, g); readGroupMute(prefs, g) }
        for (ch in 0 until CHANNEL_COUNT) { readInstrumentLevel(prefs, ch); readInstrumentMute(prefs, ch) }
    }

    /** Persist one absolute channel level + mute exactly as set from the UI. */
    fun writeInstrumentState(
        prefs: SharedPreferences,
        channel: Int,
        level: Float,
        mute: Boolean,
    ): Float {
        val clamped = clampLevel(level)
        prefs.edit()
            .putFloat(instrumentLevelKey(channel), clamped)
            .putBoolean(instrumentMuteKey(channel), mute)
            .apply()
        return clamped
    }

    /** Reset every level to unity and every mute off, in one edit. */
    fun resetAll(prefs: SharedPreferences) {
        val ed = prefs.edit()
        ed.putFloat(MASTER_LEVEL, 1f).putBoolean(MASTER_MUTE, false)
        for (g in 0 until GROUP_COUNT) {
            ed.putFloat(groupLevelKey(g), 1f).putBoolean(groupMuteKey(g), false)
        }
        for (ch in 0 until CHANNEL_COUNT) {
            ed.putFloat(instrumentLevelKey(ch), 1f).putBoolean(instrumentMuteKey(ch), false)
        }
        ed.apply()
    }

    /**
     * Remove stored levels/mutes for channels and groups the sequencer no
     * longer uses (keep-sets come from MixerSections; group 0 = Main is
     * always kept and the master is never touched). Returns true when any
     * key was removed, so callers can decide whether to re-apply the store
     * to the engine.
     */
    fun purgeUnused(prefs: SharedPreferences, keepChannels: Set<Int>, keepGroups: Set<Int>): Boolean {
        val all = prefs.all
        val ed = prefs.edit()
        var removed = 0
        for (ch in 0 until CHANNEL_COUNT) {
            if (ch in keepChannels) continue
            for (key in listOf(instrumentLevelKey(ch), instrumentMuteKey(ch))) {
                if (all.containsKey(key)) { ed.remove(key); removed++ }
            }
        }
        for (g in 0 until GROUP_COUNT) {
            if (g in keepGroups) continue
            for (key in listOf(groupLevelKey(g), groupMuteKey(g))) {
                if (all.containsKey(key)) { ed.remove(key); removed++ }
            }
        }
        if (removed > 0) ed.apply()
        return removed > 0
    }

    fun read(context: Context, block: (SharedPreferences) -> Unit) {
        block(context.getSharedPreferences("piano_prefs", Context.MODE_PRIVATE))
    }
}
