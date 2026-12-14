-- 作品表：一行 = 一个作品（含多页插画/漫画、ugoira 动图），不是单张图片
-- 旧名 picture，见 db/migration/20261214_artwork_artist/
DROP TABLE IF EXISTS `artwork`;
CREATE TABLE `artwork`
(
    `id`                bigint NOT NULL AUTO_INCREMENT,
    `source_artwork_id` bigint       DEFAULT NULL COMMENT '第三方平台作品ID（pixiv illustId / yande post id）',
    `artist_source_id`  bigint       DEFAULT NULL COMMENT '画师引用，语义随 source 复用：pixiv=artist.source_artist_id，yande=artist.id（yande 无平台画师ID）',
    `artist_name`       varchar(255) DEFAULT NULL COMMENT '画师名，已做文件名非法字符清洗',
    `title`             varchar(255) DEFAULT NULL,
    `page_no`           int          NOT NULL DEFAULT 1 COMMENT '页码，从1开始；多页作品展开成多行，同 (source, source_artwork_id) 下为 1..N',
    `source_url`        varchar(500) DEFAULT NULL COMMENT '原图/资源直链',
    `status`            int          DEFAULT '0' COMMENT '0- 默认状态1-下载成功 2-下载失败 3-重复图片',
    `source`            varchar(255) DEFAULT NULL COMMENT '来源站点：pixiv / yande',
    PRIMARY KEY (`id`),
    INDEX `idx_artwork_artist` (`artist_source_id`, `source`),
    UNIQUE INDEX `uk_artwork_source_artwork_page` (`source`, `source_artwork_id`, `page_no`),
    INDEX `idx_artwork_status` (`status`)
) ENGINE = InnoDB;

-- 画师表：本质是「关注画师列表」，不是系统登录用户
-- 旧名 user，见 db/migration/20261214_artwork_artist/
DROP TABLE IF EXISTS `artist`;
CREATE TABLE `artist`
(
    `id`               bigint NOT NULL AUTO_INCREMENT,
    `source_artist_id` bigint       DEFAULT NULL COMMENT '平台画师ID（pixiv uid / yande uploader id）',
    `artist_name`      varchar(255) DEFAULT NULL COMMENT '原始画师名，未清洗',
    `sort_no`          int          DEFAULT NULL,
    `source`           varchar(255) DEFAULT NULL COMMENT '来源站点：pixiv / yande',
    `is_deleted`       tinyint(1) NOT NULL DEFAULT '0',
    PRIMARY KEY (`id`),
    UNIQUE INDEX `uk_artist_source_artist` (`source_artist_id`, `source`),
    INDEX `idx_artist_name` (`artist_name`)
) ENGINE = InnoDB;


CREATE TABLE `my_lock`
(
    `lock_name`      varchar(255) NOT NULL,
    `available_time` bigint       NOT NULL COMMENT '可用时间，超过该时间则无效',
    PRIMARY KEY (`lock_name`)
) ENGINE = InnoDB;