package com.akinachan.mipayhce.xposed.core.port

enum class RoutingAction {
    APPLY_TARGET,
    RESTORE_DEFAULT
}

enum class ActivationMode {
    TRANSIENT,
    PERSISTENT
}

enum class CardCategory {
    ACCESS,
    TRANSIT,
    PAYMENT,
    GENERIC
}

data class VirtualCardDescriptor(
    val cardId: String,
    val displayName: String,
    val category: CardCategory = CardCategory.ACCESS,
    val realAids: List<String>,
    val requireAuth: Boolean,
    val isEnhanced: Boolean
)

data class BalanceOverlayData(
    val balanceFen: Long,
    val showRechargeButton: Boolean
)

data class TransactionResultData(
    val cardId: String,
    val success: Boolean,
    val hasAmount: Boolean,
    val amountFen: Long,
    val message: String,
    val currentBalanceFen: Long? = null
)
