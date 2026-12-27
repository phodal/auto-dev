package cc.unitmesh.autodev.ai.provider

/** Each target owns its HTTP implementation and its cancellation mechanism. */
expect fun platformChatTransport(): ChatHttpTransport
