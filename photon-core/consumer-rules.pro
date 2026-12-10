# PhotonCamera is reached from native code by name and reads its own classes by reflection.
-keep class com.particlesdevs.photoncamera.** { *; }
-keep class com.vcam.photon.** { *; }

# Photon's preference screen is inflated by class name to write its defaults.
-keep class * extends androidx.preference.Preference { <init>(android.content.Context, android.util.AttributeSet); }
