package com.hiddenoutlier.walksync

/** Raw packets recorded from the real treadmill (KS-Z3C) in Phase 1. Device identifiers were never recorded. */
object Fixtures {
    data class Packet(val tMs: Long, val bytes: ByteArray)

    private val LINE = Regex("\"t\": ([0-9.]+), \"ch\": \"treadmill_data\", \"hex\": \"([0-9a-f]+)\"")

    fun load(name: String): List<Packet> {
        val text = javaClass.classLoader!!.getResource(name)!!.readText()
        return text.lineSequence().mapNotNull { LINE.find(it) }.map { m ->
            Packet((m.groupValues[1].toDouble() * 1000).toLong(), hex(m.groupValues[2]))
        }.toList()
    }

    fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
