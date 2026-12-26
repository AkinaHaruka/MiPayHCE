package com.akinachan.mipayhce.kit;

import android.content.Intent;
import android.os.Bundle;

interface IMiPayHCEKitHost {
    int startActivity(in Intent intent);
    int startService(in Intent intent, boolean foreground);
    int showTransactionResult(String cardId, boolean success, boolean hasAmount, long amountFen, String message);
    int updateCardBalance(String cardId, boolean showBalance, long balanceFen, boolean showRechargeButton);
    List<Bundle> getScopedCards();
}
