package de.schusterimweb.voicechat.data

data class ChatMessage(
    val id: Long,
    val role: Role,
    val text: String,
    val timestamp: Long = System.currentTimeMillis(),
    /** Absolute URL of a chart image attached to this message (null = none). */
    val chartUrl: String? = null,
) {
    enum class Role { USER, ASSISTANT, SYSTEM }
}
