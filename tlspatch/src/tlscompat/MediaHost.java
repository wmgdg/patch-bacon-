package tlscompat;

import java.util.Locale;

/**
 * 画像判定の文字列比較の置き換え。
 * 比較相手が "imgur.com" を含む判定のとき、i.redd.it / preview.redd.it の URL も一致したことにする。
 * patch_smali.py が、"imgur.com" の文字列定数を持つメソッド内の String 比較だけをここへ向け替える。
 */
public final class MediaHost {
    private static final String[] TRIGGERS = { "imgur.com" };
    private static final String[] REDDIT = {
        "i.redd.it", "preview.redd.it", "external-preview.redd.it", "i.reddituploads.com",
    };

    private MediaHost() {}

    static boolean trigger(Object o) {
        if (o == null) return false;
        String s = o.toString().toLowerCase(Locale.US);
        for (String t : TRIGGERS) if (s.indexOf(t) >= 0) return true;
        return false;
    }

    static int redditAt(Object o) {
        if (o == null) return -1;
        String s = o.toString().toLowerCase(Locale.US);
        for (String r : REDDIT) {
            int i = s.indexOf(r);
            if (i >= 0) return i;
        }
        return -1;
    }

    static boolean reddit(Object o) {
        return redditAt(o) >= 0;
    }

    public static boolean contains(String s, CharSequence n) {
        return s.contains(n) || (trigger(n) && reddit(s));
    }

    public static boolean startsWith(String s, String p) {
        return s.startsWith(p) || (trigger(p) && reddit(s));
    }

    public static boolean endsWith(String s, String suffix) {
        return s.endsWith(suffix) || (trigger(suffix) && reddit(s));
    }

    public static int indexOf(String s, String n) {
        int r = s.indexOf(n);
        return r >= 0 || !trigger(n) ? r : redditAt(s);
    }

    public static boolean equals(String a, Object b) {
        return a.equals(b) || (trigger(a) && reddit(b)) || (trigger(b) && reddit(a));
    }

    public static boolean equalsIgnoreCase(String a, String b) {
        return a.equalsIgnoreCase(b) || (trigger(a) && reddit(b)) || (trigger(b) && reddit(a));
    }
}
