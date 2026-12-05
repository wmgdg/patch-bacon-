package tlscompat;

import android.util.Log;

import java.io.FileInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.URL;
import java.net.URLConnection;
import java.security.SecureRandom;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocketFactory;

import org.apache.http.client.HttpClient;
import org.apache.http.conn.scheme.LayeredSocketFactory;
import org.apache.http.conn.scheme.Scheme;
import org.apache.http.conn.scheme.SchemeRegistry;
import org.apache.http.params.HttpConnectionParams;
import org.apache.http.params.HttpParams;
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto;

/**
 * smali から呼ばれる入口。
 * public static メソッドの名前・引数・戻り値は patch_smali.py と対応しているので変えないこと。
 */
public final class TlsCompat {
    static final String TAG = "TlsCompat";

    private static BcTlsCrypto crypto;
    private static ApacheFactory apacheFactory;
    private static JavaxFactory javaxFactory;
    private static HostnameVerifier platformVerifier;
    private static boolean defaultsInstalled;

    private TlsCompat() {}

    // ------------------------------------------------------------------
    // smali フック
    // ------------------------------------------------------------------

    /** new DefaultHttpClient(...) / AndroidHttpClient.newInstance(...) の直後に呼ばれる */
    public static void install(HttpClient client) {
        if (client == null) return;
        try {
            SchemeRegistry reg = client.getConnectionManager().getSchemeRegistry();
            Scheme old = reg.get("https");
            int port = old != null ? old.getDefaultPort() : 443;
            reg.register(new Scheme("https", apache(), port));
        } catch (Throwable t) {
            Log.w(TAG, "install() failed", t);
        }
    }

    /** SchemeRegistry.register(Scheme) の置き換え。https なら自前のファクトリに差し替える */
    public static Scheme register(SchemeRegistry reg, Scheme scheme) {
        if (scheme != null && "https".equalsIgnoreCase(scheme.getName())
                && !(scheme.getSocketFactory() instanceof ApacheFactory)) {
            scheme = new Scheme(scheme.getName(), apache(), scheme.getDefaultPort());
        }
        return reg.register(scheme);
    }

    /** URL.openConnection() の置き換え */
    public static URLConnection openConnection(URL url) throws IOException {
        return fix(url.openConnection());
    }

    /** URL.openConnection(Proxy) の置き換え */
    public static URLConnection openConnection(URL url, Proxy proxy) throws IOException {
        return fix(url.openConnection(proxy));
    }

    /** HttpsURLConnection#setSSLSocketFactory の置き換え(アプリ側の trust-all 等は無視) */
    public static void setSSLSocketFactory(HttpsURLConnection c, SSLSocketFactory ignored) {
        initDefaults();
        c.setSSLSocketFactory(sslFactory());
    }

    /** HttpsURLConnection#setHostnameVerifier の置き換え */
    public static void setHostnameVerifier(HttpsURLConnection c, HostnameVerifier ignored) {
        initDefaults();
        c.setHostnameVerifier(VERIFIER);
    }

    /** HttpsURLConnection.setDefaultSSLSocketFactory の置き換え */
    public static void setDefaultSSLSocketFactory(SSLSocketFactory ignored) {
        initDefaults();
    }

    /** HttpsURLConnection.setDefaultHostnameVerifier の置き換え */
    public static void setDefaultHostnameVerifier(HostnameVerifier ignored) {
        initDefaults();
    }

    public static synchronized void initDefaults() {
        if (defaultsInstalled) return;
        defaultsInstalled = true;
        try {
            platformVerifier = HttpsURLConnection.getDefaultHostnameVerifier();
            HttpsURLConnection.setDefaultSSLSocketFactory(sslFactory());
            HttpsURLConnection.setDefaultHostnameVerifier(VERIFIER);
        } catch (Throwable t) {
            Log.w(TAG, "initDefaults() failed", t);
        }
    }

    private static URLConnection fix(URLConnection c) {
        initDefaults();
        if (c instanceof HttpsURLConnection) {
            HttpsURLConnection h = (HttpsURLConnection) c;
            h.setSSLSocketFactory(sslFactory());
            h.setHostnameVerifier(VERIFIER);
        }
        return c;
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    static synchronized BcTlsCrypto crypto() {
        if (crypto == null) {
            SecureRandom r = new SecureRandom();
            r.nextBytes(new byte[1]); // 先に自己シードさせてから追加エントロピーを混ぜる
            byte[] seed = new byte[32];
            FileInputStream in = null;
            try {
                in = new FileInputStream("/dev/urandom");
                int n = 0;
                while (n < seed.length) {
                    int k = in.read(seed, n, seed.length - n);
                    if (k < 0) break;
                    n += k;
                }
                r.setSeed(seed);
            } catch (IOException e) {
                Log.w(TAG, "/dev/urandom unavailable", e);
            } finally {
                if (in != null) try { in.close(); } catch (IOException ignored) {}
            }
            r.setSeed(System.nanoTime());
            crypto = new BcTlsCrypto(r);
        }
        return crypto;
    }

    static synchronized LayeredSocketFactory apache() {
        if (apacheFactory == null) apacheFactory = new ApacheFactory();
        return apacheFactory;
    }

    static synchronized SSLSocketFactory sslFactory() {
        if (javaxFactory == null) javaxFactory = new JavaxFactory();
        return javaxFactory;
    }

    /** ホスト名はハンドシェイク中に検証済みなので、自前セッションならその結果を返す */
    static final HostnameVerifier VERIFIER = new HostnameVerifier() {
        public boolean verify(String host, SSLSession session) {
            if (session instanceof TlsSocket.Session) {
                return ((TlsSocket.Session) session).verifiedFor(host);
            }
            HostnameVerifier p = platformVerifier;
            return p != null && p.verify(host, session);
        }
    };

    /** Apache HttpClient 用 */
    static final class ApacheFactory implements LayeredSocketFactory {
        public Socket createSocket() {
            return new Socket();
        }

        public Socket connectSocket(Socket sock, String host, int port, InetAddress localAddress,
                                    int localPort, HttpParams params) throws IOException {
            Socket s = sock != null ? sock : new Socket();
            if (localAddress != null || localPort > 0) {
                s.bind(new InetSocketAddress(localAddress, localPort < 0 ? 0 : localPort));
            }
            s.connect(new InetSocketAddress(host, port), HttpConnectionParams.getConnectionTimeout(params));
            s.setSoTimeout(HttpConnectionParams.getSoTimeout(params));
            return TlsSocket.wrap(s, host, true);
        }

        public Socket createSocket(Socket socket, String host, int port, boolean autoClose) throws IOException {
            return TlsSocket.wrap(socket, host, autoClose);
        }

        public boolean isSecure(Socket sock) {
            return sock instanceof TlsSocket;
        }
    }

    /** HttpsURLConnection 用 */
    static final class JavaxFactory extends SSLSocketFactory {
        public String[] getDefaultCipherSuites() { return TlsSocket.SUITES.clone(); }
        public String[] getSupportedCipherSuites() { return TlsSocket.SUITES.clone(); }

        public Socket createSocket() {
            return new TlsSocket(new Socket(), null, true);
        }

        public Socket createSocket(Socket s, String host, int port, boolean autoClose) throws IOException {
            return TlsSocket.wrap(s, host, autoClose);
        }

        public Socket createSocket(String host, int port) throws IOException {
            return TlsSocket.wrap(new Socket(host, port), host, true);
        }

        public Socket createSocket(String host, int port, InetAddress la, int lp) throws IOException {
            return TlsSocket.wrap(new Socket(host, port, la, lp), host, true);
        }

        public Socket createSocket(InetAddress a, int port) throws IOException {
            return TlsSocket.wrap(new Socket(a, port), a.getHostName(), true);
        }

        public Socket createSocket(InetAddress a, int port, InetAddress la, int lp) throws IOException {
            return TlsSocket.wrap(new Socket(a, port, la, lp), a.getHostName(), true);
        }
    }
}
