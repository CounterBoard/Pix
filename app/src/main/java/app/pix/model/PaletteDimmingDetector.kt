package app.pix.model

/**
 * Detects a broad dim overlay by comparing calibrated board samples with a
 * user-confirmed clean reference. A handful of individually darkened cells
 * (such as the one currently selected) cannot trigger the detector.
 */
object PaletteDimmingDetector {
    fun isDimmed(
        referenceLuminance: List<Double>,
        currentLuminance: List<Double>,
        minReferenceLuminance: Double = 30.0,
        sampleRatioThreshold: Double = 0.84,
        medianRatioThreshold: Double = 0.82,
        minimumDimmedFraction: Double = 0.65,
        minimumSamples: Int = 12
    ): Boolean {
        val ratios = referenceLuminance.zip(currentLuminance)
            .mapNotNull { (reference, current) ->
                if (reference < minReferenceLuminance || reference <= 0.0) {
                    null
                } else {
                    current / reference
                }
            }

        if (ratios.size < minimumSamples) return false
        val sorted = ratios.sorted()
        val median = sorted[sorted.size / 2]
        val dimmedFraction = ratios.count { it < sampleRatioThreshold }.toDouble() / ratios.size
        return median < medianRatioThreshold && dimmedFraction >= minimumDimmedFraction
    }
}
