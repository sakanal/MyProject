package com.sakanal.web.util;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * SSL工具类
 * 用于忽略SSL证书验证，解决访问HTTPS网站时的证书问题
 * 注意：使用此工具会降低安全性，仅建议在开发测试环境使用
 *
 * @author sakanal
 */
public class MySslUtils {

    /**
     * 忽略证书的全局配置只需初始化一次，重复调用直接复用已有上下文与验证器
     */
    private static final AtomicBoolean INITIALIZED = new AtomicBoolean(false);

    /**
     * 信任所有证书的 TrustManager，无可变状态，全局共享
     */
    private static final X509TrustManager TRUST_ALL_MANAGER = new MyTrustManager();

    /**
     * 跳过主机名校验的验证器，全局共享
     */
    private static final HostnameVerifier TRUST_ALL_HOSTNAME_VERIFIER =
            (urlHostName, session) -> true;

    /**
     * 忽略HTTPS请求的SSL证书验证
     * 配置信任所有证书并跳过主机名验证，幂等：仅首次调用真正创建 SSLContext 并写入全局默认配置
     * 必须在openConnection之前调用
     *
     * @throws Exception 配置过程中可能抛出的异常
     */
    public static void ignoreSsl() throws Exception {
        if (INITIALIZED.get()) {
            return;
        }
        synchronized (MySslUtils.class) {
            if (INITIALIZED.get()) {
                return;
            }
            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(null, new TrustManager[]{TRUST_ALL_MANAGER}, null);
            HttpsURLConnection.setDefaultSSLSocketFactory(sc.getSocketFactory());
            HttpsURLConnection.setDefaultHostnameVerifier(TRUST_ALL_HOSTNAME_VERIFIER);
            INITIALIZED.set(true);
        }
    }

    /**
     * 是否已完成 SSL 忽略配置
     */
    public static boolean isInitialized() {
        return INITIALIZED.get();
    }

    /**
     * 自定义信任管理器，信任所有证书
     * 用于绕过SSL证书验证
     */
    static class MyTrustManager implements X509TrustManager {
        /**
         * 获取受信任的CA证书数组
         * JSSE 约定不允许返回 null，返回空数组表示不内置任何 CA
         */
        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }

        /**
         * 检查服务器证书信任
         * 空实现，表示信任所有服务器证书
         */
        @Override
        public void checkServerTrusted(X509Certificate[] certs, String authType) {
        }

        /**
         * 检查客户端证书信任
         * 空实现，表示信任所有客户端证书
         */
        @Override
        public void checkClientTrusted(X509Certificate[] certs, String authType) {
        }
    }
}
