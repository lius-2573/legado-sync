package io.legado.app.help

import com.google.gson.Gson
import io.legado.app.data.entities.BookProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class SyncLogPolicyTest {
    @Test fun existingProgressJsonDoesNotRequireADeviceName() {
        val json = """{"name":"A","author":"B","durChapterIndex":3,"durChapterPos":5,"durChapterTime":17}"""
        val gson = Gson()
        val p = gson.fromJson(json, BookProgress::class.java)
        assertNull(p.deviceName)
        assertFalse(gson.toJson(p).contains("deviceName"))
        val labeled = p.copy(deviceName = "BOOX")
        assertEquals(labeled, gson.fromJson(gson.toJson(labeled), BookProgress::class.java))
    }

    @Test fun repeatedPollsDoNotEvictOtherEvents() {
        var log = ""
        for (n in 1..90) log = SyncLogPolicy.prepend(log, n.toLong(), "event$n")
        log = SyncLogPolicy.prepend(log, 150, "event90")
        assertEquals(80, log.lines().size)
        assertEquals("150\tevent90", log.lines().first())
        assertEquals("11\tevent11", log.lines().last())
    }

    @Test fun serverResponsesCannotInjectExtraEventsOrExposeCredentials() {
        val raw = "HTTP 401 https://user:secret@example.org/folder/ Authorization: Basic secret\nother secret"
        assertEquals("HTTP 401 … …", SyncLogPolicy.message(raw))
        assertEquals("BOOX Tab", SyncLogPolicy.label(" BOOX\n\tTab "))
        assertEquals("", SyncLogPolicy.label(null))
        assertEquals(48, SyncLogPolicy.label("x".repeat(100)).length)
    }
}
