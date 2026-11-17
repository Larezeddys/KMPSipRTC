package com.eddyslarez.kmpsiprtc.services.matrix

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import net.folivo.trixnity.core.model.events.m.RelatesTo
import net.folivo.trixnity.core.model.events.m.room.ImageInfo
import net.folivo.trixnity.core.model.events.m.room.RoomMessageEventContent
import net.folivo.trixnity.core.model.events.m.room.VideoInfo

/** Campos de un `m.room.message` ya interpretados, comunes al sync y a las lecturas del servidor. */
internal data class RoomMessageFields(
    val type: MessageType,
    val body: String,
    val replyToEventId: String?,
    val threadRootId: String?,
    val formattedBody: String?,
    val format: String?,
    val mentionedUserIds: Set<String>,
    val mentionsRoom: Boolean,
    val chainRoot: String?,
    val reactionRequiredTerm: String?,
    val reactionRequiredDue: String?,
    val isDutyMessage: Boolean,
    val backofficeContent: String?,
    val media: RoomMessageMedia?,
)

internal data class RoomMessageMedia(
    val mxcUrl: String?,
    val fileName: String,
    val caption: String?,
    val captionFormattedBody: String?,
    val mimeType: String?,
    val size: Long?,
    val width: Int?,
    val height: Int?,
    val encrypted: Boolean,
)

internal fun messageTypeOf(msgtype: String): MessageType = when (msgtype) {
    "m.image" -> MessageType.IMAGE
    "m.video" -> MessageType.VIDEO
    "m.audio" -> MessageType.AUDIO
    "m.file" -> MessageType.FILE
    "m.notice" -> MessageType.NOTICE
    else -> MessageType.TEXT
}

internal fun roomMessageFields(content: RoomMessageEventContent): RoomMessageFields {
    val raw = (content as? RoomMessageEventContent.Unknown)?.raw
    val relatesTo = content.relatesTo
    val rawReplyTo = raw?.objectField("m.relates_to")?.objectField("m.in_reply_to")?.stringField("event_id")
    val replyToEventId = when (relatesTo) {
        is RelatesTo.Reply -> relatesTo.replyTo.eventId.full
        is RelatesTo.Thread -> relatesTo.replyTo?.eventId?.full
        else -> rawReplyTo
    }
    val reactionRequired = raw?.objectField("com.backoffice.reaction_required")
    val type = messageTypeOf(content.type)
    val isMedia = type == MessageType.IMAGE || type == MessageType.VIDEO ||
        type == MessageType.AUDIO || type == MessageType.FILE
    return RoomMessageFields(
        type = type,
        body = content.body,
        replyToEventId = replyToEventId,
        threadRootId = (relatesTo as? RelatesTo.Thread)?.eventId?.full,
        formattedBody = content.formattedBody,
        format = content.format,
        mentionedUserIds = content.mentions?.users?.mapTo(mutableSetOf()) { it.full }.orEmpty(),
        mentionsRoom = content.mentions?.room == true,
        chainRoot = raw?.objectField("com.backoffice.chain")?.stringField("root"),
        reactionRequiredTerm = reactionRequired?.stringField("term"),
        reactionRequiredDue = reactionRequired?.stringField("due"),
        isDutyMessage = (raw?.get("com.backoffice.duty") as? JsonPrimitive)?.booleanOrNull == true,
        backofficeContent = raw?.takeIf { hasBackofficeFields(it) || content.type.startsWith(BACKOFFICE_PREFIX) }
            ?.toString(),
        media = if (isMedia) roomMessageMedia(content, raw) else null,
    )
}

private fun roomMessageMedia(content: RoomMessageEventContent, raw: JsonObject?): RoomMessageMedia {
    val fileBased = content as? RoomMessageEventContent.FileBased
    val rawInfo = raw?.objectField("info")
    val declaredName = fileBased?.fileName ?: raw?.stringField("filename")
    val caption = content.body.takeIf { declaredName != null && it != declaredName }
    val plainUrl = fileBased?.url ?: raw?.stringField("url")
    return RoomMessageMedia(
        mxcUrl = plainUrl ?: fileBased?.file?.url ?: raw?.objectField("file")?.stringField("url"),
        fileName = declaredName ?: content.body,
        caption = caption,
        captionFormattedBody = caption?.let { content.formattedBody },
        mimeType = fileBased?.info?.mimeType ?: rawInfo?.stringField("mimetype"),
        size = fileBased?.info?.size ?: rawInfo?.longField("size"),
        width = (fileBased?.info as? ImageInfo)?.width ?: (fileBased?.info as? VideoInfo)?.width
            ?: rawInfo?.intField("w"),
        height = (fileBased?.info as? ImageInfo)?.height ?: (fileBased?.info as? VideoInfo)?.height
            ?: rawInfo?.intField("h"),
        encrypted = plainUrl == null && (fileBased?.file != null || raw?.objectField("file") != null),
    )
}

private const val BACKOFFICE_PREFIX = "com.backoffice."

internal fun JsonObject.objectField(key: String): JsonObject? = this[key] as? JsonObject

internal fun JsonObject.stringField(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.longField(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull

private fun JsonObject.intField(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
