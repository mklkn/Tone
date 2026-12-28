# Narrowed R8 rules for Tone Server (OkHttp/Okio ship their own consumer rules; keep WebRTC JNI, WebSocket & QR encoder only).
-keep class ru.gsmbridge.** { *; }
-keep class org.webrtc.** { *; }
-keep class org.java_websocket.** { *; }
-keep class com.google.zxing.qrcode.QRCodeWriter { *; }
-keep class com.google.zxing.EncodeHintType { *; }
-keep class com.google.zxing.BarcodeFormat { *; }

-dontwarn org.webrtc.**
-dontwarn org.java_websocket.**
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
-dontwarn android.os.SystemProperties
-dontwarn kotlin.annotations.**
