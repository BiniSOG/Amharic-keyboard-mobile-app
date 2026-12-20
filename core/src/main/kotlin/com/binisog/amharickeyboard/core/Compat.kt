package com.binisog.amharickeyboard.core

/**
 * Like Java 8's `Map.putIfAbsent`, which Android only has from 7.0 (API 24). The app supports
 * older phones, so the engine uses this instead.
 */
internal fun <K, V> MutableMap<K, V>.putIfMissing(key: K, value: V) {
    if (!containsKey(key)) put(key, value)
}
