package com.piano.sequencer

import com.piano.sequencer.midi.MODE_CHORD
import com.piano.sequencer.midi.FileInstrumentSetStore.InstrumentSet
import com.piano.sequencer.midi.SequencerCell
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure section policy: what the mixer shows and what the purge keeps.
 * No Android here — usedChannels comes from an injected lambda, mirroring
 * MixerSections.active's file parser.
 */
class MixerSectionsTest {

    private fun cell(id: Int, setId: String? = null, filePath: String = "f$id.mid",
                     mode: String = "FILE",
                     selectedTracks: List<Int>? = null,
                     trackChannels: Map<Int, Int> = emptyMap(),
                     trackInstrumentSets: Map<Int, String> = emptyMap()) =
        SequencerCell(id = id, filePath = filePath, instrumentSetId = setId, mode = mode,
            selectedTracks = selectedTracks, trackChannels = trackChannels,
            trackInstrumentSets = trackInstrumentSets)

    private fun set(id: String, base: Int, name: String = "$id instruments") =
        InstrumentSet(id = id, name = name, programs = List(16) { 0 }, channelBase = base)

    private fun sections(
        cells: List<SequencerCell>,
        sets: List<InstrumentSet>,
        used: Map<Int, Set<Int>>,
    ) = MixerSections.sectionsFrom(cells, sets, { c -> used[c.id] ?: emptySet() }, "Main")

    @Test fun emptySequencerYieldsMainOnly() {
        val s = sections(emptyList(), emptyList(), emptyMap())
        assertEquals(1, s.size)
        assertEquals(0, s[0].group)
        assertFalse(s[0].fileSet)
        assertEquals((0..15).toSet(), s[0].fullRange)
        assertTrue(s[0].used.isEmpty())
    }

    @Test fun fileCellsBecomeTheirOwnSectionsShiftedToBase() {
        val cells = listOf(cell(1, "A"), cell(2, "B"))
        val sets = listOf(set("A", 48), set("B", 16))
        val s = sections(cells, sets, mapOf(1 to setOf(0, 4), 2 to setOf(9)))
        assertEquals(3, s.size)
        val a = s.first { it.label == "A instruments" }
        assertEquals(3, a.group)   // 48/16
        assertTrue(a.fileSet)
        assertEquals(setOf(48, 52), a.used)
        assertEquals((48 until 64).toSet(), a.fullRange)
        val b = s.first { it.label == "B instruments" }
        assertEquals(1, b.group)
        assertEquals(setOf(25), b.used)
        // Main has nothing of its own here.
        assertTrue(s.first { !it.fileSet }.used.isEmpty())
    }

    @Test fun chordAndEmptyCellsAndUnknownSetRouteToMain() {
        val cells = listOf(
            cell(1, null),                          // file without a set: MAIN default
            cell(2, "gone"),                        // set reference that no longer exists
            cell(3, mode = MODE_CHORD),             // chord cell: never a file section
            cell(4, filePath = ""),                 // empty cell: no content at all
        )
        val s = sections(cells, listOf(set("A", 16)), mapOf(1 to setOf(2), 2 to setOf(5), 3 to setOf(1), 4 to setOf(7)))
        assertEquals(1, s.size)                     // main only
        assertEquals(setOf(2, 5), s[0].used)        // chord channel and empty-cell channel excluded
    }

    @Test fun unreferencedSetDefinesNoSection() {
        val s = sections(listOf(cell(1, null)), listOf(set("ghost", 32)), mapOf(1 to setOf(0)))
        assertEquals(1, s.size)
        assertEquals(0, s[0].group)
    }

    @Test fun mainSectionAlwaysShowsFullSetPlusPicked() {
        val main = MixerSection(0, "Main", false, used = setOf(0, 3), fullRange = (0..15).toSet())
        val file = MixerSection(1, "x.mid instruments", true, used = setOf(17), fullRange = (16 until 32).toSet())
        // Main is the built-in 16-channel set: always painted in full, even when
        // its channels are routed elsewhere or nowhere (owner report 24.12:
        // "В главной группе не показываются каналы").
        assertEquals((0..15).toSet(), MixerSections.displayChannels(main, picked = setOf(7, 40)))
        val mainEmpty = MixerSection(0, "Main", false, used = emptySet(), fullRange = (0..15).toSet())
        assertEquals((0..15).toSet(), MixerSections.displayChannels(mainEmpty, picked = emptySet()))
        // One policy for every card (owner 24.12: "у главной сделано лучше",
        // "логика скрытия каналов разная"): picked adds any channel inside the
        // card's own range — here 20 joins the file's used channel 17, while
        // 40 is outside the range and ignored.
        assertEquals(setOf(17, 20), MixerSections.displayChannels(file, picked = setOf(20)))
        assertEquals(setOf(17), MixerSections.displayChannels(file, picked = emptySet()))
        val fileBlankish = MixerSection(1, "x", true, used = emptySet(), fullRange = (16 until 32).toSet())
        assertEquals((16 until 32).toSet(), MixerSections.displayChannels(fileBlankish, setOf(20)))
        // Unparseable file (used empty): fall back to the whole range.
        val blank = MixerSection(2, "?", true, used = emptySet(), fullRange = (32 until 48).toSet())
        assertEquals((32 until 48).toSet(), MixerSections.displayChannels(blank, emptySet()))
    }

    @Test fun purgeKeepsWholeLiveRangesAndTheirRows() {
        val main = MixerSection(0, "Main", false, used = setOf(0), fullRange = (0..15).toSet())
        val file = MixerSection(3, "A", true, used = setOf(48, 50), fullRange = (48 until 64).toSet())
        val sections = listOf(main, file)
        // A live section keeps its whole engine range (24.12: purging from
        // derived audible rows destroyed settings when routing and parse
        // disagreed), and picked channels join the keep-set.
        val keep = MixerSections.keepChannels(sections, picked = setOf(5, 52))
        assertEquals((0..15).toSet() + (48 until 64).toSet(), keep)
        assertEquals(setOf(0, 3), MixerSections.keepGroups(sections))
    }

    @Test fun twoCellsSharingOneSetMergeTheirChannels() {
        val cells = listOf(cell(1, "A"), cell(2, "A"))
        val s = sections(cells, listOf(set("A", 16)), mapOf(1 to setOf(0), 2 to setOf(1)))
        val fileSection = s.first { it.fileSet }
        assertEquals(setOf(16, 17), fileSection.used)
    }

    @Test fun explicitPerTrackRoutingMapsAudibleChannels() {
        // Track 0 routed MAIN sounds on its own channel (a Main row); track 1
        // routed FILE sounds on base+3. The file card must show 19, not 3 —
        // the old policy showed engine channel 3, another section's row, and
        // the owner's fader/mute taps landed on a silent channel (24.12).
        val c = cell(
            1, "A",
            selectedTracks = listOf(0, 1),
            trackChannels = mapOf(0 to 2, 1 to 3),
            trackInstrumentSets = mapOf(0 to "MAIN", 1 to "FILE"),
        )
        val s = sections(listOf(c), listOf(set("A", 16)), mapOf(1 to setOf(2, 3)))
        val fileSection = s.first { it.fileSet }
        assertEquals(setOf(19), fileSection.used)
        assertEquals(setOf(2), s.first { !it.fileSet }.used)
        assertEquals(setOf(19), MixerSections.displayChannels(fileSection, emptySet()))
    }

    @Test fun noTrackChannelEntryFallsBackToCellRemap() {
        // Older cells route all events by the single channel remap.
        val c = SequencerCell(
            id = 1, filePath = "x.mid", instrumentSetId = "A", mode = "FILE",
            selectedTracks = listOf(0), trackChannels = emptyMap(), channel = 3,
        )
        val s = sections(listOf(c), listOf(set("A", 16)), mapOf(1 to setOf(3)))
        assertEquals(setOf(19), s.first { it.fileSet }.used)
    }

    @Test fun fileSectionSurvivesUnparseableFileWithFullRangeDisplay() {
        // Referenced set + unreadable file (parser yields nothing): the card
        // stays, showing the whole range (a broken file must not strip it).
        val s = sections(listOf(cell(1, "A")), listOf(set("A", 16)), mapOf(1 to emptySet()))
        assertEquals(2, s.size)
        val f = s.first { it.fileSet }
        assertTrue(f.used.isEmpty())
        assertEquals((16 until 32).toSet(), MixerSections.displayChannels(f, emptySet()))
    }

    @Test fun highBaseRoutesStayInsideEngineRange() {
        // Base 112: local 0 and 15 sound on engine channels 112 and 127 —
        // the top of the 128-channel synth. Both belong on the card.
        val c = cell(
            1, "A", selectedTracks = listOf(0, 1),
            trackChannels = mapOf(0 to 0, 1 to 15),
            trackInstrumentSets = mapOf(0 to "FILE", 1 to "FILE"),
        )
        val s = sections(listOf(c), listOf(set("A", 112)), mapOf(1 to setOf(0, 15)))
        assertEquals(setOf(112, 127), s.first { it.fileSet }.used)
    }

    @Test fun purgeKeepsWholeLiveRangesNotOnlyDisplayedRows() {
        // A file card showing only its audible channels must NOT have the
        // rest of its 16-channel range purged: settings survive while the
        // row is live and leave only with the row itself.
        val file = MixerSection(1, "A", true, used = setOf(17), fullRange = (16 until 32).toSet())
        val main = MixerSection(0, "Main", false, used = setOf(0), fullRange = (0..15).toSet())
        val keep = MixerSections.keepChannels(listOf(main, file), picked = setOf(7))
        assertEquals((0..15).toSet() + (16 until 32).toSet(), keep)
    }
}
