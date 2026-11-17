package com.eddyslarez.kmpsiprtc.services.matrix

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import net.folivo.trixnity.core.model.events.m.room.RoomMessageEventContent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class RoomMessageFieldsTest {

    private fun unknown(raw: String): RoomMessageEventContent.Unknown {
        val json = Json.parseToJsonElement(raw).jsonObject
        return RoomMessageEventContent.Unknown(
            type = (json["msgtype"] as kotlinx.serialization.json.JsonPrimitive).content,
            body = (json["body"] as kotlinx.serialization.json.JsonPrimitive).content,
            raw = json,
            formattedBody = (json["formatted_body"] as? kotlinx.serialization.json.JsonPrimitive)?.content,
        )
    }

    @Test
    fun imagenAgrupadaConservaMxcPieYMarca() {
        val fields = roomMessageFields(
            unknown(
                """
                {"msgtype":"m.image","body":"Смотрите","filename":"plan.png","url":"mxc://srv/abc",
                 "formatted_body":"<b>Смотрите</b>",
                 "info":{"mimetype":"image/png","size":2048,"w":640,"h":480},
                 "com.backoffice.attachments":{"group":"g1","index":1,"total":2}}
                """.trimIndent(),
            ),
        )
        val media = assertNotNull(fields.media)
        assertEquals(MessageType.IMAGE, fields.type)
        assertEquals("mxc://srv/abc", media.mxcUrl)
        assertEquals("plan.png", media.fileName)
        assertEquals("Смотрите", media.caption)
        assertEquals("<b>Смотрите</b>", media.captionFormattedBody)
        assertEquals("image/png", media.mimeType)
        assertEquals(2048L, media.size)
        assertEquals(640, media.width)
        assertEquals(480, media.height)
        val backoffice = assertNotNull(fields.backofficeContent)
        assertNotNull(Json.parseToJsonElement(backoffice).jsonObject["com.backoffice.attachments"] as? JsonObject)
    }

    @Test
    fun archivoSinPieNoTieneCaption() {
        val fields = roomMessageFields(
            unknown(
                """{"msgtype":"m.file","body":"a.pdf","filename":"a.pdf","url":"mxc://srv/f",
                   "com.backoffice.forwarded":{"sender_id":"@a:srv","sender_name":"Анна","room_id":"!r","room_name":null,"event_id":"${'$'}e"}}""",
            ),
        )
        assertNull(fields.media?.caption)
        assertEquals("a.pdf", fields.media?.fileName)
    }

    @Test
    fun transcripcionEsTextoConContenidoBackoffice() {
        val fields = roomMessageFields(
            unknown(
                """{"msgtype":"com.backoffice.transcription","body":"Транскрибация митинга — участников: 2",
                   "url":"mxc://srv/t","transcribation_id":"t1","participants":["Анна","Иван"]}""",
            ),
        )
        assertEquals(MessageType.TEXT, fields.type)
        assertNull(fields.media)
        assertNotNull(fields.backofficeContent)
    }

    @Test
    fun imagenConUrlEnClaroNoEsMediaCifrada() {
        val fields = roomMessageFields(
            unknown(
                """{"msgtype":"m.image","body":"a.png","filename":"a.png","url":"mxc://srv/a",
                   "com.backoffice.attachments":{"group":"g1","index":0,"total":1}}""",
            ),
        )
        assertEquals(false, fields.media?.encrypted)
    }

    @Test
    fun imagenConFileEsMediaCifradaYConservaSuMxc() {
        val fields = roomMessageFields(
            unknown(
                """{"msgtype":"m.image","body":"a.png","filename":"a.png",
                   "file":{"url":"mxc://srv/enc","key":{"k":"x"},"iv":"y","hashes":{"sha256":"z"},"v":"v2"},
                   "com.backoffice.attachments":{"group":"g1","index":0,"total":1}}""",
            ),
        )
        val media = assertNotNull(fields.media)
        assertEquals(true, media.encrypted)
        assertEquals("mxc://srv/enc", media.mxcUrl)
    }

    @Test
    fun textoNormalNoGuardaContenido() {
        val fields = roomMessageFields(RoomMessageEventContent.TextBased.Text(body = "hola"))
        assertNull(fields.backofficeContent)
        assertNull(fields.media)
    }
}
