package com.piano.sequencer.midi

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * channelsUsed: the note-channel predicate behind mixer sections.
 * Builds minimal Type-0 SMF bytes by hand.
 */
class MixerChannelsUsedTest {

    /** Events given as (delta, status, data...) with explicit data counts. */
    private fun midi(vararg events: Int): ByteArray {
        val body = ArrayList<Byte>()
        var i = 0
        while (i < events.size) {
            body.add(events[i++].toByte())               // delta
            val status = events[i++]
            body.add(status.toByte())
            val count = when (status and 0xF0) {
                0xC0, 0xD0 -> 1
                else -> 2
            }
            repeat(count) { body.add(events[i++].toByte()) }
        }
        body.add(0x00); body.add(0xFF.toByte()); body.add(0x2F); body.add(0x00) // end of track
        val len = body.size
        val out = ArrayList<Byte>()
        "MThd".forEach { out.add(it.code.toByte()) }
        listOf(0, 0, 0, 6, 0, 0, 0, 1, 0, 96).forEach { out.add(it.toByte()) }
        "MTrk".forEach { out.add(it.code.toByte()) }
        listOf((len shr 24), (len shr 16), (len shr 8), len).forEach { out.add(it.toByte()) }
        out.addAll(body)
        return out.toByteArray()
    }

    private fun writeTemp(bytes: ByteArray): File {
        val f = File.createTempFile("mixer-ch-", ".mid")
        f.deleteOnExit()
        f.writeBytes(bytes)
        return f
    }

    @Test fun notesAndProgramsAcrossChannels() {
        // note-on ch2, note-off ch2, note-on ch10 (drums), CC bank + program on ch0 (no note there)
        val bytes = midi(
            0, 0x92, 60, 100,
            0, 0x82, 60, 0,
            0, 0x9A, 36, 90,
            0, 0xB0, 0, 1,
            0, 0xC0, 5,
        )
        assertEquals(setOf(2, 10), MidiInitialPrograms.channelsUsed(writeTemp(bytes)))
    }

    @Test fun polyAftertouchCountsAsUsed() {
        val bytes = midi(0, 0xA3, 64, 70)
        assertEquals(setOf(3), MidiInitialPrograms.channelsUsed(writeTemp(bytes)))
    }

    @Test fun controlOnlyChannelIsNotUsed() {
        // CC + program change on ch0, no note traffic anywhere: nothing sounds.
        val bytes = midi(0, 0xB0, 7, 100, 0, 0xC0, 3)
        assertTrue(MidiInitialPrograms.channelsUsed(writeTemp(bytes)).isEmpty())
    }

    @Test fun malformedFileYieldsEmptySet() {
        assertTrue(MidiInitialPrograms.channelsUsed(writeTemp(byteArrayOf(1, 2, 3))).isEmpty())
    }

    @Test fun parseContractUnchanged() {
        // Existing behavior: bank-select before the first note-on is honoured.
        val bytes = midi(0, 0xB0, 0, 2, 0, 0xB0, 32, 5, 0, 0xC0, 7, 0, 0x90, 60, 100)
        assertEquals((2 * 128 + 5 shl 8) or 7, MidiInitialPrograms.parse(bytes)[0])
        assertEquals(MidiInitialPrograms.defaults(), MidiInitialPrograms.parse(byteArrayOf(1, 2, 3)))
    }
}
