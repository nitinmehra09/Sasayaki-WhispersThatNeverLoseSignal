# OmniMesh R8 / ProGuard keep rules (Phase 8 release packaging)
-keepattributes Signature,InnerClasses,EnclosingMethod
-keepattributes SourceFile,LineNumberTable

# Preserve coroutine service interfaces and models across shrinking
-keep class com.omnimesh.core.service.** { *; }
-keep class com.omnimesh.transport.** { *; }
