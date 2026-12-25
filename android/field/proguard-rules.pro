-keepattributes *Annotation*, InnerClasses
-keep,includedescriptorclasses class com.inventoryerp.field.**$$serializer { *; }
-keepclassmembers class com.inventoryerp.field.** { *** Companion; }
-keepclasseswithmembers class com.inventoryerp.field.** { kotlinx.serialization.KSerializer serializer(...); }
-keep class net.zetetic.database.** { *; }
# WorkManager builds these by reflection
-keep class * extends androidx.work.InputMerger { <init>(); }
-keep class * extends androidx.work.ListenableWorker { <init>(android.content.Context, androidx.work.WorkerParameters); }
