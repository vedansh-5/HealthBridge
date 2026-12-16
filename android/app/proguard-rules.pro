# DailySummary uses the SDK's public field names to label workout types.
-keepclassmembers class androidx.health.connect.client.records.ExerciseSessionRecord {
    public static final int EXERCISE_TYPE_*;
}
-keepclassmembers class androidx.health.connect.client.records.ExerciseSegment {
    public static final int EXERCISE_SEGMENT_TYPE_*;
}

# Ktor's optional desktop debugger probe catches missing JVM management APIs.
-dontwarn java.lang.management.ManagementFactory
-dontwarn java.lang.management.RuntimeMXBean

# JSch selects these algorithms and authentication handlers by class name.
-keep class com.jcraft.jsch.DHEC256 { <init>(); }
-keep class com.jcraft.jsch.UserAuthNone { <init>(); }
-keep class com.jcraft.jsch.UserAuthPublicKey { <init>(); }
-keep class com.jcraft.jsch.jce.Random { <init>(); }
-keep class com.jcraft.jsch.jce.ECDHN { <init>(); }
-keep class com.jcraft.jsch.jce.AES128GCM { <init>(); }
-keep class com.jcraft.jsch.jce.SHA256 { <init>(); }
-keep class com.jcraft.jsch.jce.SHA512 { <init>(); }
-keep class com.jcraft.jsch.jce.SignatureECDSA256 { <init>(); }
-keep class com.jcraft.jsch.jce.SignatureRSASHA256 { <init>(); }
-keep class com.jcraft.jsch.jce.SignatureRSASHA512 { <init>(); }
-keep class com.jcraft.jsch.jce.HMACSHA256ETM { <init>(); }
