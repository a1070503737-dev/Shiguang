package com.personal.photorestore

class Similarity {
    private val bands = HashMap<Int, MutableList<Pair<Long, Long>>>()

    fun register(id: Long, bits: Long): Long? {
        var match: Long? = null
        for (i in 0..4) {
            val key = (i shl 16) or ((bits ushr (i * 13)).toInt() and 8191)
            val values = bands.getOrPut(key) { mutableListOf() }
            if (match == null) match = values.firstOrNull { distance(it.second, bits) <= 4 }?.first
            if (values.size < 64) values.add(id to bits)
        }
        return match
    }
}

class Duplicates {
    private val seen = hashMapOf<String, Long>()

    fun register(hash: String, id: Long): Long? =
        if (hash.isBlank()) null else seen.putIfAbsent(hash, id)
}
