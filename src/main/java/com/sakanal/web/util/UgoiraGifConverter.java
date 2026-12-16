package com.sakanal.web.util;

import com.madgag.gif.fmsware.AnimatedGifEncoder;
import com.sakanal.web.dto.UgoiraFrameDto;
import lombok.extern.slf4j.Slf4j;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Enumeration;
import java.util.List;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 动图 gif 生成工具
 * 把 pixiv 动图 zip 里的帧图片按各自的显示时长编码成一个无限循环的 gif
 * 编码器与 pixiv-toolkit 使用的 gif.js 同源（Kevin Weiner 的 GIFEncoder 实现），画质和体积表现接近
 *
 * @author sakanal
 */
@Slf4j
public class UgoiraGifConverter {

    /**
     * 调色板采样精度默认值，1 最精细、30 最粗糙，5 在画质与耗时之间较均衡
     */
    public static final int DEFAULT_COLOR_QUALITY = 5;

    /**
     * 调色板采样精度的有效区间，超出范围的值会被收敛到边界
     */
    public static final int MIN_COLOR_QUALITY = 1;
    public static final int MAX_COLOR_QUALITY = 30;

    /**
     * 当前生效的调色板采样精度
     * 静态工具类无法注入配置，由 MyPixivConfig 启动时通过 setColorQuality 写入
     */
    private static volatile int colorQuality = DEFAULT_COLOR_QUALITY;

    /**
     * gif 循环次数，0 表示无限循环
     */
    private static final int REPEAT_FOREVER = 0;

    /**
     * 帧时长缺失或非法时使用的默认值，单位毫秒
     */
    private static final int DEFAULT_FRAME_DELAY = 100;

    /**
     * 编码中间文件的扩展名
     * 先写临时文件、成功后再替换目标文件，失败时不会残留半成品，也不会破坏已生成的 gif
     */
    private static final String TEMP_SUFFIX = ".tmp";

    static {
        // 关闭 ImageIO 的磁盘缓存，避免逐帧解码时在临时目录反复落盘
        ImageIO.setUseCache(false);
    }

    private UgoiraGifConverter() {
    }

    /**
     * 设置调色板采样精度
     * 数值越小颜色越准、编码越慢；配置项为 system.pixiv.gif-quality
     *
     * @param newColorQuality 1 最准、30 最快，超出有效区间时收敛到边界
     */
    public static void setColorQuality(int newColorQuality) {
        int effectiveColorQuality = Math.min(Math.max(newColorQuality, MIN_COLOR_QUALITY), MAX_COLOR_QUALITY);
        if (effectiveColorQuality != newColorQuality) {
            log.error("gif-quality 超出有效范围，按边界值处理, 配置值={}, 有效范围={}~{}",
                    newColorQuality, MIN_COLOR_QUALITY, MAX_COLOR_QUALITY);
        }
        UgoiraGifConverter.colorQuality = effectiveColorQuality;
    }

    /**
     * 把动图 zip 转换为 gif
     *
     * @param ugoiraZipFile 动图 zip 文件
     * @param frameList     帧文件名与显示时长，顺序即播放顺序
     * @param gifFile       输出的 gif 文件
     * @return 生成是否成功
     */
    public static boolean convertZipToGif(File ugoiraZipFile, List<UgoiraFrameDto> frameList, File gifFile) {
        if (ugoiraZipFile == null || !ugoiraZipFile.exists() || gifFile == null
                || frameList == null || frameList.isEmpty()) {
            log.error("动图gif生成参数不完整, zipFile={}, frameCount={}",
                    ugoiraZipFile, frameList == null ? 0 : frameList.size());
            return false;
        }

        // 先写临时文件，编码成功后再替换目标文件：
        // 失败时既不残留半成品，也不会把上一次已生成的正常 gif 截成空文件
        // 临时文件名带唯一后缀，避免同一作品并发转换时互相覆盖
        File tempGifFile = new File(gifFile.getPath() + "." + UUID.randomUUID() + TEMP_SUFFIX);

        try (ZipFile zipFile = new ZipFile(ugoiraZipFile)) {
            boolean isEncoded;
            try (OutputStream gifOutputStream = new BufferedOutputStream(new FileOutputStream(tempGifFile))) {
                isEncoded = encodeFrames(zipFile, ugoiraZipFile, frameList, gifOutputStream);
            }

            // 流已关闭，此时删除在 Windows 上不会因文件被占用而失败
            if (!isEncoded) {
                deleteIncompleteGif(tempGifFile);
                return false;
            }

            Files.move(tempGifFile.toPath(), gifFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (IOException e) {
            log.error("动图gif生成失败, zip={}, errorMessage=[{}]", ugoiraZipFile.getPath(), e.getMessage(), e);
            deleteIncompleteGif(tempGifFile);
            return false;
        }
    }

    /**
     * 把帧图片逐帧编码到输出流
     * 只负责编码，不负责关闭流与清理文件，清理动作由调用方在流关闭后执行
     *
     * @param zipFile        已打开的动图 zip
     * @param ugoiraZipFile  动图 zip 文件，仅用于日志
     * @param frameList      帧文件名与显示时长
     * @param gifOutputStream gif 输出流，由调用方负责关闭
     * @return 是否编码成功，没有可用帧或收尾失败时返回 false
     */
    private static boolean encodeFrames(ZipFile zipFile, File ugoiraZipFile, List<UgoiraFrameDto> frameList,
                                        OutputStream gifOutputStream) {
        AnimatedGifEncoder gifEncoder = new AnimatedGifEncoder();
        int currentColorQuality = colorQuality;
        int imageWidth = 0;
        int imageHeight = 0;
        int addedFrameCount = 0;

        for (UgoiraFrameDto frame : frameList) {
            ZipEntry frameEntry = findFrameEntry(zipFile, frame.getFile());
            if (frameEntry == null) {
                log.error("动图zip中缺少帧文件，跳过该帧, zip={}, frame={}", ugoiraZipFile.getName(), frame.getFile());
                continue;
            }

            BufferedImage frameImage = readFrameImage(zipFile, frameEntry);
            if (frameImage == null) {
                log.error("动图帧图片解码失败，跳过该帧, frame={}", frame.getFile());
                continue;
            }

            if (addedFrameCount == 0) {
                // 尺寸与循环设置只在首帧生效，后续帧必须与首帧同尺寸才能拼进同一个 gif
                imageWidth = frameImage.getWidth();
                imageHeight = frameImage.getHeight();
                gifEncoder.setSize(imageWidth, imageHeight);
                gifEncoder.setRepeat(REPEAT_FOREVER);
                gifEncoder.setQuality(currentColorQuality);
                gifEncoder.start(gifOutputStream);
            } else if (frameImage.getWidth() != imageWidth || frameImage.getHeight() != imageHeight) {
                log.error("动图帧尺寸与首帧不一致，跳过该帧, frame={}, size={}x{}",
                        frame.getFile(), frameImage.getWidth(), frameImage.getHeight());
                continue;
            }

            // 每帧显示时长不同，必须在写入该帧之前设置
            gifEncoder.setDelay(frame.getDelay() > 0 ? frame.getDelay() : DEFAULT_FRAME_DELAY);
            gifEncoder.addFrame(frameImage);
            addedFrameCount++;
        }

        if (addedFrameCount == 0) {
            log.error("动图zip中没有可用的帧图片，放弃生成gif, zip={}", ugoiraZipFile.getPath());
            return false;
        }

        if (!gifEncoder.finish()) {
            log.error("动图gif编码失败, zip={}", ugoiraZipFile.getPath());
            return false;
        }
        return true;
    }

    /**
     * 在 zip 中查找帧文件
     * 先按元数据给出的名称精确匹配，找不到时再去掉可能存在的目录前缀按文件名匹配
     *
     * @param zipFile   动图 zip
     * @param frameFile 元数据中的帧文件名
     * @return 对应的 zip 条目，找不到返回 null
     */
    private static ZipEntry findFrameEntry(ZipFile zipFile, String frameFile) {
        ZipEntry frameEntry = zipFile.getEntry(frameFile);
        if (frameEntry != null) {
            return frameEntry;
        }

        Enumeration<? extends ZipEntry> entryEnumeration = zipFile.entries();
        while (entryEnumeration.hasMoreElements()) {
            ZipEntry candidateEntry = entryEnumeration.nextElement();
            if (!candidateEntry.isDirectory() && candidateEntry.getName().endsWith("/" + frameFile)) {
                return candidateEntry;
            }
        }
        return null;
    }

    /**
     * 读取并解码单帧图片
     *
     * @param zipFile    动图 zip
     * @param frameEntry 帧文件条目
     * @return 解码后的图片，失败返回 null
     */
    private static BufferedImage readFrameImage(ZipFile zipFile, ZipEntry frameEntry) {
        try (InputStream frameInputStream = zipFile.getInputStream(frameEntry)) {
            return ImageIO.read(frameInputStream);
        } catch (IOException e) {
            log.error("读取动图帧数据失败, frame={}, errorMessage=[{}]", frameEntry.getName(), e.getMessage());
            return null;
        }
    }

    /**
     * 删除编码失败产生的文件，避免留下内容不完整的文件
     * 必须在输出流关闭后调用，否则 Windows 下会因文件被占用而删除失败
     *
     * @param gifFile 待删除的临时 gif 文件
     */
    private static void deleteIncompleteGif(File gifFile) {
        if (gifFile.exists() && !gifFile.delete()) {
            log.error("清理未完成的gif文件失败: {}", gifFile.getPath());
        }
    }
}
