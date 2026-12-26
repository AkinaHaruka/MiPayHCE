package com.akinachan.mipayhce.xposed.common.kit;

import android.os.Bundle;
import com.akinachan.mipayhce.xposed.common.kit.INfcKitBridge;

oneway interface ITsmKitBridge {
    void onNfcConnected(INfcKitBridge nfcBridge);
    void showTransactionResult(String cardId, boolean success, boolean hasAmount, long amountFen, String message);
    void updateCardBalance(String cardId, boolean showBalance, long balanceFen, boolean showRechargeButton);
    void syncBalanceOverlays(in List<Bundle> overlays);
}
