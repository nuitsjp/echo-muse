# SDK keep rules for MuseTrustManager, MuseOpusNative, and MuseWakeWordNative are bundled in
# the muse-gadget-android AAR consumer-rules.pro files. Add app-specific rules here if needed.

# ONNX Runtime calls back into its Java classes from native code.
-keep class ai.onnxruntime.** { *; }
