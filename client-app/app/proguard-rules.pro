# Narrowed R8 rules for Tone Client (OkHttp/Okio ship their own consumer rules; keep WebRTC JNI & QR scanner only).
-keep class ru.gsmbridge.** { *; }
-keep class org.webrtc.** { *; }
-keep class com.journeyapps.barcodescanner.** { *; }
-keep class com.google.zxing.qrcode.** { *; }
-keep class com.google.zxing.MultiFormatReader { *; }
-keep class com.google.zxing.BarcodeFormat { *; }
-keep class com.google.zxing.DecodeHintType { *; }

-dontwarn org.webrtc.**
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
-dontwarn android.os.SystemProperties
-dontwarn kotlin.annotations.**
