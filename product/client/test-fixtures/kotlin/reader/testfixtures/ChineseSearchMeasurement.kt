package reader.testfixtures

internal data class ChineseSearchMeasurement(val warmups: Int, val samples: Int) {
    companion object {
        fun enabled(): ChineseSearchMeasurement? {
            if (System.getenv("READER_CHINESE_SEARCH_MEASURE") != "1") return null
            val warmups = System.getenv("READER_CHINESE_SEARCH_WARMUPS")?.let {
                requireNotNull(it.toIntOrNull()) { "Invalid warmup count: $it" }
            } ?: 3
            val samples = System.getenv("READER_CHINESE_SEARCH_SAMPLES")?.let {
                requireNotNull(it.toIntOrNull()) { "Invalid sample count: $it" }
            } ?: 10
            require(warmups >= 0 && samples > 0) { "Warmups must be nonnegative and samples positive" }
            return ChineseSearchMeasurement(warmups, samples)
        }
    }

    fun run(side: String, phase: String, action: () -> Int): Long {
        repeat(warmups) { action() }
        val runtime = Runtime.getRuntime()
        val heapBefore = runtime.totalMemory() - runtime.freeMemory()
        val durations = LongArray(samples)
        var countTotal = 0L
        repeat(samples) { sample ->
            val start = System.nanoTime()
            val count = action()
            durations[sample] = System.nanoTime() - start
            countTotal += count
        }
        val heapAfter = runtime.totalMemory() - runtime.freeMemory()
        durations.sort()
        val median = durations[(samples - 1) / 2] / 2 + durations[samples / 2] / 2 +
            (durations[(samples - 1) / 2] % 2 + durations[samples / 2] % 2) / 2
        println(
            "CHINESE_SEARCH_MEASURE side=$side phase=$phase warmups=$warmups samples=$samples " +
                "min_ns=${durations.first()} median_ns=$median max_ns=${durations.last()} " +
                "heap_before_bytes=$heapBefore heap_after_bytes=$heapAfter " +
                "heap_delta_bytes=${heapAfter - heapBefore} count_total=$countTotal"
        )
        return countTotal
    }
}
