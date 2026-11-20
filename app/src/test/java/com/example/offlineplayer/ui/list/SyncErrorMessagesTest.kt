package com.example.offlineplayer.ui.list

import com.example.offlineplayer.network.AuthException
import com.example.offlineplayer.network.ServerException
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

class SyncErrorMessagesTest {

    @Test
    fun `each kind of failure gets its own message`() {
        assertEquals("Сервер не принял токен. Данные сохранены на телефоне", AuthException().toSyncMessage())
        assertEquals(
            "Сервер ответил ошибкой (500). Данные сохранены на телефоне",
            ServerException(500, "boom").toSyncMessage()
        )
        assertEquals("Нет связи с сервером. Показаны данные с телефона", SocketTimeoutException().toSyncMessage())
        assertEquals("Нет связи с сервером. Показаны данные с телефона", IOException().toSyncMessage())
    }
}
