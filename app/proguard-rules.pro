# Keepwise ProGuard & R8 Optimization Rules

# SQLCipher
-keep class net.sqlcipher.** { *; }
-keep class net.zetetic.** { *; }
-dontwarn net.sqlcipher.**
-dontwarn net.zetetic.**

# Google Tink Cryptography
-keep class com.google.crypto.tink.** { *; }
-dontwarn com.google.crypto.tink.**

# Room Database & SQLite
-keep class androidx.room.** { *; }
-keep class * extends androidx.room.RoomDatabase
-dontwarn androidx.room.paging.**
-keep @androidx.room.Entity class * { *; }
-keep @androidx.room.Dao interface * { *; }
-keep class * extends androidx.room.RoomDatabase { *; }
-keep class *_Impl { *; }

# WorkManager
-keep class * extends androidx.work.Worker { *; }
-keep class * extends androidx.work.CoroutineWorker { *; }
-keep class * extends androidx.work.ListenableWorker { *; }

# Kotlinx Serialization
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod
-keepclassmembers class * {
    @kotlinx.serialization.Serializable <fields>;
}
-keep class kotlinx.serialization.json.** { *; }
-keepclassmembers class * {
    *** Companion;
}
-keepclassmembers class * {
    @kotlinx.serialization.SerialInfo *;
}

# Navigation, Manifest Components, Reflection, Enums & ViewModels
-keep class com.example.KeepwiseApplication { *; }
-keep class * extends android.app.backup.BackupAgent
-keep class * extends android.content.BroadcastReceiver
-keep class * extends androidx.lifecycle.ViewModel {
    <init>(...);
}
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keep class com.example.data.db.Converters { *; }
-keep class com.example.ui.navigation.KeepwiseRoute** { *; }
-keep class com.example.ui.dashboard.DashboardTab { *; }

# Google Drive REST & OkHttp
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn org.bouncycastle.**

# Google Play In-App Updates
-dontwarn com.google.android.play.core.**
