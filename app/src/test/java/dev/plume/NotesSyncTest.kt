package dev.plume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class NotesSyncTest {
    @Test fun roundTripJson() {
        val original = NotesState(
            updatedAt = 1765794000000L,
            todos = listOf(
                TodoItem("t_1", "Milch kaufen", false, 100L),
                TodoItem("t_2", "Update testen", true, 200L)
            ),
            notes = listOf(
                NoteItem("n_1", "Ideen", "Zeile 1\nZeile 2", 300L)
            )
        )
        val parsed = NotesSync.parseJson(NotesSync.toJson(original))
        assertEquals(original.updatedAt, parsed.updatedAt)
        assertEquals(2, parsed.todos.size)
        assertEquals("Milch kaufen", parsed.todos[0].text)
        assertFalse(parsed.todos[0].done)
        assertTrue(parsed.todos[1].done)
        assertEquals(1, parsed.notes.size)
        assertEquals("Ideen", parsed.notes[0].title)
        assertEquals("Zeile 1\nZeile 2", parsed.notes[0].body)
    }

    @Test fun decodePairingCodeSupportsBase64AndRawJson() {
        val json = """{"target":"user/plume-notes-data","token":"ghp_secret123"}"""
        val b64 = Base64.getEncoder().encodeToString(json.toByteArray(Charsets.UTF_8))
        val fromB64 = NotesSync.decodePairingCode(b64)
        assertNotNull(fromB64)
        assertEquals("user/plume-notes-data", fromB64!!.first)
        assertEquals("ghp_secret123", fromB64.second)

        val fromRaw = NotesSync.decodePairingCode(json)
        assertEquals(fromB64, fromRaw)
        assertNull(NotesSync.decodePairingCode("not-valid-base64!!!"))
    }
}
