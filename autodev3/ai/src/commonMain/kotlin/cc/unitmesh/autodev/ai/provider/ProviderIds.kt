package cc.unitmesh.autodev.ai.provider

// Pi's UTF-16 shortHash keeps replay ids stable when crossing providers.
internal fun providerShortHash(text: String): String {
    var a = 0xdeadbeefu
    var b = 0x41c6ce57u
    for (character in text) {
        val code = character.code.toUInt()
        a = (a xor code) * 2654435761u
        b = (b xor code) * 1597334677u
    }
    a = ((a xor (a shr 16)) * 2246822507u) xor ((b xor (b shr 13)) * 3266489909u)
    b = ((b xor (b shr 16)) * 2246822507u) xor ((a xor (a shr 13)) * 3266489909u)
    return b.toString(36) + a.toString(36)
}
