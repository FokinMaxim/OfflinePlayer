package com.example.offlineplayer.ui.edit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class MediaDraftTest {
    @Test fun `manual title and clearing take precedence over a delayed suggestion`() {
        val found = UrlCheck.Found("Название с сервера", 10)
        val draft = MediaDraft(null).reduce(DraftAction.Rename("Мой заголовок"))
        assertEquals("Мой заголовок", draft.title(found))
        val cleared = draft.reduce(DraftAction.Rename(""))
        assertEquals("", cleared.title(found))
        assertEquals(found.title, cleared.reduce(DraftAction.ChangeUrl("https://example.org")).title(found))
    }

    @Test fun `stale result and late completion cannot reopen a saved editor`() {
        val editing = MediaEditState.Editing(null, revision = 2)
        val result = EditAction.Checked(1, UrlCheck.Found("Старое название", 5))
        assertSame(editing, reduceEdit(editing, result))
        assertSame(MediaEditState.Saved, reduceEdit(MediaEditState.Saved, result))
    }
}
