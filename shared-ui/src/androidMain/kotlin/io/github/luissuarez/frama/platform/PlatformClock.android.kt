package io.github.luissuarez.frama.platform

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

actual fun currentLocalTimeHHmm(): String =
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
