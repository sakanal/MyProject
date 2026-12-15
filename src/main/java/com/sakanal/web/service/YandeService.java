package com.sakanal.web.service;

/**
 * @author sakanal
 */
public interface YandeService {
    /**
     * 下载图片
     * @param tags 搜索标签
     * @return 本次执行的简要结果说明
     */
    String download(String tags);

    /**
     * 重新下载图片
     * @return 本次执行的简要结果说明
     */
    String againDownload();

    /**
     * 更新图片
     * @return 本次执行的简要结果说明（包含失败标签汇总）
     */
    String update();
}
