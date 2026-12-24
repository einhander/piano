package com.piano.sequencer

import android.content.Context
import com.piano.sequencer.midi.MODE_FILE
import com.piano.sequencer.midi.FileInstrumentSetStore
import com.piano.sequencer.midi.MidiFileMappingStore as MappingStore
import com.piano.sequencer.midi.MidiInitialPrograms
import com.piano.sequencer.midi.SequencerCell
import java.io.File

/**
 * One mixer section: the engine group it rides (group = channelBase / 16;
 * the engine maps channels to groups by /16, so a 16-aligned file set can
 * never straddle two groups) plus the channels worth showing.
 *
 * Main section (group 0): always shows its full 16-channel set (channels
 * 0..15, the built-in instruments) — the Instruments screen treats Main as a
 * permanent set and the user expects its channels visible there too; a card
 * that can go empty after a file steals its only routing looks broken. Cells
 * that route to MAIN are still tracked in [MixerSection.used] (purge and
 * labels), and ✕ hides a Main channel while keeping its settings (picker
 * brings it back). A file set assigned to a cell owns its group exclusively
 * (the Instruments-screen set model), so anything the file uses never leaks
 * into the Main section.
 *
 * File sections: one per file set still referenced by a content-bearing cell.
 * Channels shown = the channels the file actually plays (parsed note events),
 * plus any channel of the set's range the user picked; if the file cannot be
 * parsed, the whole 16-channel range shows, so a broken file never silently
 * strips a section the app believes is in use. The group
 * fader for a file section is always shown: the file as a whole stays tunable.
 *
 * A group with no referenced set is neither shown nor kept: its stored levels
 * are purged (MixerPreferences.purgeUnused), so a recycled channelBase can
 * never inherit the previous file's mix.
 */
data class MixerSection(
    val group: Int,
    val label: String,
    val fileSet: Boolean,
    /** Channels the policy says are audible (main: cells routing here; file: note channels shifted to the set base). */
    val used: Set<Int>,
    /** Full engine range of the section: main 0..15, file set channelBase..+15. */
    val fullRange: Set<Int>,
)

/** Which sections the sequencer currently defines, derived from persisted state. */
object MixerSections {

    /** Pure core: no Android, JVM-testable. [usedOf] = note channels of a cell's MIDI file. */
    fun sectionsFrom(
        cells: List<SequencerCell>,
        sets: List<FileInstrumentSetStore.InstrumentSet>,
        usedOf: (SequencerCell) -> Set<Int>,
        mainLabel: String,
    ): List<MixerSection> {
        val mainUsed = HashSet<Int>()
        val bySet = HashMap<String, MutableSet<Int>>()
        for (cell in cells) {
            if (cell.mode != MODE_FILE || !cell.hasContent()) continue
            val local = usedOf(cell).filter { it in 0..15 }.toSet()
            val set = cell.instrumentSetId?.let { id -> sets.firstOrNull { it.id == id } }
            if (set == null) mainUsed.addAll(local)
            else bySet.getOrPut(set.id) { HashSet() }.addAll(local)
        }
        val out = ArrayList<MixerSection>()
        out.add(MixerSection(0, mainLabel, fileSet = false, used = mainUsed, fullRange = (0..15).toSet()))
        sets.sortedBy { it.channelBase }.forEach { set ->
            // An unreferenced set defines no section: the removal path deletes it;
            // until then it must not resurrect a mixer row.
            val usedLocal = bySet[set.id] ?: return@forEach
            val base = set.channelBase
            out.add(
                MixerSection(
                    group = base / 16,
                    label = set.name,
                    fileSet = true,
                    used = usedLocal.map { base + it }.toSet(),
                    fullRange = (base until base + 16).toSet(),
                )
            )
        }
        return out
    }

    /** Live sections from the persisted stores. Blank label: callers that only need the keep-sets. */
    fun active(context: Context, mainLabel: String = ""): List<MixerSection> =
        sectionsFrom(
            cells = MappingStore.get(context).all(),
            sets = FileInstrumentSetStore.get(context).all(),
            usedOf = ::usedChannelsOf,
            mainLabel = mainLabel,
        )

    /** Note channels of a cell's file; empty when there is no readable file. */
    fun usedChannelsOf(cell: SequencerCell): Set<Int> {
        if (cell.filePath.isEmpty() || cell.isMp3) return emptySet()
        return try {
            MidiInitialPrograms.channelsUsed(File(cell.filePath))
        } catch (_: Throwable) {
            emptySet()
        }
    }

    /** Channels to paint for a section: policy ∪ picked. Main's policy is its
     *  full set (owner 24.12: an empty Main card looks broken); a file's
     *  policy is its note channels, falling back to the whole range when the
     *  file cannot be parsed. picked lets the user add any channel of the
     *  card's range — the one hide/show policy, the Main card's shape. */
    fun displayChannels(section: MixerSection, picked: Set<Int>): Set<Int> {
        val policy = when {
            !section.fileSet -> section.fullRange
            section.used.isNotEmpty() -> section.used
            else -> section.fullRange
        }
        return policy + picked.filter { it in section.fullRange }
    }

    /** Channel keys whose mix settings survive the purge: exactly what the sections display. */
    fun keepChannels(sections: List<MixerSection>, picked: Set<Int>): Set<Int> {
        val keep = HashSet<Int>()
        for (s in sections) keep.addAll(displayChannels(s, picked))
        return keep
    }

    /** Group keys that survive the purge: main always, plus every live file group. */
    fun keepGroups(sections: List<MixerSection>): Set<Int> = sections.map { it.group }.toSet()
}
