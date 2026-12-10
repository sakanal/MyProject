package com.sakanal.web.dto;

import lombok.AllArgsConstructor;
import lombok.Getter;

/**
 * 动图单帧信息
 * 帧图片本身在 zip 内，这里只记录文件名与显示时长，两者都来自 ugoira_meta 接口
 *
 * @author sakanal
 */
@Getter
@AllArgsConstructor
public class UgoiraFrameDto {

    /**
     * zip 内的帧图片文件名
     */
    private final String file;

    /**
     * 该帧显示时长，单位毫秒
     */
    private final int delay;
}
