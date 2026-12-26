package com.akinachan.mipayhce.xposed.common.kit;

oneway interface INfcKitBridge {
    void onChargeButtonPressed(String cardId);
}
