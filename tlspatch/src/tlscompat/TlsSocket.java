package tlscompat;

import android.util.Log;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.security.Principal;
import java.security.cert.CertificateFactory;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Vector;

import javax.net.ssl.HandshakeCompletedEvent;
import javax.net.ssl.HandshakeCompletedListener;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSessionContext;
import javax.net.ssl.SSLSocket;
import javax.security.auth.x500.X500Principal;

import org.bouncycastle.tls.CertificateRequest;
import org.bouncycastle.tls.DefaultTlsClient;
import org.bouncycastle.tls.NameType;
import org.bouncycastle.tls.ProtocolVersion;
import org.bouncycastle.tls.ServerName;
import org.bouncycastle.tls.TlsAuthentication;
import org.bouncycastle.tls.TlsClientProtocol;
import org.bouncycastle.tls.TlsCredentials;
import org.bouncycastle.tls.TlsFatalAlert;
import org.bouncycastle.tls.TlsServerCertificate;
import org.bouncycastle.tls.crypto.TlsCertificate;
import org.bouncycastle.util.Strings;

/** 既存の平文ソケットの上に BC の TlsClientProtocol を載せた SSLSocket */
final class TlsSocket extends SSLSocket {
    static final String[] PROTOCOLS = { "TLSv1.2", "TLSv1.3" };
    static final String[] SUITES = {
        "TLS_AES_128_GCM_SHA256", "TLS_CHACHA20_POLY1305_SHA256",
        "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256", "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256",
        "TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256", "TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256",
    };

    private final Socket s;
    private String host;
    private final boolean autoClose;
    private TlsClientProtocol proto;
    private Session session;
    private boolean closed;
    private final ArrayList<HandshakeCompletedListener> listeners = new ArrayList<HandshakeCompletedListener>();

    TlsSocket(Socket s, String host, boolean autoClose) {
        this.s = s;
        this.host = host;
        this.autoClose = autoClose;
    }

    static TlsSocket wrap(Socket s, String host, boolean autoClose) throws IOException {
        TlsSocket t = new TlsSocket(s, host, autoClose);
        try {
            t.startHandshake();
        } catch (IOException e) {
            try { s.close(); } catch (IOException ignored) {}
            throw e;
        }
        return t;
    }

    public synchronized void startHandshake() throws IOException {
        if (session != null) return;
        if (proto != null) throw new SSLException("TLS handshake already failed");
        if (host == null) {
            InetAddress a = s.getInetAddress();
            host = a != null ? a.getHostName() : "";
        }
        proto = new TlsClientProtocol(s.getInputStream(), s.getOutputStream());
        Client c = new Client(host);
        try {
            proto.connect(c);
        } catch (TlsFatalAlert e) {
            SSLHandshakeException x = new SSLHandshakeException(host + ": " + e.getMessage());
            x.initCause(e);
            throw x;
        } catch (RuntimeException e) {
            SSLException x = new SSLException(host + ": " + e);
            x.initCause(e);
            throw x;
        }
        session = new Session(host, s.getPort(), c.chain, c.protocol, c.suite, true);
        if (!listeners.isEmpty()) {
            HandshakeCompletedEvent ev = new HandshakeCompletedEvent(this, session);
            for (int i = 0; i < listeners.size(); i++) listeners.get(i).handshakeCompleted(ev);
        }
    }

    // ---- TLS クライアント ----

    static final class Client extends DefaultTlsClient {
        final String host;
        TlsCertificate[] chain = new TlsCertificate[0];
        String protocol = "TLSv1.2";
        String suite = "";

        Client(String host) {
            super(TlsCompat.crypto());
            this.host = host;
        }

        protected Vector getSNIServerNames() {
            if (host == null || host.length() == 0 || isIpLiteral(host)) return null;
            Vector v = new Vector(1);
            v.addElement(new ServerName(NameType.host_name, Strings.toByteArray(host)));
            return v;
        }

        public TlsAuthentication getAuthentication() throws IOException {
            return new TlsAuthentication() {
                public void notifyServerCertificate(TlsServerCertificate sc) throws IOException {
                    TlsCertificate[] list = sc.getCertificate().getCertificateList();
                    CertCheck.verify(list, host);
                    chain = list;
                }

                public TlsCredentials getClientCredentials(CertificateRequest req) {
                    return null;
                }
            };
        }

        public void notifyHandshakeComplete() throws IOException {
            super.notifyHandshakeComplete();
            try {
                ProtocolVersion v = context.getServerVersion();
                protocol = ProtocolVersion.TLSv13.equals(v) ? "TLSv1.3" : "TLSv1.2";
                suite = "0x" + Integer.toHexString(context.getSecurityParametersConnection().getCipherSuite());
            } catch (Throwable t) {
                Log.w(TlsCompat.TAG, "handshake info", t);
            }
        }
    }

    static boolean isIpLiteral(String h) {
        return h.indexOf(':') >= 0 || h.matches("\\d{1,3}(\\.\\d{1,3}){3}");
    }

    // ---- ストリーム ----

    public InputStream getInputStream() throws IOException {
        startHandshake();
        return proto.getInputStream();
    }

    public OutputStream getOutputStream() throws IOException {
        startHandshake();
        return proto.getOutputStream();
    }

    public synchronized void close() throws IOException {
        if (closed) return;
        closed = true;
        try {
            if (proto != null) proto.close();
        } catch (IOException ignored) {
        } finally {
            if (autoClose) s.close();
        }
    }

    // ---- 下位ソケットへの委譲 ----

    public void connect(SocketAddress a) throws IOException { connect(a, 0); }

    public void connect(SocketAddress a, int timeout) throws IOException {
        s.connect(a, timeout);
        if (host == null && a instanceof InetSocketAddress) host = ((InetSocketAddress) a).getHostName();
    }

    public void bind(SocketAddress a) throws IOException { s.bind(a); }
    public boolean isClosed() { return closed || s.isClosed(); }
    public boolean isConnected() { return s.isConnected(); }
    public boolean isBound() { return s.isBound(); }
    public boolean isInputShutdown() { return s.isInputShutdown(); }
    public boolean isOutputShutdown() { return s.isOutputShutdown(); }
    public void shutdownInput() throws IOException { throw new UnsupportedOperationException(); }
    public void shutdownOutput() throws IOException { throw new UnsupportedOperationException(); }
    public InetAddress getInetAddress() { return s.getInetAddress(); }
    public InetAddress getLocalAddress() { return s.getLocalAddress(); }
    public int getPort() { return s.getPort(); }
    public int getLocalPort() { return s.getLocalPort(); }
    public SocketAddress getRemoteSocketAddress() { return s.getRemoteSocketAddress(); }
    public SocketAddress getLocalSocketAddress() { return s.getLocalSocketAddress(); }
    public void setSoTimeout(int t) throws SocketException { s.setSoTimeout(t); }
    public int getSoTimeout() throws SocketException { return s.getSoTimeout(); }
    public void setTcpNoDelay(boolean on) throws SocketException { s.setTcpNoDelay(on); }
    public boolean getTcpNoDelay() throws SocketException { return s.getTcpNoDelay(); }
    public void setKeepAlive(boolean on) throws SocketException { s.setKeepAlive(on); }
    public boolean getKeepAlive() throws SocketException { return s.getKeepAlive(); }
    public void setSoLinger(boolean on, int linger) throws SocketException { s.setSoLinger(on, linger); }
    public int getSoLinger() throws SocketException { return s.getSoLinger(); }
    public void setReceiveBufferSize(int n) throws SocketException { s.setReceiveBufferSize(n); }
    public int getReceiveBufferSize() throws SocketException { return s.getReceiveBufferSize(); }
    public void setSendBufferSize(int n) throws SocketException { s.setSendBufferSize(n); }
    public int getSendBufferSize() throws SocketException { return s.getSendBufferSize(); }
    public String toString() { return "TlsSocket[" + host + ", " + s + "]"; }

    // ---- SSLSocket の抽象メソッド ----

    public String[] getSupportedCipherSuites() { return SUITES.clone(); }
    public String[] getEnabledCipherSuites() { return SUITES.clone(); }
    public void setEnabledCipherSuites(String[] suites) { /* BC側の既定を使う */ }
    public String[] getSupportedProtocols() { return PROTOCOLS.clone(); }
    public String[] getEnabledProtocols() { return PROTOCOLS.clone(); }
    public void setEnabledProtocols(String[] protocols) { /* 常に TLS1.2/1.3 */ }

    public SSLSession getSession() {
        try {
            startHandshake();
        } catch (IOException e) {
            Log.w(TlsCompat.TAG, "getSession: handshake failed", e);
            return new Session(host, s.getPort(), new TlsCertificate[0], "NONE", "SSL_NULL_WITH_NULL_NULL", false);
        }
        return session;
    }

    public void addHandshakeCompletedListener(HandshakeCompletedListener l) {
        if (l == null) throw new IllegalArgumentException("listener is null");
        listeners.add(l);
    }

    public void removeHandshakeCompletedListener(HandshakeCompletedListener l) {
        if (!listeners.remove(l)) throw new IllegalArgumentException("listener not registered");
    }

    public void setUseClientMode(boolean mode) {
        if (!mode) throw new IllegalArgumentException("client mode only");
    }

    public boolean getUseClientMode() { return true; }
    public void setNeedClientAuth(boolean need) {}
    public boolean getNeedClientAuth() { return false; }
    public void setWantClientAuth(boolean want) {}
    public boolean getWantClientAuth() { return false; }
    public void setEnableSessionCreation(boolean flag) {}
    public boolean getEnableSessionCreation() { return true; }

    // ---- 最小限の SSLSession ----

    static final class Session implements SSLSession {
        private final String host;
        private final int port;
        private final TlsCertificate[] chain;
        private final String protocol;
        private final String suite;
        private final boolean valid;
        private final long created = System.currentTimeMillis();
        private final HashMap<String, Object> values = new HashMap<String, Object>();

        Session(String host, int port, TlsCertificate[] chain, String protocol, String suite, boolean valid) {
            this.host = host;
            this.port = port;
            this.chain = chain;
            this.protocol = protocol;
            this.suite = suite;
            this.valid = valid;
        }

        boolean verifiedFor(String h) {
            return valid && h != null && host != null && h.equalsIgnoreCase(host);
        }

        public byte[] getId() { return new byte[0]; }
        public SSLSessionContext getSessionContext() { return null; }
        public long getCreationTime() { return created; }
        public long getLastAccessedTime() { return created; }
        public void invalidate() {}
        public boolean isValid() { return valid; }
        public void putValue(String n, Object v) { values.put(n, v); }
        public Object getValue(String n) { return values.get(n); }
        public void removeValue(String n) { values.remove(n); }
        public String[] getValueNames() { return values.keySet().toArray(new String[0]); }

        public java.security.cert.Certificate[] getPeerCertificates() throws SSLPeerUnverifiedException {
            if (!valid || chain.length == 0) throw new SSLPeerUnverifiedException("no peer certificates");
            try {
                CertificateFactory cf = CertificateFactory.getInstance("X.509");
                java.security.cert.Certificate[] out = new java.security.cert.Certificate[chain.length];
                for (int i = 0; i < chain.length; i++) {
                    out[i] = cf.generateCertificate(new ByteArrayInputStream(chain[i].getEncoded()));
                }
                return out;
            } catch (Exception e) {
                throw new SSLPeerUnverifiedException("peer certificates unavailable: " + e);
            }
        }

        public java.security.cert.Certificate[] getLocalCertificates() { return null; }

        public javax.security.cert.X509Certificate[] getPeerCertificateChain() throws SSLPeerUnverifiedException {
            throw new SSLPeerUnverifiedException("not supported");
        }

        public Principal getPeerPrincipal() throws SSLPeerUnverifiedException {
            if (!valid || chain.length == 0) throw new SSLPeerUnverifiedException("no peer");
            try {
                org.bouncycastle.asn1.x509.Certificate c =
                        org.bouncycastle.asn1.x509.Certificate.getInstance(chain[0].getEncoded());
                return new X500Principal(c.getSubject().getEncoded());
            } catch (Exception e) {
                throw new SSLPeerUnverifiedException(e.toString());
            }
        }

        public Principal getLocalPrincipal() { return null; }
        public String getCipherSuite() { return suite; }
        public String getProtocol() { return protocol; }
        public String getPeerHost() { return host; }
        public int getPeerPort() { return port; }
        public int getPacketBufferSize() { return 16709; }
        public int getApplicationBufferSize() { return 16384; }
    }
}
