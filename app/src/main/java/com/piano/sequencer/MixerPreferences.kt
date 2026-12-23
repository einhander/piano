package com.piano.sequencer

import android.content.Context
import android.content.SharedPreferences
import com.piano.sequencer.service.PlaybackService

/**
 * Persistence for the three-level audio mixer (master → group → instrument).
 *
 * Keys live in the shared "piano_prefs" store:
 *  - `mix_master_level`  Float [0,1]   (default 1.0)
 *  - `mix_master_mute`   Boolean       (default false)
 *  - `mix_group_level_<0..7>`  Float [0,1.5] (default 1.0)
 *  - `mix_group_mute_<0..7>`   Boolean       (default false)
 *  - `mix_inst_level_<0..127>` Float [0,1.5] (default 1.0)
 *  - `mix_inst_mute_<0..127>`  Boolean       (default false)
 *
 * Only Main-visible channels (0..15) get UI rows, but File-set channels
 * (16..127) are restorable through the same keys, so a mixer ride on a MIDI
 * file channel survives a restart even though no screen edits it yet.
 * Absent keys mean unity/unmuted — the engine's legacy bypass path — so an
 * untouched install keeps byte-identical audio.
 */
object MixerPreferences {
    const val MASTER_MIN = 0f
    const val MASTER_MAX = 1f
    const val LEVEL_MIN = 0f
    const val LEVEL_MAX = 1.5f
    const val GROUP_COUNT = 8
    const val CHANNEL_COUNT = 128

    private const val MASTER_LEVEL = "mix_master_level"
    private const val MASTER_MUTE = "mix_master_mute"
    private const val GROUP_PREFIX = "mix_group_"
    private const val INST_PREFIX = "mix_inst_"

    fun clampMaster(level: Float): Float = level.coerceIn(MASTER_MIN, MASTER_MAX)
    fun clampLevel(level: Float): Float = level.coerceIn(LEVEL_MIN, LEVEL_MAX)

    fun groupLevelKey(group: Int): String {
        require(group in 0 until GROUP_COUNT)
        return "$GROUP_PREFIX$group"
    }

    fun instrumentLevelKey(channel: Int): String {
        require(channel in 0 until CHANNEL_COUNT)
        return "${INST_PREFIX}level_$channel"
    }

    fun readMasterLevel(prefs: SharedPreferences): Float =
        prefs.getFloat(MASTER_LEVEL, 1f).let { if (it.isFinite()) clampMaster(it) else 1f }

    fun readMasterMute(prefs: SharedPreferences): Boolean =
        prefs.getBoolean(MASTER_MUTE, false)

    fun readGroupLevel(prefs: SharedPreferences, group: Int): Float =
        prefs.getFloat(groupLevelKey(group), 1f).let { if (it.isFinite()) clampLevel(it) else 1f }

    fun readGroupMute(prefs: SharedPreferences, group: Int): Boolean =
        prefs.getBoolean("$GROUP_PREFIX$group", false)

    fun readInstrumentLevel(prefs: SharedPreferences, channel: Int): Float =
        prefs.getFloat(instrumentLevelKey(channel), 1f).let { if (it.isFinite()) clampLevel(it) else 1f }

    fun readInstrumentMute(prefs: SharedPreferences, channel: Int): Boolean =
        prefs.getBoolean("${INST_PREFIX}mute_$channel", false)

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
        prefs.edit().putBoolean("$GROUP_PREFIX$group", mute).apply()
    }

    fun saveInstrumentLevel(prefs: SharedPreferences, channel: Int, level: Float): Float {
        val clamped = clampLevel(level)
        prefs.edit().putFloat(instrumentLevelKey(channel), clamped).apply()
        return clamped
    }

    fun saveInstrumentMute(prefs: SharedPreferences, channel: Int, mute: Boolean) {
        prefs.edit().putBoolean("${INST_PREFIX}mute_$channel", mute).apply()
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

    fun read(context: Context, block: (SharedPreferences) -> Unit) {
        block(context.getSharedPreferences("piano_prefs", Context.MODE_PRIVATE))
    }
}
