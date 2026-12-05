package tlscompat;

import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashMap;

import org.json.JSONObject;

/**
 * 詳細画面の is_self 判定を「is_self || selftext が空でない」に変える。
 * patch_smali.py が StoryDetail 系クラスの is_self 読み出しをここへ向け替える。
 */
public final class StoryFix {
    private static final String TAG = "StoryFix";
    private static final String[] NAMES = {
        "selftext", "selfText", "self_text", "mSelftext", "mSelfText",
        "selftext_html", "selfTextHtml", "mSelftextHtml", "mSelfTextHtml",
    };
    private static final HashMap<Class<?>, Field> FIELD_CACHE = new HashMap<Class<?>, Field>();

    private StoryFix() {}

    /** 元の is_self の値と、その値を持っていたオブジェクト */
    public static boolean showBody(boolean isSelf, Object owner) {
        if (isSelf) return true;
        try {
            String t = findSelftext(owner, 0);
            boolean show = t != null && t.trim().length() > 0;
            if (show) Log.d(TAG, "link post with selftext -> show body");
            return show;
        } catch (Throwable e) {
            Log.w(TAG, "showBody", e);
            return false;
        }
    }

    /** JSONObject.optBoolean(key) の置き換え */
    public static boolean optBoolean(JSONObject o, String key) {
        boolean v = o.optBoolean(key);
        return isSelfKey(key) ? showBody(v, o) : v;
    }

    /** JSONObject.optBoolean(key, def) の置き換え */
    public static boolean optBoolean(JSONObject o, String key, boolean def) {
        boolean v = o.optBoolean(key, def);
        return isSelfKey(key) ? showBody(v, o) : v;
    }

    /** JSONObject.getBoolean(key) の置き換え */
    public static boolean getBoolean(JSONObject o, String key) throws org.json.JSONException {
        boolean v = o.getBoolean(key);
        return isSelfKey(key) ? showBody(v, o) : v;
    }

    private static boolean isSelfKey(String k) {
        return "is_self".equals(k) || "isSelf".equals(k);
    }

    private static String findSelftext(Object o, int depth) throws Exception {
        if (o == null) return null;
        if (o instanceof JSONObject) {
            JSONObject j = (JSONObject) o;
            String s = j.optString("selftext", "");
            if (s.length() == 0) s = j.optString("selftext_html", "");
            if (s.length() == 0 && j.optJSONObject("data") != null) {
                return findSelftext(j.optJSONObject("data"), depth + 1);
            }
            return s;
        }

        Class<?> c = o.getClass();
        Field f = selftextField(c);
        if (f != null) {
            Object v = f.get(o);
            if (v != null) return v.toString();
        }
        String g = selftextGetter(o);
        if (g != null) return g;

        // StoryDetail 自身のフィールドだった場合: 中に持っている記事オブジェクトを1段だけ探す
        if (depth == 0) {
            for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
                String pkg = k.getName();
                if (pkg.startsWith("android.") || pkg.startsWith("java.")) break;
                for (Field x : k.getDeclaredFields()) {
                    if (Modifier.isStatic(x.getModifiers()) || x.getType().isPrimitive()) continue;
                    String tn = x.getType().getName();
                    if (tn.startsWith("java.") || tn.startsWith("android.")) {
                        if (!tn.equals("org.json.JSONObject")) continue;
                    }
                    x.setAccessible(true);
                    String s = findSelftext(x.get(o), depth + 1);
                    if (s != null && s.length() > 0) return s;
                }
            }
        }
        return null;
    }

    private static Field selftextField(Class<?> c) {
        synchronized (FIELD_CACHE) {
            if (FIELD_CACHE.containsKey(c)) return FIELD_CACHE.get(c);
        }
        Field found = null;
        outer:
        for (String n : NAMES) {
            for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
                try {
                    Field f = k.getDeclaredField(n);
                    if (!Modifier.isStatic(f.getModifiers())) {
                        f.setAccessible(true);
                        found = f;
                        break outer;
                    }
                } catch (NoSuchFieldException ignored) {
                }
            }
        }
        synchronized (FIELD_CACHE) {
            FIELD_CACHE.put(c, found);
        }
        return found;
    }

    private static String selftextGetter(Object o) {
        String[] getters = { "getSelftext", "getSelfText", "selftext", "getSelftextHtml", "getSelfTextHtml" };
        for (String n : getters) {
            try {
                Method m = o.getClass().getMethod(n);
                Object v = m.invoke(o);
                if (v != null) return v.toString();
            } catch (Exception ignored) {
            }
        }
        return null;
    }
}
