package com.piano.sequencer.midi

import java.io.File

/** Initial presets packed as (bank << 8) | program, matching app persistence. */
object MidiInitialPrograms {
    fun defaults(): List<Int> = List(16) { if (it == 9) 128 shl 8 else 0 }

    fun fromFile(file: File): List<Int> =
        try { parse(file.readBytes()) } catch (_: Exception) { defaults() }

    /** Presets from raw SMF bytes; defaults when malformed (stable contract). */
    fun parse(data: ByteArray): List<Int> =
        try {
            collect(data)?.let { (capturedPrograms, captured, _) ->
                val result = defaults().toMutableList()
                for (ch in 0..15) if (captured[ch]) result[ch] = capturedPrograms[ch]
                result
            } ?: defaults()
        } catch (_: Exception) {
            defaults()
        }

    /**
     * MIDI channels carrying note traffic (note on/off, poly aftertouch) —
     * the channels a file can actually sound on. Empty set for a malformed
     * or unreadable file: an unknown file hides nothing and resets nothing.
     */
    fun channelsUsed(file: File): Set<Int> =
        try {
            collect(file.readBytes())?.let { (_, _, used) -> (0..15).filter { used[it] }.toSet() }
                ?: emptySet()
        } catch (_: Exception) {
            emptySet()
        }

    private data class Event(val tick: Long, val track: Int, val order: Long, val kind: Int, val channel: Int, val a: Int, val b: Int)

    /** @return capturedPrograms, captured flags, used-channel flags; null = malformed. */
    private fun collect(data: ByteArray): Triple<IntArray, BooleanArray, BooleanArray>? {
        val used = BooleanArray(16)
        if (data.size < 14 || !ascii(data, 0, "MThd")) return null
        val headerLength = u32(data, 4) ?: return null
        if (headerLength < 6 || headerLength > data.size - 8) return null
        val trackCount = u16(data, 10)
        var pos = 8 + headerLength
        val events = mutableListOf<Event>()
        var order = 0L
        repeat(trackCount) { track ->
            if (pos + 8 > data.size || !ascii(data, pos, "MTrk")) return null
            val length = u32(data, pos + 4) ?: return null
            if (length > data.size - pos - 8) return null
            val end = pos + 8 + length
            pos += 8
            var runningStatus = 0
            var tick = 0L
            while (pos < end) {
                val delta = readVlq(data, pos, end) ?: return null
                pos = delta.second
                tick += delta.first
                if (pos >= end) return null
                var status = data[pos].toInt() and 0xff
                if (status < 0x80) {
                    if (runningStatus == 0) return null
                    status = runningStatus
                } else {
                    pos++
                    runningStatus = if (status < 0xf0) status else 0
                }
                if (status == 0xff) {
                    if (pos >= end) return null
                    pos++
                    val metaLength = readVlq(data, pos, end) ?: return null
                    pos = metaLength.second
                    if (metaLength.first > end - pos) return null
                    pos += metaLength.first
                    continue
                }
                if (status == 0xf0 || status == 0xf7) {
                    val sysexLength = readVlq(data, pos, end) ?: return null
                    pos = sysexLength.second
                    if (sysexLength.first > end - pos) return null
                    pos += sysexLength.first
                    continue
                }
                val kind = status and 0xf0
                if (kind !in setOf(0x80, 0x90, 0xa0, 0xb0, 0xc0, 0xd0, 0xe0)) return null
                val channel = status and 0x0f
                val count = if (kind == 0xc0 || kind == 0xd0) 1 else 2
                if (pos + count > end) return null
                val a = data[pos++].toInt() and 0xff
                val b = if (count == 2) data[pos++].toInt() and 0xff else 0
                if (a > 127 || b > 127) return null
                if (kind == 0x80 || kind == 0x90 || kind == 0xa0) used[channel] = true
                events += Event(tick, track, order++, kind, channel, a, b)
            }
            pos = end
        }
        val bankMsb = IntArray(16)
        val bankLsb = IntArray(16)
        val bankSelected = BooleanArray(16)
        val programs = IntArray(16)
        val captured = BooleanArray(16)
        val capturedPrograms = IntArray(16)
        for (event in events.sortedWith(compareBy<Event> { it.tick }.thenBy { it.track }.thenBy { it.order })) {
            val ch = event.channel
            when {
                event.kind == 0xb0 && event.a == 0 -> { bankMsb[ch] = event.b; bankSelected[ch] = true }
                event.kind == 0xb0 && event.a == 32 -> { bankLsb[ch] = event.b; bankSelected[ch] = true }
                event.kind == 0xc0 -> programs[ch] = event.a
                event.kind == 0x90 && event.b > 0 && !captured[ch] -> {
                    val bank = if (ch == 9 && !bankSelected[ch]) 128 else bankMsb[ch] * 128 + bankLsb[ch]
                    capturedPrograms[ch] = (bank shl 8) or programs[ch]
                    captured[ch] = true
                }
            }
        }
        return Triple(capturedPrograms, captured, used)
    }

    private fun ascii(data: ByteArray, offset: Int, value: String): Boolean =
        offset + value.length <= data.size && value.indices.all { data[offset + it].toInt().toChar() == value[it] }
    private fun u16(data: ByteArray, offset: Int): Int = ((data[offset].toInt() and 0xff) shl 8) or (data[offset + 1].toInt() and 0xff)
    private fun u32(data: ByteArray, offset: Int): Int? {
        val value = ((data[offset].toLong() and 0xff) shl 24) or ((data[offset + 1].toLong() and 0xff) shl 16) or
            ((data[offset + 2].toLong() and 0xff) shl 8) or (data[offset + 3].toLong() and 0xff)
        return value.takeIf { it <= Int.MAX_VALUE }?.toInt()
    }
    private fun readVlq(data: ByteArray, start: Int, end: Int): Pair<Int, Int>? {
        var position = start
        var value = 0
        repeat(4) {
            if (position >= end) return null
            val byte = data[position++].toInt() and 0xff
            value = (value shl 7) or (byte and 0x7f)
            if (byte < 0x80) return value to position
        }
        return null
    }
}
