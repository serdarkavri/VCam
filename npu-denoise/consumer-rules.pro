# Qualcomm's QNN delegate ships no rules of its own; its JNI library calls back into these classes
-keep class com.qualcomm.qti.** { *; }
-keep class org.tensorflow.lite.** { *; }
-dontwarn org.tensorflow.lite.**
