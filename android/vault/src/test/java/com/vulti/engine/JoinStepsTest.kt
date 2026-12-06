package com.vulti.engine

import com.vulti.engine.JoinProgress.Step
import com.vulti.engine.JoinProgress.Step.State
import org.junit.Assert.assertEquals
import org.junit.Test

/** The joining screens' steps (APP-UI.md "Joining"), as the Mac and iPhone list them. */
class JoinStepsTest {
    @Test fun setupTicksEachDeviceInTurn() {
        val start = JoinProgress().with(1, "Pixel")
        assertEquals(listOf(Step("Pixel", "Joined", State.DONE), Step("Second device", "Waiting to join", State.NOW),
            Step("Third device", "", State.NEXT)), start.steps())
        assertEquals(1, start.stepsDone())
        val two = start.with(2, "Mac")
        assertEquals(listOf(State.DONE, State.DONE, State.NOW), two.steps().map { it.state })
        assertEquals("Mac", two.steps()[1].title)
        assertEquals(3, two.with(3, "iPhone").stepsDone())
    }

    @Test fun twoDeviceSetupHasTwoSteps() {
        assertEquals(listOf("Pixel", "Second device"), JoinProgress(devices = 2).with(1, "Pixel").steps().map { it.title })
    }

    @Test fun allDeviceRunsNameEveryDeviceOfTheVault() {
        val run = JoinProgress(devices = 2, members = listOf(1, 3), known = mapOf(1 to "Mac", 3 to "Pixel")).with(3, "Pixel")
        assertEquals(listOf(Step("Mac", "Waiting to join", State.NOW), Step("Pixel", "Joined", State.DONE)), run.steps())
        assertEquals(1, run.stepsDone())
        assertEquals(2, run.allJoined().stepsDone())
        assertEquals("Mac", run.allJoined().steps()[0].title)
    }

    @Test fun addDeviceListsTheNewDeviceLastByItsRole() {
        val add = JoinProgress(mapOf(1 to "Mac", 3 to "Pixel"), newcomer = 2)
        assertEquals(listOf("Mac", "Pixel", "New device"), add.steps().map { it.title })
        assertEquals(Step("New device", "Waiting to join", State.NOW), add.steps()[2])
        val joined = add.with(2, "iPhone")
        assertEquals(Step("iPhone", "Receiving its key pieces", State.NOW), joined.steps()[2])
        assertEquals(2, joined.stepsDone())
        assertEquals(Step("iPhone", "Added", State.DONE), joined.completed().steps()[2])
        assertEquals(3, joined.completed().stepsDone())
    }
}
