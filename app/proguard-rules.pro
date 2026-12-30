# SDK keep rules for MuseTrustManager, MuseOpusNative, and MuseWakeWordNative are bundled in
# the muse-gadget-android AAR consumer-rules.pro files. Add app-specific rules here if needed.
-keepclasseswithmembernames,includedescriptorclasses class jp.nuits.echomuse.wakeword.KoyoriWakeWordNative {
    native <methods>;
}
