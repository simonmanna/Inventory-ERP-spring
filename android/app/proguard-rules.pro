# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keep,includedescriptorclasses class com.poscafe.pos.**$$serializer { *; }
-keepclassmembers class com.poscafe.pos.** { *** Companion; }
-keepclasseswithmembers class com.poscafe.pos.** { kotlinx.serialization.KSerializer serializer(...); }

# SQLCipher
-keep class net.zetetic.database.** { *; }

# WorkManager builds these by reflection through their no-arg constructor. AGP 9's strict R8 keep rules no longer keep
# <init> from WorkManager 2.9's own "-keep class * extends InputMerger", so no sync or backup job could start.
-keep class * extends androidx.work.InputMerger { <init>(); }
-keep class * extends androidx.work.ListenableWorker { <init>(android.content.Context, androidx.work.WorkerParameters); }
