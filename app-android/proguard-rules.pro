# OmniMesh R8 / ProGuard keep rules (Phase 8 release packaging)
-keepattributes Signature,InnerClasses,EnclosingMethod
-keepattributes SourceFile,LineNumberTable

# Preserve coroutine service, transport, and core storage interfaces across shrinking
-keep class com.omnimesh.core.service.** { *; }
-keep class com.omnimesh.core.transport.** { *; }
-keep class com.omnimesh.transport.** { *; }

# Room database & generated implementations
-keep class * extends androidx.room.RoomDatabase { *; }
-keep @androidx.room.Entity class * { *; }
-keep class com.omnimesh.app.data.db.** { *; }

# SQLCipher native JNI bridge
-keep class net.zetetic.database.** { *; }
-keep class net.zetetic.database.sqlcipher.** { *; }

# LazySodium & JNA native bindings
-keep class com.goterl.lazysodium.** { *; }
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.Library { *; }
-keep class * extends com.sun.jna.Structure { *; }
-dontwarn java.awt.**
-dontwarn com.sun.jna.**

# secp256k1-kmp JNI bindings
-keep class fr.acinq.secp256k1.** { *; }

# OkHttp optional platform TLS providers
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn org.bouncycastle.**
-dontwarn javax.annotation.**
