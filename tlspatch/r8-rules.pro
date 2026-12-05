# smali から呼ぶ入口だけ名前を残す
-keep class tlscompat.TlsCompat {
    public static <methods>;
}
-keep class tlscompat.MediaHost {
    public static <methods>;
}
-keep class tlscompat.StoryFix {
    public static <methods>;
}

# Bouncy Castle を含め他は全部リネームして tlscompat.z に移す。
# Android 2.3 本体に入っている古い org.bouncycastle とクラス名が衝突するのを避けるため。
-repackageclasses 'tlscompat.z'
-allowaccessmodification
-keepattributes Exceptions
-dontwarn **
