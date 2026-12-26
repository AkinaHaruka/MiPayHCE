package com.akinachan.mipayhce.kit

object MiPayHCEKitCardId {
    const val PREFIX_STANDARD = "MIPAY_HCE:"
    const val PREFIX_EXTENDED = "MIPAY_HCE:ENH:"

    fun isStandardCard(cardId: String?): Boolean {
        if (cardId == null) return false
        return cardId.startsWith(PREFIX_STANDARD) &&
            !cardId.startsWith(PREFIX_EXTENDED) &&
            cardId.length > PREFIX_STANDARD.length
    }

    fun isExtendedCard(cardId: String?): Boolean {
        if (cardId == null || !cardId.startsWith(PREFIX_EXTENDED)) return false
        val body = cardId.removePrefix(PREFIX_EXTENDED)
        val colonIndex = body.indexOf(':')
        if (colonIndex <= 0 || colonIndex >= body.lastIndex) return false
        val serviceKey = body.substring(0, colonIndex)
        val slashIndex = serviceKey.indexOf('/')
        return slashIndex > 0 && slashIndex < serviceKey.lastIndex
    }

    fun extractExtendedServiceKey(cardId: String?): String? {
        if (!isExtendedCard(cardId)) return null
        val body = cardId!!.removePrefix(PREFIX_EXTENDED)
        return body.substringBefore(':')
    }

    fun extractExtendedRawCardId(cardId: String?): String? {
        if (!isExtendedCard(cardId)) return null
        val body = cardId!!.removePrefix(PREFIX_EXTENDED)
        return body.substringAfter(':').takeIf { it.isNotEmpty() }
    }

    fun extractStandardCardId(cardId: String?): String? {
        if (!isStandardCard(cardId)) return null
        return cardId!!.removePrefix(PREFIX_STANDARD).takeIf { it.isNotEmpty() }
    }

    fun buildStandardCardId(id: String): String = "$PREFIX_STANDARD$id"

    fun buildExtendedCardId(serviceKey: String, rawCardId: String): String =
        "$PREFIX_EXTENDED$serviceKey:$rawCardId"
}
