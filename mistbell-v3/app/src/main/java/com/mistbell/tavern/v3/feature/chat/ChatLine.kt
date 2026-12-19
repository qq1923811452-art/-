package com.mistbell.tavern.v3.feature.chat

internal data class ChatLine(
    val id: String,
    val role: String,
    val content: String,
    val createdAtEpochMillis: Long,
    val deliveryState: PersistedChatMessage.DeliveryState,
    /** Group chats only: which participant produced this assistant message. */
    val speakerId: String? = null,
    val speakerName: String? = null,
    /** All generated alternatives for this assistant message; index 0 is the first reply. */
    val variants: List<String> = emptyList(),
    val activeVariant: Int = 0,
    /** Image or 16 kHz WAV voice attachments associated with this message. */
    val attachments: List<ChatMediaAttachment> = emptyList(),
) {
    /** Updates the visible alternative as well as the compatibility content field. */
    fun withEditedContent(updated: String): ChatLine =
        copy(
            content = updated,
            variants =
                if (variants.isEmpty()) {
                    emptyList()
                } else {
                    variants.mapIndexed { index, text ->
                        if (index == activeVariant) updated else text
                    }
                },
        )

    /** Text of the currently selected alternative, falling back to [content]. */
    val activeContent: String
        get() = variants.getOrNull(activeVariant) ?: content
}
