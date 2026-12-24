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
                     mode: String = "FILE") =
        SequencerCell(id = id, filePath = filePath, instrumentSetId = setId, mode = mode)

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

    @Test fun purgeKeepsDisplayedChannelsAndLiveGroupsOnly() {
        val main = MixerSection(0, "Main", false, used = setOf(0), fullRange = (0..15).toSet())
        val file = MixerSection(3, "A", true, used = setOf(48, 50), fullRange = (48 until 64).toSet())
        val sections = listOf(main, file)
        // Main displays its full set, so its whole 0..15 range survives the purge;
        // the file section keeps its note channels plus what the user picked.
        val keep = MixerSections.keepChannels(sections, picked = setOf(5, 52))
        assertEquals((0..15).toSet() + setOf(48, 50, 52), keep)
        assertEquals(setOf(0, 3), MixerSections.keepGroups(sections))
    }

    @Test fun twoCellsSharingOneSetMergeTheirChannels() {
        val cells = listOf(cell(1, "A"), cell(2, "A"))
        val s = sections(cells, listOf(set("A", 16)), mapOf(1 to setOf(0), 2 to setOf(1)))
        val fileSection = s.first { it.fileSet }
        assertEquals(setOf(16, 17), fileSection.used)
    }
}
