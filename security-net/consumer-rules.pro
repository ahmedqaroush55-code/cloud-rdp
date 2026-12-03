# Keep BouncyCastle & sshj security provider classes for release builds
-keep class org.bouncycastle.** { *; }
-keep class net.schmizz.sshj.** { *; }
-dontwarn org.bouncycastle.**
-dontwarn org.slf4j.**
