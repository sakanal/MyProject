package com.sakanal.web.service;

/**
 * @author sakanal
 */
public interface PixivService {
    /**
     * 根据作者 Id 进行完全下载
     *
     * @param artistId 作者 Id
     */
    void downloadByArtistId(Long artistId);

    /**
     * 全量更新，根据数据中的数据获取以及下载的作者数据，并以此为基准获取该作者为下载/记录的画作
     */
    void update();

    /**
     * 根据数据库中下载失败的内容重新下载
     */
    void againDownload();

    /**
     * 局部更新，根据最近更新(第一页)内容进行更新
     */
    void updateByNow();

    /**
     * 更改数据库以及本地存储的文件夹中的画师名
     *
     * @param artistId   作者 Id
     * @param artistName 画师名
     * @return 是否成功
     */
    boolean changeArtistName(Long artistId, String artistName);

    /**
     * 保存作者数据到数据中
     *
     * @param artistId 作者 Id
     * @return 是否成功
     */
    boolean saveArtist(Long artistId);

    /**
     * 重置画作状态
     *
     * @param sourceArtworkId 画作 Id
     */
    void resetState(Long sourceArtworkId);
}
