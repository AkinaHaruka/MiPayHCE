package com.akinachan.mipayhce.kit;

import com.akinachan.mipayhce.kit.IMiPayHCEKitHost;

oneway interface IMiPayHCEKitModule {
    void onModuleLoaded(IMiPayHCEKitHost host, int hostApiVersion);
    void onModuleUnloaded();
    void onCardSelected(String cardId);
    void onCardDeselected(String cardId);
    void onCardActived(String cardId);
    void onCardDeactived(String cardId);
    void onPhoneReceivedApdu(String cardId, in byte[] apdu);
    void onPhoneSentApdu(String cardId, in byte[] apdu);
    void onChargeButtonPressed(String cardId);
}
