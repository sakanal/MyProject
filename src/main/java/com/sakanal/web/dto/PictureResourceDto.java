package com.sakanal.web.dto;

import lombok.AllArgsConstructor;
import lombok.Getter;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;

/**
 * 图片资源打开结果
 * 把数据流与响应头的 Content-Type 一起返回，下载时据此确定落盘扩展名，
 * 避免只从 URL 猜测扩展名导致文件内容与后缀不一致
 * 注意：该类持有已建立的网络连接，不可序列化、不可缓存，必须由调用方通过 try-with-resources 关闭
 *
 * @author sakanal
 */
@Getter
@AllArgsConstructor
public class PictureResourceDto implements Closeable {

    /**
     * 已建立的图片数据流，由调用方负责关闭
     */
    private final InputStream inputStream;

    /**
     * 响应头 Content-Type，服务端未返回时为 null
     */
    private final String contentType;

    /**
     * 关闭数据流，用于 try-with-resources 场景
     */
    @Override
    public void close() throws IOException {
        if (inputStream != null) {
            inputStream.close();
        }
    }
}
