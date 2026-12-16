package com.sakanal.web.util;

import com.sakanal.web.constant.SourceConstant;
import com.sakanal.web.dto.ArtworkResourceDto;
import com.sakanal.web.dto.UgoiraFrameDto;
import com.sakanal.web.entity.Artwork;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StringUtils;

import java.io.*;
import java.net.URL;
import java.net.URLConnection;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 图片下载工具类
 * 提供从不同图片源（Pixiv、Yande）下载图片的通用方法
 * 支持下载进度统计、文件复制等功能
 *
 * @author sakanal
 */
@Slf4j
public class ArtworkUtils {

    /**
     * 响应头 Content-Type 与文件扩展名的对应关系
     * 仅覆盖本项目可能拿到的图片与动图 zip 资源类型
     */
    private static final Map<String, String> CONTENT_TYPE_SUFFIX_MAP = new HashMap<>();

    /**
     * 动图资源（zip）与转换产物的扩展名
     */
    private static final String ZIP_SUFFIX = "zip";
    private static final String GIF_SUFFIX = "gif";

    /**
     * 动图 zip 在画师目录下的存放子目录
     */
    private static final String ZIP_SUB_DIR = "zip";

    /**
     * 下载中间文件扩展名，成功后原子替换目标文件
     */
    private static final String TEMP_SUFFIX = ".tmp";

    /**
     * 按作品分段的锁数量，避免同一作品并发下载/转换时互相覆盖或占用冲突
     */
    private static final int ARTWORK_LOCK_STRIPES = 64;

    /**
     * 按作品分段锁，仅用于动图 zip 替换与 gif 生成的串行化
     */
    private static final ReentrantLock[] ARTWORK_LOCKS = new ReentrantLock[ARTWORK_LOCK_STRIPES];

    /**
     * 下载连接与读取超时（毫秒），与 Pixiv 下载保持一致
     */
    private static final int DOWNLOAD_TIMEOUT_MILLIS = 20_000;

    static {
        CONTENT_TYPE_SUFFIX_MAP.put("image/jpeg", "jpg");
        CONTENT_TYPE_SUFFIX_MAP.put("image/jpg", "jpg");
        CONTENT_TYPE_SUFFIX_MAP.put("image/png", "png");
        CONTENT_TYPE_SUFFIX_MAP.put("image/apng", "apng");
        CONTENT_TYPE_SUFFIX_MAP.put("image/gif", "gif");
        CONTENT_TYPE_SUFFIX_MAP.put("image/webp", "webp");
        CONTENT_TYPE_SUFFIX_MAP.put("application/zip", "zip");
        for (int i = 0; i < ARTWORK_LOCK_STRIPES; i++) {
            ARTWORK_LOCKS[i] = new ReentrantLock();
        }
    }

    /**
     * 下载图片的入口方法，根据图片来源类型选择对应的下载策略
     *
     * @param downloadDir     下载目录路径
     * @param artwork         图片实体对象，包含下载所需的所有信息
     * @param artworkResource 图片资源（Pixiv使用），包含数据流与响应头类型
     * @param source          来源站点（Pixiv/Yande）
     * @param userFlag        是否使用用户模式下载（true-隔离用户下载，false-普通下载）
     * @return 下载是否成功
     */
    public static boolean downloadArtwork(String downloadDir, Artwork artwork, ArtworkResourceDto artworkResource, String source, boolean userFlag) {
        switch (source) {
            case SourceConstant.YANDE_SOURCE: {
                return yande(downloadDir, artwork);
            }
            case SourceConstant.PIXIV_SOURCE: {
                return pixiv(downloadDir, artwork, artworkResource, userFlag);
            }
            default: {
                log.error("未知来源站点: {}", source);
                return false;
            }
        }
    }

    /**
     * 下载图片的简化版本，默认不使用用户模式
     *
     * @param downloadDir     下载目录路径
     * @param artwork         图片实体对象
     * @param artworkResource 图片资源
     * @param source          来源站点
     * @return 下载是否成功
     */
    public static boolean downloadArtwork(String downloadDir, Artwork artwork, ArtworkResourceDto artworkResource, String source) {
        return downloadArtwork(downloadDir, artwork, artworkResource, source, false);
    }

    private static boolean yande(String downloadDir, Artwork artwork) {
        if (artwork == null || !StringUtils.hasText(artwork.getSourceUrl())) {
            log.error("图片信息或图片URL为空，无法下载");
            return false;
        }
        // 补充下载等场景不会预先走 getPages 建目录，这里必须兜底创建
        if (createDir(downloadDir) == null) {
            return false;
        }
        String suffix = getSuffix(artwork.getSourceUrl());
        String fileName = new File(downloadDir, artwork.getSourceArtworkId() + "." + suffix).getPath();

        try {
            URLConnection connection = new URL(artwork.getSourceUrl()).openConnection();
            connection.setConnectTimeout(DOWNLOAD_TIMEOUT_MILLIS);
            connection.setReadTimeout(DOWNLOAD_TIMEOUT_MILLIS);
            try (InputStream inputStream = connection.getInputStream();
                 FileOutputStream outputStream = new FileOutputStream(fileName)) {
                return download(inputStream, outputStream);
            }
        } catch (IOException e) {
            log.error("获取图片网络地址数据失败，请检查网络情况,errorMessage=[{}]", e.getMessage(), e);
            return false;
        }
    }

    private static File createDir(String downloadDir) {
        if (downloadDir == null || downloadDir.trim().isEmpty()) {
            log.error("创建文件夹失败：路径为空");
            return null;
        }
        File file = new File(downloadDir);
        if (file.isDirectory()) {
            return file;
        }
        // 并发下载时目录可能已被其他线程建好，mkdirs 会返回 false，必须复查后再判定失败
        if (!file.mkdirs() && !file.isDirectory()) {
            log.error("创建文件夹失败，请检查路径是否正确：{}", downloadDir);
            return null;
        }
        return file;
    }

    private static boolean pixiv(String downloadDir, Artwork artwork, ArtworkResourceDto artworkResource, boolean userFlag) {
        if (artwork == null) {
            log.error("图片信息为空");
            return false;
        }
        if (artworkResource == null || artworkResource.getInputStream() == null) {
            log.error("图片数据流为空，sourceArtworkId: {}", artwork.getSourceArtworkId());
            return false;
        }
        File file = createDir(downloadDir);
        if (file == null) {
            return false;
        }
        if (!StringUtils.hasText(artwork.getSourceUrl())) {
            log.error("图片URL为空，sourceArtworkId: {}", artwork.getSourceArtworkId());
            return false;
        }
        String sourceUrl = artwork.getSourceUrl();
        // 以响应头类型为准确定扩展名，避免 URL 后缀与实际内容不一致
        String suffix = getSuffix(sourceUrl, artworkResource.getContentType());
        boolean isUgoira = ZIP_SUFFIX.equals(suffix);
        // 对历史记录中残留的未清洗标题做一次运行时清洗，保证老的失败记录重试时也能正常落盘
        String title = FileNameUtils.sanitize(artwork.getTitle());
        String baseFileName = artwork.getSourceArtworkId() + "_p" + artwork.getPageNo() + "_" + title;
        File downloadDirFile = new File(downloadDir);
        File artworkFile = resolveArtworkFile(downloadDirFile, baseFileName, suffix, isUgoira);
        if (artworkFile == null) {
            return false;
        }
        // downloadDir 形如 <baseDownloadDir>/pixiv/<画师名-画师ID>/，向上取一层即 pixiv 根目录
        // 校验目录名，避免层级不符合预期时把副本写到错误位置
        File artistDir = downloadDirFile.getParentFile();
        File pixivRoot = artistDir != null && SourceConstant.PIXIV_SOURCE.equals(artistDir.getName()) ? artistDir : null;
        String targetDir;
        if (pixivRoot != null) {
            targetDir = new File(pixivRoot, userFlag ? "user" : "temp").getPath() + File.separator;
        } else {
            // 不能用 downloadDir 兜底：源文件就在该目录下，复制到同目录会覆盖并清空已下载的图片
            log.warn("下载目录层级不符合 pixiv/<画师目录> 预期，跳过temp/user目录复制: {}", downloadDir);
            targetDir = null;
        }
        if (isUgoira) {
            // zip 只保存在画师目录的 zip 子目录，不再复制到 temp/user
            // 同一作品的 zip 替换与 gif 生成必须串行，避免 Windows 上 ZipFile 占用导致替换失败或互相覆盖
            ReentrantLock artworkLock = getArtworkLock(artwork);
            artworkLock.lock();
            try {
                if (!downloadAtomically(artworkResource.getInputStream(), artworkFile)) {
                    return false;
                }
                generateUgoiraGif(artwork, artworkFile, downloadDir, baseFileName, targetDir);
                return true;
            } finally {
                artworkLock.unlock();
            }
        }

        String targetFileName = targetDir == null ? null : new File(targetDir, baseFileName + "." + suffix).getPath();
        boolean isDownloaded;
        try (FileOutputStream outputStream = new FileOutputStream(artworkFile)) {
            isDownloaded = download(artworkResource.getInputStream(), outputStream, artworkFile.getPath(), targetDir, targetFileName);
        } catch (IOException e) {
            log.error("无法建立图片路径，请检查图片标题是否存在无效数据,errorMessage=[{}]", e.getMessage(), e);
            return false;
        }
        return isDownloaded;
    }

    /**
     * 获取作品对应的分段锁，按作品 ID 与页码哈希取模，保证同一作品落到同一把锁
     *
     * @param artwork 作品信息
     * @return 分段锁
     */
    private static ReentrantLock getArtworkLock(Artwork artwork) {
        int stripe = Math.floorMod(Objects.hash(artwork.getSourceArtworkId(), artwork.getPageNo()), ARTWORK_LOCK_STRIPES);
        return ARTWORK_LOCKS[stripe];
    }

    /**
     * 解析作品落盘路径：动图 zip 放入画师目录下的 zip 子目录并确保目录存在，其余文件保持在画师目录
     *
     * @param artistDir    画师目录
     * @param baseFileName 不含扩展名的文件名
     * @param suffix       文件后缀
     * @param isUgoira     是否为动图 zip
     * @return 目标文件，目录创建失败时返回 null
     */
    private static File resolveArtworkFile(File artistDir, String baseFileName, String suffix, boolean isUgoira) {
        if (!isUgoira) {
            return new File(artistDir, baseFileName + "." + suffix);
        }
        File zipDir = createDir(new File(artistDir, ZIP_SUB_DIR).getPath());
        if (zipDir == null) {
            log.error("创建动图zip目录失败，无法保存zip: {}", new File(artistDir, ZIP_SUB_DIR).getPath());
            return null;
        }
        return new File(zipDir, baseFileName + "." + suffix);
    }

    /**
     * 下载到临时文件，成功后再原子替换目标文件，避免下载中断残留半成品或破坏已有文件
     *
     * @param inputStream 资源输入流
     * @param targetFile  目标文件
     * @return 是否下载并替换成功
     */
    private static boolean downloadAtomically(InputStream inputStream, File targetFile) {
        if (inputStream == null || targetFile == null) {
            log.error("原子下载参数为空");
            return false;
        }
        // 临时文件名带唯一后缀，避免同一作品并发下载时互相截断、误删对方的临时文件
        File tempFile = new File(targetFile.getPath() + "." + UUID.randomUUID() + TEMP_SUFFIX);
        boolean isDownloaded;
        try (FileOutputStream outputStream = new FileOutputStream(tempFile)) {
            isDownloaded = download(inputStream, outputStream);
        } catch (IOException e) {
            log.error("无法创建下载临时文件, errorMessage=[{}]", e.getMessage(), e);
            isDownloaded = false;
        }
        if (!isDownloaded) {
            deleteTempFile(tempFile);
            return false;
        }
        if (tempFile.length() <= 0) {
            log.error("下载内容为空，放弃替换目标文件, target={}", targetFile.getPath());
            deleteTempFile(tempFile);
            return false;
        }
        try {
            Files.move(tempFile.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (IOException e) {
            log.error("替换目标文件失败, target={}, errorMessage=[{}]", targetFile.getPath(), e.getMessage(), e);
            deleteTempFile(tempFile);
            return false;
        }
    }

    /**
     * 清理下载失败的临时文件
     *
     * @param tempFile 临时文件
     */
    private static void deleteTempFile(File tempFile) {
        if (tempFile.exists() && !tempFile.delete()) {
            log.error("清理下载临时文件失败: {}", tempFile.getPath());
        }
    }

    /**
     * 由动图 zip 生成同名 gif
     * zip 内只有帧图片，帧显示时长来自 Artwork 中的帧列表
     *
     * @param artwork      动图信息，需包含帧列表
     * @param zipFile      已下载的动图 zip 文件，由调用方传入避免重复解析路径
     * @param downloadDir  画师目录，gif 输出到该目录
     * @param baseFileName 不含扩展名的文件名
     * @param targetDir    temp/user 目录，gif 需要复制一份过去；为 null 时只生成不复制
     */
    private static void generateUgoiraGif(Artwork artwork, File zipFile, String downloadDir, String baseFileName, String targetDir) {
        List<UgoiraFrameDto> frameList = artwork.getUgoiraFrameDtoList();
        if (frameList == null || frameList.isEmpty()) {
            log.error("动图帧信息为空，跳过gif生成, sourceArtworkId={}", artwork.getSourceArtworkId());
            return;
        }

        File gifFile = new File(downloadDir, baseFileName + "." + GIF_SUFFIX);
        boolean isGenerated = UgoiraGifConverter.convertZipToGif(zipFile, frameList, gifFile);
        if (!isGenerated) {
            // 转换失败时 zip 文件仍可正常使用，保留 zip 并只记录失败，不影响本次下载结果
            log.error("动图gif生成失败，已保留zip文件, sourceArtworkId={}, zip={}", artwork.getSourceArtworkId(), zipFile.getPath());
            return;
        }

        // 与图片一致地复制一份到 temp/user 目录，保证更新记录中也能看到动图
        // zip 不再复制到 temp/user，这里需要自行确保目标目录存在
        if (targetDir != null) {
            if (createDir(targetDir) == null) {
                log.error("创建temp/user目录失败，跳过gif复制, targetDir={}", targetDir);
                return;
            }
            copyFile(gifFile.getPath(), new File(targetDir, baseFileName + "." + GIF_SUFFIX).getPath());
        }
        log.info("动图gif生成完成, sourceArtworkId={}, gif={}", artwork.getSourceArtworkId(), gifFile.getPath());
    }

    /**
     * 正式下载图片
     *
     * @param inputStream  输入流
     * @param outputStream 输出流
     * @return true-下载成功 false-下载失败
     */
    private static boolean download(InputStream inputStream, FileOutputStream outputStream) {
        try {
            byte[] buffer = new byte[4096];
            int bytesRead;
            while ((bytesRead = inputStream.read(buffer)) != -1) {
                outputStream.write(buffer, 0, bytesRead);
            }
            return true;
        } catch (IOException e) {
            log.error("下载图片失败，请检查网络是否正常，有可能不是网络问题,errorMessage=[{}]", e.getMessage(), e);
            return false;
        }
    }


    /**
     * 正式下载并复制图片
     *
     * @param inputStream    输入流
     * @param outputStream   输出流
     * @param fileName       图片名
     * @param targetDir      目标文件夹
     * @param targetFileName 目标图片名
     * @return 下载状态 true-成功 false-失败
     */
    private static boolean download(InputStream inputStream, FileOutputStream outputStream, String fileName, String targetDir, String targetFileName) {
        if (inputStream == null || outputStream == null) {
            log.error("输入流或输出流为空");
            return false;
        }

        boolean downloadSuccess = download(inputStream, outputStream);
        if (downloadSuccess) {
            // 下载成功，进行图片复制
            File originFile = new File(fileName);
            if (!originFile.exists()) {
                log.error("下载成功的文件不存在");
                // 下载的文件不存在表示该文件下载失败
                return false;
            }
            if (targetDir == null || targetFileName == null) {
                // 未解析到有效的 temp/user 目录，仅跳过复制，已下载的文件保持完整
                log.warn("未解析到有效的temp/user目录，跳过图片复制: {}", fileName);
                return true;
            }
            if (isSameFile(originFile, new File(targetFileName))) {
                log.warn("源文件与目标文件路径相同，跳过复制: {}", fileName);
                return true;
            }
            File targetFileDir = createDir(targetDir);
            if (targetFileDir == null) {
                log.error("创建temp文件夹失败，无法记录更新数据");
                // 下载的文件存在，所以认为下载成功，此时只是因为进行扩展功能时失败
                return true;
            }
            // 使用提取的copyFile方法
            copyFile(fileName, targetFileName);
            // 无论复制是否成功，只要下载成功就返回true
            return true;
        } else {
            // 下载失败
            return false;
        }
    }

    /**
     * 复制文件
     *
     * @param sourceFile 源文件路径
     * @param targetFile 目标文件路径
     */
    private static void copyFile(String sourceFile, String targetFile) {
        File originFile = new File(sourceFile);
        if (!originFile.exists()) {
            log.error("源文件不存在: {}", sourceFile);
            return;
        }
        if (isSameFile(originFile, new File(targetFile))) {
            // 同一路径复制会先截断源文件再读到 0 字节，直接跳过避免数据损坏
            log.warn("源文件与目标文件路径相同，跳过复制: {}", sourceFile);
            return;
        }

        try (FileInputStream fis = new FileInputStream(originFile);
             FileOutputStream fos = new FileOutputStream(targetFile)) {
            byte[] buffer = new byte[4096];
            int bytesRead;
            while ((bytesRead = fis.read(buffer)) != -1) {
                fos.write(buffer, 0, bytesRead);
            }
        } catch (FileNotFoundException e) {
            log.error("文件读取失败, errorMessage=[{}]", e.getMessage(), e);
        } catch (IOException e) {
            log.error("文件复制失败--{}, errorMessage=[{}]", sourceFile, e.getMessage(), e);
        }
    }

    /**
     * 判断两个路径是否指向同一文件
     * 优先比较规范化路径（消除相对路径、符号链接、分隔符差异），解析失败时回退为绝对路径比较
     */
    private static boolean isSameFile(File first, File second) {
        try {
            return first.getCanonicalFile().equals(second.getCanonicalFile());
        } catch (IOException e) {
            return first.getAbsoluteFile().equals(second.getAbsoluteFile());
        }
    }

    /**
     * 确定文件扩展名
     * 优先使用响应头 Content-Type 的映射结果，取不到时回退为按 URL 后缀猜测
     * 公开给 PixivUtils 复用，保证「是否动图」与「落盘后缀」用的是同一套判定
     *
     * @param sourceUrl         图片URL
     * @param contentType 响应头 Content-Type，可为 null
     * @return 文件后缀名（不含点号）
     */
    public static String getSuffix(String sourceUrl, String contentType) {
        String contentTypeSuffix = getSuffixFromContentType(contentType);
        if (StringUtils.hasText(contentTypeSuffix)) {
            return contentTypeSuffix;
        }
        return getSuffix(sourceUrl);
    }

    /**
     * 判断资源是否为动图 zip
     * 与本类下载时的后缀判定共用 getSuffix，Content-Type 缺失时按 URL 后缀兜底，
     * 避免「写出了 zip 却因为没有帧列表而不生成 gif」的错配
     *
     * @param sourceUrl         资源URL
     * @param contentType 响应头 Content-Type，可为 null
     * @return true-动图 zip
     */
    public static boolean isUgoiraResource(String sourceUrl, String contentType) {
        return ZIP_SUFFIX.equals(getSuffix(sourceUrl, contentType));
    }

    /**
     * 从响应头 Content-Type 解析文件扩展名
     * 响应头可能带 charset 等参数，先截取分号前的类型部分再查表
     *
     * @param contentType 响应头 Content-Type
     * @return 文件后缀名，无法识别返回 null
     */
    private static String getSuffixFromContentType(String contentType) {
        if (!StringUtils.hasText(contentType)) {
            return null;
        }
        String mimeType = contentType.split(";")[0].trim().toLowerCase();
        return CONTENT_TYPE_SUFFIX_MAP.get(mimeType);
    }

    /**
     * 从URL中提取文件后缀
     * 如果URL格式不正确或为空，则默认返回"jpg"
     *
     * @param sourceUrl 图片URL地址
     * @return 文件后缀名（不含点号）
     */
    private static String getSuffix(String sourceUrl) {
        if (sourceUrl == null || sourceUrl.trim().isEmpty()) {
            log.error("获取文件后缀失败：URL为空");
            // 默认返回 jpg 作为后备
            return "jpg";
        }
        String[] split = sourceUrl.split("\\.");
        if (split.length < 2) {
            log.error("获取文件后缀失败：URL格式不正确，无法提取后缀: {}", sourceUrl);
            // 默认返回 jpg 作为后备
            return "jpg";
        }
        return split[split.length - 1];
    }
}