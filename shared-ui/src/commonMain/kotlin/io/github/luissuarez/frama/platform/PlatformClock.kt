package io.github.luissuarez.frama.platform

/**
 * Returns the device's current local wall-clock time formatted as 24-hour `HH:mm` (e.g. `21:45`).
 * Implemented per platform so `commonMain` stays 100% pure Kotlin without Android/JVM imports.
 */
expect fun currentLocalTimeHHmm(): String
