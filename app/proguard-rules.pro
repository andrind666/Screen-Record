# ProGuard / R8 rules untuk Fast ScreenRecord (Release Build)
-optimizationpasses 5
-allowaccessmodification
-repackageclasses ''

# Simpan entry point yang direferensikan di AndroidManifest.xml
-keep public class com.example.SettingsActivity extends android.app.Activity
-keep public class com.example.PermissionActivity extends android.app.Activity
-keep public class com.example.ScreenRecordTileService extends android.service.quicksettings.TileService
-keep public class com.example.ScreenRecordService extends android.app.Service

# Pastikan callback & metode native framework MediaCodec / MediaProjection tidak di-strip
-keepclassmembers class * extends android.media.projection.MediaProjection$Callback {
    public void onStop();
}

# Hapus seluruh pemanggilan Log di APK Release agar lebih kecil & cepat
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
    public static int w(...);
    public static int e(...);
}
