package dev.sophi.gateway.discord

import dev.sophi.gateway.chat.ChatGateway
import dev.sophi.gateway.chat.ChatPort
import dev.sophi.gateway.chat.ChatState
import dev.sophi.gateway.chat.ChatStatus

// The gateway is channel-neutral now (dev.sophi.gateway.chat); Discord is one ChatPort like the others.
// These names keep the companion compiling until it moves over.

@Deprecated("Use ChatGateway", ReplaceWith("ChatGateway", "dev.sophi.gateway.chat.ChatGateway"))
typealias DiscordGateway = ChatGateway
@Deprecated("Use ChatPort", ReplaceWith("ChatPort", "dev.sophi.gateway.chat.ChatPort"))
typealias DiscordPort = ChatPort
@Deprecated("Use ChatStatus", ReplaceWith("ChatStatus", "dev.sophi.gateway.chat.ChatStatus"))
typealias DiscordStatus = ChatStatus
@Deprecated("Use ChatState", ReplaceWith("ChatState", "dev.sophi.gateway.chat.ChatState"))
typealias DiscordState = ChatState
@Deprecated("Moved", ReplaceWith("Pairing", "dev.sophi.gateway.chat.Pairing"))
typealias Pairing = dev.sophi.gateway.chat.Pairing
@Deprecated("Moved", ReplaceWith("TokenStore", "dev.sophi.gateway.chat.TokenStore"))
typealias TokenStore = dev.sophi.gateway.chat.TokenStore
@Deprecated("Moved", ReplaceWith("OutgoingMessage", "dev.sophi.gateway.chat.OutgoingMessage"))
typealias OutgoingMessage = dev.sophi.gateway.chat.OutgoingMessage
@Deprecated("Moved", ReplaceWith("Button", "dev.sophi.gateway.chat.Button"))
typealias Button = dev.sophi.gateway.chat.Button
@Deprecated("Moved", ReplaceWith("ActionRow", "dev.sophi.gateway.chat.ActionRow"))
typealias ActionRow = dev.sophi.gateway.chat.ActionRow

@Deprecated("Moved", ReplaceWith("VOICE_NEEDS_MODEL", "dev.sophi.gateway.chat.VOICE_NEEDS_MODEL"))
const val VOICE_NEEDS_MODEL = dev.sophi.gateway.chat.VOICE_NEEDS_MODEL
@Deprecated("Moved", ReplaceWith("VOICE_TOO_LONG", "dev.sophi.gateway.chat.VOICE_TOO_LONG"))
const val VOICE_TOO_LONG = dev.sophi.gateway.chat.VOICE_TOO_LONG
@Deprecated("Moved", ReplaceWith("TAKES_TEXT_VOICE_PHOTOS", "dev.sophi.gateway.chat.TAKES_TEXT_VOICE_PHOTOS"))
const val TAKES_TEXT_VOICE_PHOTOS = dev.sophi.gateway.chat.TAKES_TEXT_VOICE_PHOTOS
@Deprecated("Moved", ReplaceWith("BUSY_PHOTO", "dev.sophi.gateway.chat.BUSY_PHOTO"))
const val BUSY_PHOTO = dev.sophi.gateway.chat.BUSY_PHOTO
@Deprecated("Moved", ReplaceWith("NEW_CHAT_STARTED", "dev.sophi.gateway.chat.NEW_CHAT_STARTED"))
const val NEW_CHAT_STARTED = dev.sophi.gateway.chat.NEW_CHAT_STARTED
@Deprecated("Moved", ReplaceWith("NEW_CHAT_STARTED_MEMBER", "dev.sophi.gateway.chat.NEW_CHAT_STARTED_MEMBER"))
const val NEW_CHAT_STARTED_MEMBER = dev.sophi.gateway.chat.NEW_CHAT_STARTED_MEMBER
@Deprecated("Moved", ReplaceWith("CANT_READ_PHOTOS", "dev.sophi.gateway.chat.CANT_READ_PHOTOS"))
const val CANT_READ_PHOTOS = dev.sophi.gateway.chat.CANT_READ_PHOTOS
@Deprecated("Moved", ReplaceWith("ENDED_ON_MAC", "dev.sophi.gateway.chat.ENDED_ON_MAC"))
const val ENDED_ON_MAC = dev.sophi.gateway.chat.ENDED_ON_MAC
@Deprecated("Moved", ReplaceWith("QUESTION_ENDED_MEMBER", "dev.sophi.gateway.chat.QUESTION_ENDED_MEMBER"))
const val QUESTION_ENDED_MEMBER = dev.sophi.gateway.chat.QUESTION_ENDED_MEMBER
