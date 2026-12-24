package com.piano.sequencer

import android.content.Context
import com.piano.sequencer.midi.MODE_FILE
import com.piano.sequencer.midi.TRACK_INSTRUMENT_MAIN
import com.piano.sequencer.midi.FileInstrumentSetStore
import com.piano.sequencer.midi.MidiFileMappingStore as MappingStore
import com.piano.sequencer.midi.MidiInitialPrograms
import com.piano.sequencer.midi.SequencerCell
import com.piano.sequencer.midi.resolveTrackRoute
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
 * A track routed to MAIN plays on the Main channels (local 0..15) and is a
 * Main-section row; any other FILE route sounds on base + local, so
 * [audibleChannels] translates the file's note channels into the engine
 * channels that actually carry its sound — the old code matched local
 * channels against engine channels, and a file playing its tracks 1..5 on
 * base 16 showed (and kept settings for) engine channels 1..5, another
 * section's rows (owner report 24.12: per-instrument faders and mute of a
 * file card did nothing).
 *
 * Channels shown = the channels the file actually plays (audible engine
 * channels), plus any channel of the set's range the user picked; if the
 * file cannot be parsed, the whole 16-channel range shows, so a broken file
 * never silently strips a section the app believes is in use. The group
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
    /** Engine channels the policy says carry sound here (main: routes landing 0..15; file: base + local of FILE-routed tracks). */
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
            val audible = audibleChannels(cell, local, sets)
            if (set == null) {
                mainUsed.addAll(audible)
                continue
            }
            // A referenced set always defines its section, even when this
            // cell parses to nothing (broken/unreadable file): an empty
            // `used` means the display falls back to the full range.
            bySet.getOrPut(set.id) { HashSet() }.addAll(audible.filter { it > 15 })
            mainUsed.addAll(audible.filter { it in 0..15 })
        }
        val out = ArrayList<MixerSection>()
        out.add(MixerSection(0, mainLabel, fileSet = false, used = mainUsed, fullRange = (0..15).toSet()))
        sets.sortedBy { it.channelBase }.forEach { set ->
            // An unreferenced set defines no section: the removal path deletes it;
            // until then it must not resurrect a mixer row.
            val usedEngine = bySet[set.id] ?: return@forEach
            val base = set.channelBase
            out.add(
                MixerSection(
                    group = base / 16,
                    label = set.name,
                    fileSet = true,
                    used = usedEngine,   // already engine channels (base + local)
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

    /**
     * Engine channels a cell's MIDI file actually sounds on, per the same
     * routing policy the player applies ([resolveTrackRoute]):
     *   explicit MAIN choice          -> Main, engine ch = local channel
     *   FILE / unset choice          -> base + local (set's channelBase)
     *   no explicit track selection   -> all note channels follow the set
     *     (null selection means "all tracks", the controller's own reading)
     *   no track channel entry        -> cell.channel remap, else no route
     * Unresolvable routes (base out of 16..240 or off the 16 boundary, base
     * above the 128-channel synth, missing channel) drop the channel — the
     * player stays silent there too. A cell without a set is all-Main.
     */
    fun audibleChannels(
        cell: SequencerCell,
        used: Set<Int>,
        sets: List<FileInstrumentSetStore.InstrumentSet>,
    ): Set<Int> {
        val set = cell.instrumentSetId?.let { id -> sets.firstOrNull { it.id == id } }
            ?: return used.filter { it in 0..15 }.toSet()
        val out = HashSet<Int>()
        val tracks = cell.selectedTracks
        if (tracks == null) {
            // "All tracks": every used channel follows the cell's set — FILE
            // route by default (the same reading resolveSelection gives).
            for (lc in used) {
                val engine = resolveTrackRoute(lc, true, set.channelBase)
                if (engine in 0..127) out.add(engine)
            }
            return out
        }
        for (track in tracks) {
            val choice = cell.trackInstrumentSets[track]
            val lc = cell.trackChannels[track] ?: cell.channel.takeIf { it in 0..15 } ?: continue
            if (!used.contains(lc)) continue
            val fileSource = choice != TRACK_INSTRUMENT_MAIN
            val engine = resolveTrackRoute(lc, fileSource, set.channelBase)
            if (engine in 0..127) out.add(engine)
        }
        return out
    }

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
     *  policy is its audible channels, falling back to the whole range when
     *  the file cannot be parsed. picked lets the user add any channel of
     *  the card's range — the one hide/show policy, the Main card's shape. */
    fun displayChannels(section: MixerSection, picked: Set<Int>): Set<Int> {
        val policy = when {
            !section.fileSet -> section.fullRange
            section.used.isNotEmpty() -> section.used
            else -> section.fullRange
        }
        return policy + picked.filter { it in section.fullRange }
    }

    /**
     * Channel keys whose mix settings survive the purge: every live
     * section's full engine range plus what the sections display. Widening
     * to the full range is deliberate — purging from a derived audible set
     * re-wrote user settings whenever the note parse disagreed with the
     * routing, and a wrong derivation silently destroys stored state (owner
     * 24.12: a file card's per-instrument settings kept vanishing after
     * leaving the screen). A dead group's channels still leave with its row.
     */
    fun keepChannels(sections: List<MixerSection>, picked: Set<Int>): Set<Int> {
        val keep = HashSet<Int>()
        for (s in sections) {
            keep.addAll(s.fullRange)
            keep.addAll(displayChannels(s, picked))
        }
        return keep
    }

    /** Group keys that survive the purge: main always, plus every live file group. */
    fun keepGroups(sections: List<MixerSection>): Set<Int> = sections.map { it.group }.toSet()
}
