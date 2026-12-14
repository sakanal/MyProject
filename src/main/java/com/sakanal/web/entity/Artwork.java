package com.sakanal.web.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.sakanal.web.dto.UgoiraFrameDto;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.util.List;
import java.util.Objects;

/**
 * 作品实体类，对应数据库中的 artwork 表
 * 一行代表一个作品（可能包含多页图片或 ugoira 动图），不是单张图片
 *
 * @author sakanal
 * @since 2023-01-13
 */
@Data
@AllArgsConstructor
@NoArgsConstructor
@TableName("artwork")
public class Artwork implements Serializable {

    private static final long serialVersionUID = 1L;

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    /**
     * 第三方平台的作品 ID（pixiv illustId / yande post id），与自增主键 id 区分
     */
    @TableField("source_artwork_id")
    private Long sourceArtworkId;

    /**
     * 平台画师 ID，指向 artist.source_artist_id
     */
    @TableField("artist_source_id")
    private Long artistSourceId;

    /**
     * 画师名，已做文件名非法字符清洗
     */
    @TableField("artist_name")
    private String artistName;

    @TableField("title")
    private String title;

    /**
     * 页码，从 1 开始。
     * 多页作品会被展开成多行：同一 (source, sourceArtworkId) 下 pageNo 分别为 1..N。
     * 唯一键为 (source, sourceArtworkId, pageNo)。
     */
    @TableField("page_no")
    private Integer pageNo;

    /**
     * 接口声明的总页数，仅下载流程内部使用，不落库。
     * 用于决定是否需要展开为多行，展开后每行的 pageNo 才是页码。
     */
    @TableField(exist = false)
    private Integer totalPageCount;

    /**
     * 原图/资源直链
     */
    @TableField("source_url")
    private String sourceUrl;

    @TableField("status")
    private Integer status;

    /**
     * 来源站点：pixiv / yande
     */
    @TableField("source")
    private String source;

    /**
     * 动图帧信息，仅在本次运行内用于把 zip 转成 gif
     * 不属于 artwork 表字段，重试下载时该值为空，会重新查询 ugoira_meta 补齐
     */
    @TableField(exist = false)
    private List<UgoiraFrameDto> ugoiraFrameDtoList;


    /**
     * 设置画师名，自动过滤文件名中的非法字符
     * 将以下字符替换为安全字符：
     * - / \ : * ? " < > | 替换为 ·
     * - 空格替换为 _
     *
     * @param artistName 原始画师名
     */
    public void setArtistName(String artistName) {
        if (artistName != null) {
            this.artistName = artistName.replace("/", "·")
                    .replace("\\", "·")
                    .replace(":", "·")
                    .replace("*", "·")
                    .replace("?", "·")
                    .replace("\"", "·")
                    .replace("<", "·")
                    .replace(">", "·")
                    .replace("|", "·")
                    .replace(" ", "_");
        } else {
            this.artistName = null;
        }
    }

    /**
     * 设置标题，自动过滤文件名中的非法字符
     * 过滤规则与 setArtistName 相同
     *
     * @param title 原始标题
     */
    public void setTitle(String title) {
        if (title != null) {
            this.title = title.replace("/", "·")
                    .replace("\\", "·")
                    .replace(":", "·")
                    .replace("*", "·")
                    .replace("?", "·")
                    .replace("\"", "·")
                    .replace("<", "·")
                    .replace(">", "·")
                    .replace("|", "·")
                    .replace(" ", "_");
        } else {
            this.title = null;
        }
    }


    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (o == null || getClass() != o.getClass()) {
            return false;
        }
        Artwork artwork = (Artwork) o;
        return Objects.equals(sourceArtworkId, artwork.sourceArtworkId) && Objects.equals(source, artwork.source);
    }

    @Override
    public int hashCode() {
        return Objects.hash(sourceArtworkId, source);
    }
}
