# Conservative R8 rules for Tone Client (preserves all app code, WebRTC JNI, OkHttp, ZXing/QR scanner).
-keep class ru.gsmbridge.** { *; }
-keep class org.webrtc.** { *; }
-keep class okhttp3.** { *; }
-keep class okio.** { *; }
-keep class com.google.zxing.** { *; }
-keep class com.journeyapps.** { *; }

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
