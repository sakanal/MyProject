package com.sakanal.web.dto;

import lombok.AllArgsConstructor;
import lombok.Getter;

import java.util.List;

/**
 * 动图元数据
 * 动图在 pixiv 以 zip 形式发布，zip 内只有帧图片，每帧显示时长只在这份元数据里返回
 *
 * @author sakanal
 */
@Getter
@AllArgsConstructor
public class UgoiraMetaDto {

    /**
     * zip 资源地址，动图没有静态原图
     */
    private final String originalSrc;

    /**
     * 帧列表，顺序即播放顺序
     */
    private final List<UgoiraFrameDto> frameList;
}
