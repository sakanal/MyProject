package com.sakanal.web.config;

import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;

import javax.annotation.PostConstruct;

/**
 * Web系统配置类
 * 用于配置网络代理、TLS协议等系统级网络参数
 * 配置前缀：system
 *
 * @author sakanal
 */
@Slf4j
@Data
@Configuration
@ConfigurationProperties(prefix = "system")
public class MyWebConfig {
    /**
     * 是否开启网络代理
     * true-使用代理服务器访问网络
     * false-直接访问网络
     */
    private boolean openProxy = false;

    /**
     * 代理服务器主机地址
     */
    private String proxyHost;

    /**
     * 代理服务器端口号
     */
    private String proxyPort;

    /**
     * 配置网络代理和TLS协议
     * 在属性绑定完成后执行；不能声明成 @Bean void 方法，Spring 不会可靠地将其作为初始化逻辑调用
     */
    @PostConstruct
    public void proxyConfiguration() {
        if (openProxy) {
            if (!StringUtils.hasText(proxyHost) || !StringUtils.hasText(proxyPort) || !isValidPort(proxyPort.trim())) {
                log.error("开启代理但 proxyHost/proxyPort 配置无效，代理未生效：host={}, port={}", proxyHost, proxyPort);
                return;
            }
            log.info("开启代理：{}:{}", proxyHost, proxyPort.trim());
            System.setProperty("http.proxyHost", proxyHost.trim());
            System.setProperty("http.proxyPort", proxyPort.trim());
            System.setProperty("https.proxyHost", proxyHost.trim());
            System.setProperty("https.proxyPort", proxyPort.trim());
        }
        System.setProperty("https.protocols", "TLSv1,TLSv1.1,TLSv1.2");
    }

    private boolean isValidPort(String port) {
        try {
            int value = Integer.parseInt(port);
            return value > 0 && value <= 65535;
        } catch (NumberFormatException e) {
            return false;
        }
    }
}
