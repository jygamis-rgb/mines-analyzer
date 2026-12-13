package com.example.minesanalyzer

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.max
import kotlin.math.min

data class GridAnalysisState(
    val tileStates: IntArray = IntArray(25) { TILE_UNOPENED },
    val tileMineProbabilities: DoubleArray = DoubleArray(25) { 3.0 / 25.0 },
    val coldestTileIndices: Set<Int> = emptySet(),
    val hypergeometricSafeProb: Double = 22.0 / 25.0,
    val revealedSafeCount: Int = 0,
    val mineCount: Int = 3,
    val totalLoggedRounds: Int = 0
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is GridAnalysisState) return false
        return tileStates.contentEquals(other.tileStates) &&
            tileMineProbabilities.contentEquals(other.tileMineProbabilities) &&
            coldestTileIndices == other.coldestTileIndices &&
            hypergeometricSafeProb == other.hypergeometricSafeProb &&
            revealedSafeCount == other.revealedSafeCount &&
            mineCount == other.mineCount &&
            totalLoggedRounds == other.totalLoggedRounds
    }

    override fun hashCode(): Int {
        var result = tileStates.contentHashCode()
        result = 31 * result + tileMineProbabilities.contentHashCode()
        result = 31 * result + coldestTileIndices.hashCode()
        result = 31 * result + hypergeometricSafeProb.hashCode()
        result = 31 * result + revealedSafeCount
        result = 31 * result + mineCount
        result = 31 * result + totalLoggedRounds
        return result
    }

    companion object {
        const val TILE_UNOPENED = 0
        const val TILE_SAFE = 1
        const val TILE_MINE = 2
    }
}

class GridAnalyzer {

    private val currentStates = IntArray(25) { GridAnalysisState.TILE_UNOPENED }
    private val lastActiveStates = IntArray(25) { GridAnalysisState.TILE_UNOPENED }
    private var inActiveRound = false
    private var roundLoggedForExplosion = false

    private val lock = Any()

    fun analyzeFrame(
        bitmap: Bitmap,
        mineCount: Int,
        historicalRounds: List<RoundRecord>
    ): Pair<GridAnalysisState, RoundRecord?> = synchronized(lock) {
        val detectedStates = IntArray(25)
        val cellWidth = bitmap.width / 5f
        val cellHeight = bitmap.height / 5f

        for (row in 0 until 5) {
            for (col in 0 until 5) {
                val index = row * 5 + col
                detectedStates[index] = classifyCell(
                    bitmap = bitmap,
                    row = row,
                    col = col,
                    cellWidth = cellWidth,
                    cellHeight = cellHeight,
                    previousState = currentStates[index]
                )
            }
        }

        System.arraycopy(detectedStates, 0, currentStates, 0, 25)

        val safeCount = detectedStates.count { it == GridAnalysisState.TILE_SAFE }
        val mineHit = detectedStates.any { it == GridAnalysisState.TILE_MINE }
        val allUnopened = detectedStates.all { it == GridAnalysisState.TILE_UNOPENED }

        var completedRound: RoundRecord? = null

        if (mineHit) {
            if (!roundLoggedForExplosion) {
                completedRound = RoundRecord.fromStateArray(
                    states = detectedStates.copyOf(),
                    mineCount = mineCount,
                    safeRevealedCount = safeCount,
                    endedWithMine = true
                )
                roundLoggedForExplosion = true
                inActiveRound = false
            }
        } else if (safeCount > 0) {
            inActiveRound = true
            roundLoggedForExplosion = false
            System.arraycopy(detectedStates, 0, lastActiveStates, 0, 25)
        } else if (allUnopened) {
            if (inActiveRound) {
                val previousSafeCount = lastActiveStates.count { it == GridAnalysisState.TILE_SAFE }
                completedRound = RoundRecord.fromStateArray(
                    states = lastActiveStates.copyOf(),
                    mineCount = mineCount,
                    safeRevealedCount = previousSafeCount,
                    endedWithMine = false
                )
                inActiveRound = false
            }
            roundLoggedForExplosion = false
        }

        val effectiveHistory = if (completedRound != null) {
            listOf(completedRound) + historicalRounds
        } else {
            historicalRounds
        }

        val state = computeStatistics(
            states = currentStates.copyOf(),
            mineCount = mineCount,
            historicalRounds = effectiveHistory
        )

        Pair(state, completedRound)
    }

    fun recomputeStatsOnly(
        mineCount: Int,
        historicalRounds: List<RoundRecord>
    ): GridAnalysisState = synchronized(lock) {
        computeStatistics(
            states = currentStates.copyOf(),
            mineCount = mineCount,
            historicalRounds = historicalRounds
        )
    }

    fun resetSessionState() = synchronized(lock) {
        currentStates.fill(GridAnalysisState.TILE_UNOPENED)
        lastActiveStates.fill(GridAnalysisState.TILE_UNOPENED)
        inActiveRound = false
        roundLoggedForExplosion = false
    }

    private fun computeStatistics(
        states: IntArray,
        mineCount: Int,
        historicalRounds: List<RoundRecord>
    ): GridAnalysisState {
        val safeCount = states.count { it == GridAnalysisState.TILE_SAFE }
        val mineHit = states.any { it == GridAnalysisState.TILE_MINE }

        val remainingTiles = 25 - safeCount
        val hypergeometricSafeProb = if (mineHit || remainingTiles <= 0) {
            0.0
        } else {
            ((25 - mineCount - safeCount).coerceAtLeast(0)).toDouble() / remainingTiles.toDouble()
        }

        val n = historicalRounds.size
        val tileMineCounts = IntArray(25)
        for (round in historicalRounds) {
            val roundStates = round.toStateArray()
            for (i in 0 until 25) {
                if (roundStates[i] == GridAnalysisState.TILE_MINE) {
                    tileMineCounts[i]++
                }
            }
        }

        val prior = LAPLACE_ALPHA * (mineCount.toDouble() / 25.0)
        val denominator = n.toDouble() + LAPLACE_ALPHA
        val smoothedProbs = DoubleArray(25) { i ->
            (tileMineCounts[i].toDouble() + prior) / denominator
        }

        val coldestIndices = (0 until 25)
            .filter { states[it] == GridAnalysisState.TILE_UNOPENED }
            .sortedBy { smoothedProbs[it] }
            .take(3)
            .toSet()

        return GridAnalysisState(
            tileStates = states,
            tileMineProbabilities = smoothedProbs,
            coldestTileIndices = coldestIndices,
            hypergeometricSafeProb = hypergeometricSafeProb,
            revealedSafeCount = safeCount,
            mineCount = mineCount,
            totalLoggedRounds = n
        )
    }

    private fun classifyCell(
        bitmap: Bitmap,
        row: Int,
        col: Int,
        cellWidth: Float,
        cellHeight: Float,
        previousState: Int
    ): Int {
        val centerX = ((col + 0.5f) * cellWidth).toInt()
        val centerY = ((row + 0.5f) * cellHeight).toInt()

        val halfSampleW = min(SAMPLE_RADIUS_PX, max(1, (cellWidth * 0.35f).toInt()))
        val halfSampleH = min(SAMPLE_RADIUS_PX, max(1, (cellHeight * 0.35f).toInt()))

        val startX = (centerX - halfSampleW).coerceIn(0, bitmap.width - 1)
        val startY = (centerY - halfSampleH).coerceIn(0, bitmap.height - 1)
        val endX = (centerX + halfSampleW).coerceIn(startX + 1, bitmap.width)
        val endY = (centerY + halfSampleH).coerceIn(startY + 1, bitmap.height)

        val width = endX - startX
        val height = endY - startY
        val pixelCount = width * height
        if (pixelCount <= 0) return previousState

        val pixels = IntArray(pixelCount)
        bitmap.getPixels(pixels, 0, width, startX, startY, width, height)

        val hsv = FloatArray(3)
        var unopenedBlueVotes = 0
        var safeGoldVotes = 0
        var mineRedVotes = 0
        var darkExplosionVotes = 0

        for (pixel in pixels) {
            Color.colorToHSV(pixel, hsv)
            val hue = hsv[0]
            val sat = hsv[1]
            val value = hsv[2]

            when {
                (hue <= 18f || hue >= 335f) && sat >= 0.40f && value >= 0.25f -> {
                    mineRedVotes++
                }
                hue in 20f..65f && sat >= 0.35f && value >= 0.40f -> {
                    safeGoldVotes++
                }
                hue in 170f..255f && sat >= 0.25f && value >= 0.20f -> {
                    unopenedBlueVotes++
                }
                value <= 0.18f -> {
                    darkExplosionVotes++
                }
            }
        }

        val total = pixelCount.toFloat()
        return when {
            mineRedVotes / total >= 0.14f -> GridAnalysisState.TILE_MINE
            safeGoldVotes / total >= 0.12f -> GridAnalysisState.TILE_SAFE
            unopenedBlueVotes / total >= 0.35f -> GridAnalysisState.TILE_UNOPENED
            darkExplosionVotes / total >= 0.60f && unopenedBlueVotes / total < 0.15f -> {
                GridAnalysisState.TILE_MINE
            }
            else -> previousState
        }
    }

    companion object {
        private const val SAMPLE_RADIUS_PX = 10
        private const val LAPLACE_ALPHA = 10.0
    }
}
