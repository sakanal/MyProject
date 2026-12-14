package com.sakanal.web.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.util.Objects;

/**
 * 画师实体类，对应数据库中的 artist 表
 * 本质是「关注画师列表」，不是系统登录用户；包含 Pixiv 和 Yande 等平台的画师
 *
 * @author sakanal
 * @since 2023-01-13
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@TableName("artist")
public class Artist implements Serializable {

    private static final long serialVersionUID = 1L;

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    /**
     * 平台画师 ID（pixiv uid / yande uploader id），与自增主键 id 区分
     */
    @TableField("source_artist_id")
    private Long sourceArtistId;

    /**
     * 原始画师名，未做文件名清洗
     */
    @TableField("artist_name")
    private String artistName;

    @TableField("sort_no")
    private Integer sortNo;

    /**
     * 来源站点：pixiv / yande
     */
    @TableField("source")
    private String source;

    @TableField("is_deleted")
    @TableLogic
    private int isDeleted;

    /**
     * 构造画师对象
     *
     * @param sourceArtistId 平台画师 ID
     * @param artistName     画师名
     * @param source         来源站点（pixiv / yande）
     */
    public Artist(Long sourceArtistId, String artistName, String source) {
        this.sourceArtistId = sourceArtistId;
        this.artistName = artistName;
        this.source = source;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (o == null || getClass() != o.getClass()) {
            return false;
        }
        Artist artist = (Artist) o;
        return Objects.equals(sourceArtistId, artist.sourceArtistId) && Objects.equals(source, artist.source);
    }

    @Override
    public int hashCode() {
        return Objects.hash(sourceArtistId, source);
    }
}
