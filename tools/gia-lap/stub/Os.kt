package android.os
object SystemClock { @JvmField var ms = 1_000_000L; fun elapsedRealtime() = ms }
