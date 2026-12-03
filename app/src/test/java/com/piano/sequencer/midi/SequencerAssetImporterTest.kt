package com.piano.sequencer.midi

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.file.Files

class SequencerAssetImporterTest {
    private fun midi() = byteArrayOf(0x4d,0x54,0x68,0x64,0,0,0,6,0,0,0,1,0,96,0x4d,0x54,0x72,0x6b,0,0,0,4,0,0xff.toByte(),0x2f,0)

    @Test fun importsMidiAndSanitizesName() {
        val dir = Files.createTempDirectory("assets").toFile()
        val result = SequencerAssetImporter.importStream("../../song.mid", "audio/midi", ByteArrayInputStream(midi()), dir) { _, _ -> fail("not MP3") }
        assertEquals(ASSET_MIDI, result.assetType)
        assertTrue(result.file.name.endsWith(".mid"))
        assertFalse(result.file.name.contains('/'))
    }

    @Test fun invalidMp3DeletesPartialOutput() {
        val dir = Files.createTempDirectory("assets").toFile()
        val bytes = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 1)
        try {
            SequencerAssetImporter.importStream("x.mp3", "audio/mpeg", ByteArrayInputStream(bytes), dir) { _, _ -> error("invalid MP3") }
            fail("expected failure")
        } catch (_: IllegalStateException) { }
        assertEquals(0, dir.listFiles()?.size)
    }

    @Test fun rejectsUnsupportedAndMismatchedContent() {
        val dir = Files.createTempDirectory("assets").toFile()
        try { SequencerAssetImporter.importStream("x.aac", "audio/aac", ByteArrayInputStream(byteArrayOf(1)), dir) { _, _ -> } ; fail() }
        catch (_: IllegalArgumentException) { }
        try { SequencerAssetImporter.importStream("x.mp3", "audio/mpeg", ByteArrayInputStream(midi()), dir) { _, _ -> } ; fail() }
        catch (_: IllegalArgumentException) { }
        assertEquals(0, dir.listFiles()?.size)
    }

    @Test fun applyingImportedAssetPreservesTriggerAndLoopAndClearsMp3Routing() {
        val cell = SequencerCell(7, note = 60, filePath = "old.mid", loop = true, tempo = 99.0,
            selectedTracks = listOf(2), trackChannels = mapOf(2 to 3), instrumentSetId = "set")
        val mp3 = Files.createTempFile("track", ".mp3").toFile()
        val replaced = applyImportedAsset(cell, PreparedSequencerAsset(mp3, ASSET_MP3))
        assertEquals(60, replaced.note)
        assertTrue(replaced.loop)
        assertEquals(99.0, replaced.tempo, 0.0)
        assertNull(replaced.selectedTracks)
        assertTrue(replaced.trackChannels.isEmpty())
        assertNull(replaced.instrumentSetId)
        assertEquals(ASSET_MP3, replaced.assetType)
    }

    @Test fun sameNameImportsDedupeWithCounterAndNoUuid() {
        val dir = Files.createTempDirectory("assets").toFile()
        fun import() = SequencerAssetImporter.importStream(
            "song.mid", "audio/midi", ByteArrayInputStream(midi()), dir) { _, _ -> fail("not MP3") }
        assertEquals("song.mid", import().file.name)
        assertEquals("song_1.mid", import().file.name)
        assertEquals("song_2.mid", import().file.name)
        for (f in dir.listFiles().orEmpty()) {
            assertFalse("UUID pollution in ${f.name}", f.name.contains(Regex("[0-9a-f]{8}-[0-9a-f]{4}")))
        }
    }

    @Test fun sanitizationAndTypeEnforcedExtensionKept() {
        val dir = Files.createTempDirectory("assets").toFile()
        val messy = SequencerAssetImporter.importStream(
            "my song(1).mid", "audio/midi", ByteArrayInputStream(midi()), dir) { _, _ -> fail("not MP3") }
        assertEquals("my_song_1_.mid", messy.file.name)
        // .midi resolves to MIDI; the stored extension comes from the type.
        val long = SequencerAssetImporter.importStream(
            "take.midi", "audio/midi", ByteArrayInputStream(midi()), dir) { _, _ -> fail("not MP3") }
        assertEquals("take.mid", long.file.name)
    }

    @Test fun unicodeFileNamesSurviveSanitization() {
        val dir = Files.createTempDirectory("assets").toFile()
        val cyrillic = SequencerAssetImporter.importStream(
            "Этюд№5 (live).mid", "audio/midi", ByteArrayInputStream(midi()), dir) { _, _ -> fail("not MP3") }
        // Letters/digits kept; spaces, parens and the № sign (category So) become "_".
        assertEquals("Этюд_5__live_.mid", cyrillic.file.name)
        // Path components never survive.
        assertEquals("файл.mid", sanitizeFileName("C:\\\\tmp\\\\файл.mid"))
        // Non-ASCII dot look-alikes must not spoof the extension.
        assertEquals("a_b.mid", sanitizeFileName("a\u2024b.mid"))
        // NFC: decomposed "o\u0308" collapses to the precomposed glyph.
        assertEquals("пӧй.mid", sanitizeFileName("по\u0308й.mid"))
        // Cyrillic names dedupe with the same counter scheme.
        val again = SequencerAssetImporter.importStream(
            "Этюд№5 (live).mid", "audio/midi", ByteArrayInputStream(midi()), dir) { _, _ -> fail("not MP3") }
        assertEquals("Этюд_5__live__1.mid", again.file.name)
    }

    @Test fun uniqueTargetNameCountersAgainstListingOnly() {
        assertEquals("song.mid", uniqueTargetName(emptyList(), "song", ".mid"))
        assertEquals("song_1.mid", uniqueTargetName(listOf("song.mid"), "song", ".mid"))
        assertEquals("song_2.mid", uniqueTargetName(listOf("song.mid", "song_1.mid"), "song", ".mid"))
        assertEquals("a_1.mp3", uniqueTargetName(listOf("a.mp3"), "a", ".mp3"))
        // Unrelated names do not shift the counter.
        assertEquals("song_1.mid", uniqueTargetName(listOf("other.mid", "song.mid"), "song", ".mid"))
    }

    @Test fun planMidiImportResetClearsRoutingAndAppliesFileTempo() {
        val cell = SequencerCell(7, note = 60, filePath = "old.mid", loop = true, tempo = 99.0,
            selectedTracks = listOf(2), trackChannels = mapOf(2 to 3),
            trackInstrumentSets = mapOf(2 to TRACK_INSTRUMENT_MAIN), instrumentSetId = "set", channel = 3)
        val planned = planMidiImportReset(cell, 132f)
        assertNull(planned.selectedTracks)
        assertTrue(planned.trackChannels.isEmpty())
        assertTrue(planned.trackInstrumentSets.isEmpty())
        assertEquals(-1, planned.channel)
        assertEquals(132.0, planned.tempo, 0.0)
        // Identity, trigger, loop and set ownership are not this decision's business.
        assertEquals(7, planned.id)
        assertEquals(60, planned.note)
        assertTrue(planned.loop)
        assertEquals("set", planned.instrumentSetId)
        assertEquals("old.mid", planned.filePath)
    }

    @Test fun planMidiImportResetKeepsTempoWhenFileTempoUnavailable() {
        val cell = SequencerCell(1, tempo = 99.0, selectedTracks = listOf(0), channel = 5)
        for (unavailable in floatArrayOf(-1f, 0f)) {
            val planned = planMidiImportReset(cell, unavailable)
            assertEquals(99.0, planned.tempo, 0.0)
            assertNull(planned.selectedTracks)
            assertEquals(-1, planned.channel)
        }
    }

    @Test fun planMidiImportResetLeavesMp3AssetFieldsUntouched() {
        val cell = SequencerCell(2, filePath = "a.mp3", assetType = ASSET_MP3, tempo = 99.0, note = 61)
        val planned = planMidiImportReset(cell, 140f)
        assertEquals(ASSET_MP3, planned.assetType)
        assertEquals(MODE_FILE, planned.mode)
        assertEquals("a.mp3", planned.filePath)
        assertEquals(61, planned.note)
    }
}
