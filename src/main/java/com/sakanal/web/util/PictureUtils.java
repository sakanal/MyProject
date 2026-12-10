package com.sakanal.web.util;

import com.sakanal.web.constant.SourceConstant;
import com.sakanal.web.dto.PictureResourceDto;
import com.sakanal.web.dto.UgoiraFrameDto;
import com.sakanal.web.entity.Picture;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StringUtils;

import java.io.*;
import java.net.URL;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 图片下载工具类
 * 提供从不同图片源（Pixiv、Yande）下载图片的通用方法
 * 支持下载进度统计、文件复制等功能
 *
 * @author sakanal
 */
@Slf4j
public class PictureUtils {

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

    static {
        CONTENT_TYPE_SUFFIX_MAP.put("image/jpeg", "jpg");
        CONTENT_TYPE_SUFFIX_MAP.put("image/jpg", "jpg");
        CONTENT_TYPE_SUFFIX_MAP.put("image/png", "png");
        CONTENT_TYPE_SUFFIX_MAP.put("image/apng", "apng");
        CONTENT_TYPE_SUFFIX_MAP.put("image/gif", "gif");
        CONTENT_TYPE_SUFFIX_MAP.put("image/webp", "webp");
        CONTENT_TYPE_SUFFIX_MAP.put("application/zip", "zip");
    }

    /**
     * 下载图片的入口方法，根据图片来源类型选择对应的下载策略
     *
     * @param downloadDir     下载目录路径
     * @param picture         图片实体对象，包含下载所需的所有信息
     * @param pictureResource 图片资源（Pixiv使用），包含数据流与响应头类型
     * @param type            图片来源类型（Pixiv/Yande）
     * @param userFlag        是否使用用户模式下载（true-隔离用户下载，false-普通下载）
     * @return 下载是否成功
     */
    public static boolean downloadPicture(String downloadDir, Picture picture, PictureResourceDto pictureResource, String type, boolean userFlag) {
        switch (type) {
            case SourceConstant.YANDE_SOURCE: {
                return yande(downloadDir, picture);
            }
            case SourceConstant.PIXIV_SOURCE: {
                return pixiv(downloadDir, picture, pictureResource, userFlag);
            }
            default: {
                log.error("未知图片来源: {}", type);
                return false;
            }
        }
    }

    /**
     * 下载图片的简化版本，默认不使用用户模式
     *
     * @param downloadDir     下载目录路径
     * @param picture         图片实体对象
     * @param pictureResource 图片资源
     * @param type            图片来源类型
     * @return 下载是否成功
     */
    public static boolean downloadPicture(String downloadDir, Picture picture, PictureResourceDto pictureResource, String type) {
        return downloadPicture(downloadDir, picture, pictureResource, type, false);
    }

    private static boolean yande(String downloadDir, Picture picture) {
        if (picture == null || !StringUtils.hasText(picture.getSrc())) {
            log.error("图片信息或图片URL为空，无法下载");
            return false;
        }
        // 补充下载等场景不会预先走 getPages 建目录，这里必须兜底创建
        if (createDir(downloadDir) == null) {
            return false;
        }
        String suffix = getSuffix(picture.getSrc());
        String fileName = downloadDir + picture.getPictureId() + "." + suffix;

        try (InputStream inputStream = new URL(picture.getSrc()).openConnection().getInputStream();
             FileOutputStream outputStream = new FileOutputStream(fileName)) {
            return download(inputStream, outputStream);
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

    private static boolean pixiv(String downloadDir, Picture picture, PictureResourceDto pictureResource, boolean userFlag) {
        if (picture == null) {
            log.error("图片信息为空");
            return false;
        }
        if (pictureResource == null || pictureResource.getInputStream() == null) {
            log.error("图片数据流为空，pictureId: {}", picture.getPictureId());
            return false;
        }
        File file = createDir(downloadDir);
        if (file == null) {
            return false;
        }
        if (!StringUtils.hasText(picture.getSrc())) {
            log.error("图片URL为空，pictureId: {}", picture.getPictureId());
            return false;
        }
        String src = picture.getSrc();
        // 以响应头类型为准确定扩展名，避免 URL 后缀与实际内容不一致
        String suffix = getSuffix(src, pictureResource.getContentType());
        String baseFileName = picture.getPictureId() + "_p" + picture.getPageCount() + "_" + picture.getTitle();
        String fileName = downloadDir + baseFileName + "." + suffix;
        String targetDir;
        if (userFlag) {
            targetDir = downloadDir.replace(picture.getUserName() + "-" + picture.getUserId() + "\\", "user\\");
        } else {
            targetDir = downloadDir.replace(picture.getUserName() + "-" + picture.getUserId() + "\\", "temp\\");
        }
        String targetFileName = targetDir + baseFileName + "." + suffix;

        boolean isDownloaded;
        try (FileOutputStream outputStream = new FileOutputStream(fileName)) {
            isDownloaded = download(pictureResource.getInputStream(), outputStream, fileName, targetDir, targetFileName);
        } catch (IOException e) {
            log.error("无法建立图片路径，请检查图片标题是否存在无效数据,errorMessage=[{}]", e.getMessage(), e);
            return false;
        }

        if (!isDownloaded) {
            return false;
        }

        // 动图下载到的是帧图片压缩包，再生成一份 gif，效果与 pixiv 网页上看到的一致
        if (ZIP_SUFFIX.equals(suffix)) {
            generateUgoiraGif(picture, downloadDir, baseFileName, targetDir);
        }
        return true;
    }

    /**
     * 由动图 zip 生成同名 gif
     * zip 内只有帧图片，帧显示时长来自 Picture 中的帧列表
     *
     * @param picture      动图信息，需包含帧列表
     * @param downloadDir  下载目录
     * @param baseFileName 不含扩展名的文件名
     * @param targetDir    temp/user 目录，gif 需要与 zip 一样复制一份过去
     */
    private static void generateUgoiraGif(Picture picture, String downloadDir, String baseFileName, String targetDir) {
        List<UgoiraFrameDto> frameList = picture.getUgoiraFrameDtoList();
        if (frameList == null || frameList.isEmpty()) {
            log.error("动图帧信息为空，跳过gif生成, pictureId={}", picture.getPictureId());
            return;
        }

        File zipFile = new File(downloadDir + baseFileName + "." + ZIP_SUFFIX);
        File gifFile = new File(downloadDir + baseFileName + "." + GIF_SUFFIX);
        boolean isGenerated = UgoiraGifConverter.convertZipToGif(zipFile, frameList, gifFile);
        if (!isGenerated) {
            // 转换失败时 zip 文件仍可正常使用，保留 zip 并只记录失败，不影响本次下载结果
            log.error("动图gif生成失败，已保留zip文件, pictureId={}, zip={}", picture.getPictureId(), zipFile.getPath());
            return;
        }

        // 与图片一致地复制一份到 temp/user 目录，保证更新记录中也能看到动图
        copyFile(gifFile.getPath(), targetDir + baseFileName + "." + GIF_SUFFIX);
        log.info("动图gif生成完成, pictureId={}, gif={}", picture.getPictureId(), gifFile.getPath());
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
     * 确定文件扩展名
     * 优先使用响应头 Content-Type 的映射结果，取不到时回退为按 URL 后缀猜测
     * 公开给 PixivUtils 复用，保证「是否动图」与「落盘后缀」用的是同一套判定
     *
     * @param src         图片URL
     * @param contentType 响应头 Content-Type，可为 null
     * @return 文件后缀名（不含点号）
     */
    public static String getSuffix(String src, String contentType) {
        String contentTypeSuffix = getSuffixFromContentType(contentType);
        if (StringUtils.hasText(contentTypeSuffix)) {
            return contentTypeSuffix;
        }
        return getSuffix(src);
    }

    /**
     * 判断资源是否为动图 zip
     * 与本类下载时的后缀判定共用 getSuffix，Content-Type 缺失时按 URL 后缀兜底，
     * 避免「写出了 zip 却因为没有帧列表而不生成 gif」的错配
     *
     * @param src         资源URL
     * @param contentType 响应头 Content-Type，可为 null
     * @return true-动图 zip
     */
    public static boolean isUgoiraResource(String src, String contentType) {
        return ZIP_SUFFIX.equals(getSuffix(src, contentType));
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
     * @param src 图片URL地址
     * @return 文件后缀名（不含点号）
     */
    private static String getSuffix(String src) {
        if (src == null || src.trim().isEmpty()) {
            log.error("获取文件后缀失败：URL为空");
            // 默认返回 jpg 作为后备
            return "jpg";
        }
        String[] split = src.split("\\.");
        if (split.length < 2) {
            log.error("获取文件后缀失败：URL格式不正确，无法提取后缀: {}", src);
            // 默认返回 jpg 作为后备
            return "jpg";
        }
        return split[split.length - 1];
    }
}