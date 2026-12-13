# jump3r（MP3 エンコーダ）はそのまま残す
-keep class de.sciss.jump3r.** { *; }
# jump3r の一部（使っていない LameEncoder など）は Android にない javax.sound を参照している
-dontwarn javax.sound.**

# youtubedl-android（yt-dlp の呼び出しと結果の JSON 変換）
-keep class com.yausername.** { *; }
-keep class com.fasterxml.jackson.** { *; }
-dontwarn com.fasterxml.jackson.**
-dontwarn java.beans.**
-dontwarn org.w3c.dom.bootstrap.**
# yt-dlp の展開に使う Apache Commons（Compress の拡張フィールドはリフレクションで生成される）
-keep class org.apache.commons.compress.** { *; }
-keep class org.apache.commons.io.** { *; }
-dontwarn org.apache.commons.compress.**
-dontwarn org.tukaani.xz.**
-dontwarn org.brotli.**
-dontwarn com.github.luben.zstd.**
