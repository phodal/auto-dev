package cc.unitmesh.autodev.ai.provider

actual fun platformChatTransport(): ChatHttpTransport = AndroidChatHttpTransport()
