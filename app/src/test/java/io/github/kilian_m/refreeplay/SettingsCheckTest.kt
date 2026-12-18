package io.github.kilian_m.refreeplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsCheckTest {
    private val draft = SettingsDraft(
        cameraKey = "0",
        width = 1920,
        height = 1080,
        fps = 60,
        quality = 1,
        replayText = "20",
        delayText = "0",
        mode = Prefs.MODE_MAIN,
    )
    private val plenty = 4L shl 30

    private fun check(d: SettingsDraft, budget: Long = plenty, bitrates: List<Int> = listOf(d.bitrate), shared: Boolean = false) =
        SettingsCheck.problem(d, bitrates, budget, shared)

    @Test
    fun usualSettingsAreFine() {
        assertNull(check(draft))
        assertNull(check(draft.copy(replayText = "2,5", delayText = " 1.5 ")))
        assertNull(check(draft.copy(replayText = "600", delayText = "600")))
    }

    @Test
    fun theReplayLengthMustBeANumberInRange() {
        for (text in listOf("", "abc", "0.5", "601", "-3")) {
            assertEquals(text, SettingsProblem.ReplayLength(1f, 600f), check(draft.copy(replayText = text)))
        }
    }

    @Test
    fun theDelayMustBeANumberInRange() {
        for (text in listOf("", "x", "-1", "601")) {
            assertEquals(text, SettingsProblem.Delay(600f), check(draft.copy(replayText = "600", delayText = text)))
        }
    }

    @Test
    fun theDelayCannotBeLongerThanTheReplay() {
        assertEquals(SettingsProblem.DelayLongerThanReplay(21f, 20f), check(draft.copy(delayText = "21")))
    }

    @Test
    fun theBufferMustFitTheMemory() {
        val need = BufferSizing.bytesFor(draft.bitrate, 20f)
        assertNull(check(draft, budget = need))
        assertTrue(check(draft, budget = need - 1) is SettingsProblem.Memory)
        // Memory for 15.5 s: the user is told that 15 s would fit.
        val budget = BufferSizing.bytesFor(draft.bitrate, 15.5f)
        val problem = check(draft, budget) as SettingsProblem.Memory
        assertEquals(20f, problem.seconds)
        assertEquals(need, problem.need)
        assertEquals(budget, problem.budget)
        assertEquals(15, problem.fittingSeconds)
    }

    @Test
    fun aDelayNeedsALittleMoreBufferThanTheReplay() {
        val d = draft.copy(replayText = "20", delayText = "20")
        val seconds = 20f + BufferSizing.DELAY_MARGIN_S
        assertNull(check(d, budget = BufferSizing.bytesFor(d.bitrate, seconds)))
        assertTrue(check(d, budget = BufferSizing.bytesFor(d.bitrate, 20f)) is SettingsProblem.Memory)
    }

    @Test
    fun everyCameraMustFitItsShare() {
        val own = draft.bitrate
        val budget = BufferSizing.bytesFor(own, 20f)
        assertNull(check(draft, budget, bitrates = listOf(own, own / 2), shared = true))
        val problem = check(draft, budget, bitrates = listOf(own, own * 2), shared = true) as SettingsProblem.Memory
        assertTrue(problem.shared)
        assertEquals(BufferSizing.bytesFor(own * 2, 20f), problem.need)
    }

    @Test
    fun aCameraPhoneKeepsNoVideo() {
        assertNull(check(draft.copy(mode = Prefs.MODE_CAMERA, replayText = "nonsense"), budget = 1))
    }

    @Test
    fun secondsAreReadWithPointOrComma() {
        assertEquals(2.5f, parseSeconds("2.5"))
        assertEquals(2.5f, parseSeconds(" 2,5 "))
        assertEquals(30f, parseSeconds("30"))
        assertNull(parseSeconds("thirty"))
        assertNull(parseSeconds(""))
    }
}
