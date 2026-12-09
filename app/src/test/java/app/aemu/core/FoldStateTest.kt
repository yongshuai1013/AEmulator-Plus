package app.aemu.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FoldStateTest {

    @Test
    fun foldStateCyclesCorrectly() {
        var state = FoldState.UNFOLDED
        state = state.next()
        assertEquals(FoldState.HALF_OPENED, state)
        state = state.next()
        assertEquals(FoldState.FOLDED, state)
        state = state.next()
        assertEquals(FoldState.UNFOLDED, state)
    }

    @Test
    fun foldStateProperties() {
        assertEquals(180f, FoldState.UNFOLDED.hingeAngle, 0.001f)
        assertEquals(90f, FoldState.HALF_OPENED.hingeAngle, 0.001f)
        assertEquals(0f, FoldState.FOLDED.hingeAngle, 0.001f)

        assertEquals("unfolded", FoldState.UNFOLDED.id)
        assertEquals("half_opened", FoldState.HALF_OPENED.id)
        assertEquals("folded", FoldState.FOLDED.id)
    }

    @Test
    fun guestCommandsContainDeviceState() {
        assertTrue(FoldState.UNFOLDED.guestCommand().contains("UNFOLDED") || FoldState.UNFOLDED.guestCommand().contains("cancel-override"))
        assertTrue(FoldState.HALF_OPENED.guestCommand().contains("HALF_OPENED"))
        assertTrue(FoldState.FOLDED.guestCommand().contains("CLOSED"))
    }
}
