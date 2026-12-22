#include <jni.h>
#include <stdint.h>

#include "nci/nci_uid_controller.h"

extern "C" JNIEXPORT jint JNICALL
Java_com_akinachan_mipayhce_xposed_nfc_NciNativeBridge_nativeSetUid(
    JNIEnv* env,
    jclass /* clazz */,
    jbyteArray uid_bytes
) {
    if (uid_bytes == nullptr) {
        return static_cast<jint>(mipayhce::nci::set_listen_a_uid(nullptr, 0));
    }

    const jsize jlen = env->GetArrayLength(uid_bytes);
    if (jlen == 0) {
        return static_cast<jint>(mipayhce::nci::set_listen_a_uid(nullptr, 0));
    }
    if (jlen != 4 && jlen != 7 && jlen != 10) {
        return static_cast<jint>(mipayhce::nci::set_listen_a_uid(nullptr, static_cast<size_t>(jlen)));
    }

    uint8_t buf[16] = {0};
    env->GetByteArrayRegion(uid_bytes, 0, jlen, reinterpret_cast<jbyte*>(buf));
    return static_cast<jint>(mipayhce::nci::set_listen_a_uid(buf, static_cast<size_t>(jlen)));
}
