package tlscompat;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;

import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.ASN1String;
import org.bouncycastle.asn1.x500.RDN;
import org.bouncycastle.asn1.x500.style.BCStyle;
import org.bouncycastle.asn1.x500.style.IETFUtils;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.Extensions;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.operator.ContentVerifierProvider;
import org.bouncycastle.operator.DefaultDigestAlgorithmIdentifierFinder;
import org.bouncycastle.operator.bc.BcECContentVerifierProviderBuilder;
import org.bouncycastle.operator.bc.BcRSAContentVerifierProviderBuilder;
import org.bouncycastle.tls.AlertDescription;
import org.bouncycastle.tls.TlsFatalAlert;
import org.bouncycastle.tls.crypto.TlsCertificate;
import org.bouncycastle.util.encoders.Base64;

/**
 * 同梱ルート(Mozilla CA)に対する簡易チェーン検証 + ホスト名検証。
 * 署名・有効期限・CAフラグ・SAN/ワイルドカードを確認する。失効確認(OCSP/CRL)と名前制約は行わない。
 */
final class CertCheck {
    private static final DefaultDigestAlgorithmIdentifierFinder DIG = new DefaultDigestAlgorithmIdentifierFinder();
    private static X509CertificateHolder[] roots;

    private CertCheck() {}

    private static synchronized X509CertificateHolder[] roots() {
        if (roots == null) {
            ArrayList<X509CertificateHolder> list = new ArrayList<X509CertificateHolder>();
            for (int i = 0; i < Roots.B64.length; i++) {
                try {
                    list.add(new X509CertificateHolder(Base64.decode(Roots.B64[i])));
                } catch (Exception ignored) {
                }
            }
            roots = list.toArray(new X509CertificateHolder[list.size()]);
        }
        return roots;
    }

    static void verify(TlsCertificate[] chain, String host) throws IOException {
        if (chain == null || chain.length == 0) throw fail(AlertDescription.bad_certificate, "empty chain");
        X509CertificateHolder[] c = new X509CertificateHolder[chain.length];
        for (int i = 0; i < chain.length; i++) c[i] = new X509CertificateHolder(chain[i].getEncoded());

        if (!matchesHost(c[0], host)) {
            throw fail(AlertDescription.certificate_unknown, "hostname mismatch: " + host);
        }

        Date now = new Date();
        X509CertificateHolder cur = c[0];
        for (int depth = 0; depth < 8; depth++) {
            if (!cur.isValidOn(now)) {
                throw fail(AlertDescription.certificate_expired, "not valid now: " + cur.getSubject());
            }
            X509CertificateHolder[] r = roots();
            for (int i = 0; i < r.length; i++) {
                if (r[i].getSubject().equals(cur.getIssuer()) && signedBy(cur, r[i])) return; // 信頼済みルートに到達
            }
            X509CertificateHolder next = null;
            for (int i = 0; i < c.length && next == null; i++) {
                X509CertificateHolder k = c[i];
                if (k != cur && k.getSubject().equals(cur.getIssuer()) && isCa(k) && signedBy(cur, k)) next = k;
            }
            if (next == null) {
                throw fail(AlertDescription.unknown_ca, "untrusted issuer: " + cur.getIssuer());
            }
            cur = next;
        }
        throw fail(AlertDescription.bad_certificate, "chain too long");
    }

    private static TlsFatalAlert fail(short alert, String msg) {
        return new TlsFatalAlert(alert, msg);
    }

    private static boolean signedBy(X509CertificateHolder cert, X509CertificateHolder issuer) {
        try {
            ASN1ObjectIdentifier keyAlg = issuer.getSubjectPublicKeyInfo().getAlgorithm().getAlgorithm();
            ContentVerifierProvider p = X9ObjectIdentifiers.id_ecPublicKey.equals(keyAlg)
                    ? new BcECContentVerifierProviderBuilder(DIG).build(issuer)
                    : new BcRSAContentVerifierProviderBuilder(DIG).build(issuer);
            return cert.isSignatureValid(p);
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isCa(X509CertificateHolder c) {
        Extensions e = c.getExtensions();
        if (e == null) return false;
        BasicConstraints bc = BasicConstraints.fromExtensions(e);
        return bc != null && bc.isCA();
    }

    static boolean matchesHost(X509CertificateHolder c, String host) {
        if (host == null || host.length() == 0) return false;
        String h = trimDot(host.toLowerCase(Locale.US));
        Extensions e = c.getExtensions();
        GeneralNames san = e == null ? null : GeneralNames.fromExtensions(e, Extension.subjectAlternativeName);
        if (san != null) {
            GeneralName[] names = san.getNames();
            for (int i = 0; i < names.length; i++) {
                if (names[i].getTagNo() == GeneralName.dNSName
                        && match(((ASN1String) names[i].getName()).getString(), h)) {
                    return true;
                }
            }
            return false;
        }
        RDN[] cn = c.getSubject().getRDNs(BCStyle.CN);
        return cn.length > 0 && match(IETFUtils.valueToString(cn[cn.length - 1].getFirst().getValue()), h);
    }

    private static boolean match(String pattern, String h) {
        String p = trimDot(pattern.toLowerCase(Locale.US));
        if (p.startsWith("*.")) {
            String suffix = p.substring(1); // ".example.com"
            return h.length() > suffix.length() && h.endsWith(suffix)
                    && h.indexOf('.') == h.length() - suffix.length(); // ワイルドカードは1ラベルだけ
        }
        return p.equals(h);
    }

    private static String trimDot(String s) {
        return s.endsWith(".") ? s.substring(0, s.length() - 1) : s;
    }
}
