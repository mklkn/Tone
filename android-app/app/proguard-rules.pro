# Conservative R8 rules for Tone Server (preserves all app code, WebRTC JNI, WebSocket, OkHttp, ZXing).
-keep class ru.gsmbridge.** { *; }
-keep class org.webrtc.** { *; }
-keep class org.java_websocket.** { *; }
-keep class okhttp3.** { *; }
-keep class okio.** { *; }
-keep class com.google.zxing.** { *; }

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
