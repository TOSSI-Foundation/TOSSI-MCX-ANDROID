// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.android

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OnlineRetryTest {
    @Test
    fun waitsDoubleFromFifteenSecondsUpToFifteenMinutes() {
        assertEquals(listOf(15_000L, 30_000L, 60_000L, 120_000L, 240_000L, 480_000L, 900_000L),
            (0..6).map { OnlineRetry.delayMs(it) })
        assertEquals(OnlineRetry.MAX_MS, OnlineRetry.delayMs(50), "never longer than 15 minutes, never an overflow")
        assertEquals(OnlineRetry.MIN_MS, OnlineRetry.delayMs(-1), "a bad count is the first try")
    }

    @Test
    fun aServerThatKeepsRefusingIsTriedAtMostAFewTimesAnHour() {
        val firstHour = generateSequence(0 to 0L) { (n, t) -> n + 1 to t + OnlineRetry.delayMs(n) }
            .takeWhile { it.second <= 3_600_000L }.count()
        assertTrue(firstHour <= 10, "tries in the first hour: $firstHour")
    }
}
