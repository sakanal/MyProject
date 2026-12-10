package com.sakanal.web.config;

import com.sakanal.web.util.UgoiraGifConverter;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import javax.annotation.PostConstruct;
import java.util.Map;

/**
 * Pixiv配置类
 * 用于存储Pixiv相关的配置信息，包括请求头、字符集、登录凭证等
 * 配置前缀：system.pixiv
 *
 * @author sakanal
 */
@Slf4j
@Data
@Configuration
@ConfigurationProperties(prefix = "system.pixiv")
public class MyPixivConfig {
    /**
     * HTTP请求头配置，用于模拟浏览器请求
     * 包含Cookie、User-Agent、Referer等必要信息
     */
    private Map<String, String> requestHeader;
    
    /**
     * 字符集名称，用于解析网络请求响应
     * 默认为UTF-8
     */
    private String charsetName;
    
    /**
     * Pixiv登录用户名（预留，当前未使用）
     */
    private String username;
    
    /**
     * Pixiv登录密码（预留，当前未使用）
     */
    private String password;

    /**
     * 动图转 gif 时调色板的采样精度
     * 数值越小颜色越准、编码越慢，有效区间 1~30，默认 5
     */
    private Integer gifQuality = 5;

    /**
     * 把配置中的 gif 采样精度写入转换工具
     * UgoiraGifConverter 是静态工具类无法注入，启动时写入一次，后续读取静态字段
     */
    @PostConstruct
    public void initGifQuality() {
        if (gifQuality != null) {
            UgoiraGifConverter.setColorQuality(gifQuality);
        }
    }

}