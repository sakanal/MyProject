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
 * 图片实体类，对应数据库中的 picture 表
 * 用于存储从 Pixiv 和 Yande 等网站下载的图片信息
 *
 * @author sakanal
 * @since 2023-01-13
 */
@Data
@AllArgsConstructor
@NoArgsConstructor
@TableName("picture")
public class Picture implements Serializable {

    private static final long serialVersionUID = 1L;

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    @TableField("picture_id")
    private Long pictureId;

    @TableField("user_id")
    private Long userId;

    @TableField("user_name")
    private String userName;

    @TableField("src")
    private String src;

    @TableField("title")
    private String title;

    @TableField("page_count")
    private Integer pageCount;

    @TableField("status")
    private Integer status;

    @TableField("type")
    private String type;

    /**
     * 动图帧信息，仅在本次运行内用于把 zip 转成 gif
     * 不属于 picture 表字段，重试下载时该值为空，会重新查询 ugoira_meta 补齐
     */
    @TableField(exist = false)
    private List<UgoiraFrameDto> ugoiraFrameDtoList;


    /**
     * 设置用户名，自动过滤文件名中的非法字符
     * 将以下字符替换为安全字符：
     * - / \ : * ? " < > | 替换为 ·
     * - 空格替换为 _
     *
     * @param userName 原始用户名
     */
    public void setUserName(String userName) {
        if (userName!=null){
            this.userName = userName.replace("/","·")
                    .replace("\\","·")
                    .replace(":","·")
                    .replace("*","·")
                    .replace("?","·")
                    .replace("\"","·")
                    .replace("<","·")
                    .replace(">","·")
                    .replace("|","·")
                    .replace(" ","_");
        }else {
            this.userName=null;
        }
    }

    /**
     * 设置标题，自动过滤文件名中的非法字符
     * 过滤规则与 setUserName 相同
     *
     * @param title 原始标题
     */
    public void setTitle(String title) {
        if (title!=null){
            this.title = title.replace("/","·")
                    .replace("\\","·")
                    .replace(":","·")
                    .replace("*","·")
                    .replace("?","·")
                    .replace("\"","·")
                    .replace("<","·")
                    .replace(">","·")
                    .replace("|","·")
                    .replace(" ","_");
        }else {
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
        Picture picture = (Picture) o;
        return Objects.equals(pictureId, picture.pictureId) && Objects.equals(type, picture.type);
    }

    @Override
    public int hashCode() {
        return Objects.hash(pictureId, type);
    }
}