/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package dev.tricked.solidverdant.nextstep

import dev.tricked.solidverdant.data.model.TimeEntry
import dev.tricked.solidverdant.data.model.TimeEntryType
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class StoppedEntriesTest {
    private val reported = mutableListOf<StoppedEntry>()

    private fun entry(projectId: String?, taskId: String? = null, type: TimeEntryType = TimeEntryType.WORK) = TimeEntry(
        id = "entry-1",
        userId = "user",
        start = "2026-12-07T15:00:00Z",
        end = "2026-12-07T16:00:00Z",
        projectId = projectId,
        taskId = taskId,
        organizationId = "org",
        type = type,
    )

    @After
    fun tearDown() {
        StoppedEntries.listener = null
    }

    @Test
    fun `only work on a project is reported`() {
        StoppedEntries.listener = { reported += it }

        StoppedEntries.publish(entry(projectId = null), nowMs = 1)
        StoppedEntries.publish(entry(projectId = " "), nowMs = 2)
        StoppedEntries.publish(entry(projectId = "p", type = TimeEntryType.BREAK), nowMs = 3)
        StoppedEntries.publish(entry(projectId = "p", taskId = ""), nowMs = 4)

        assertEquals(listOf(StoppedEntry("entry-1", "p", null, 4)), reported)
    }

    @Test
    fun `without a listener a stop is simply not asked about`() {
        StoppedEntries.publish(entry(projectId = "p"))

        assertEquals(emptyList<StoppedEntry>(), reported)
    }
}
