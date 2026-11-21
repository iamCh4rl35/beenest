# Metody mostu JavaScript (window.BeeNestAndroid) muszą zostać pod swoimi nazwami
-keepclassmembers class pl.beenest.app.MainActivity$Bridge {
    @android.webkit.JavascriptInterface <methods>;
}
