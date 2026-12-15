package com.sakanal.web.service.impl;

import cn.hutool.core.util.RandomUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.sakanal.web.constant.ArtworkStatusConstant;
import com.sakanal.web.constant.SourceConstant;
import com.sakanal.web.dto.ArtworkResourceDto;
import com.sakanal.web.dto.UgoiraMetaDto;
import com.sakanal.web.entity.Artwork;
import com.sakanal.web.entity.Artist;
import com.sakanal.web.service.ArtworkService;
import com.sakanal.web.service.PixivService;
import com.sakanal.web.service.ArtistService;
import com.sakanal.web.util.ArtworkUtils;
import com.sakanal.web.util.FileNameUtils;
import com.sakanal.web.util.PixivUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import javax.annotation.Resource;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static com.sakanal.web.util.PixivUtils.NUMBER_PATTERN;

/**
 * PixivService接口实现类，负责处理Pixiv相关的业务逻辑
 * <p>
 * 主要功能包括：
 * 1. 根据画师 ID 下载其全部作品
 * 2. 批量更新画师作品
 * 3. 重试下载失败的作品
 * 4. 更新最新作品
 * 5. 更改画师名称
 * 6. 重置作品下载状态
 * </p>
 *
 * @author sakanal
 */
@Slf4j
@Service
public class PixivServiceImpl implements PixivService {
    @Resource
    private PixivUtils pixivUtils;
    @Value("${system.baseDownloadDir}")
    private String baseDownloadDir;
    @Resource
    private ArtistService artistService;
    @Resource
    private ArtworkService artworkService;

    @Resource
    private ThreadPoolExecutor executor;

    /**
     * 根据artistId下载该画师的所有画作
     * <p>
     * 功能流程：
     * 1. 验证并保存画师信息到数据库(artist表)
     * 2. 初始化画作列表数据
     * 3. 处理图片组数据
     * 4. 剔除已完成下载的画作
     * 5. 保存新增画作到数据库并下载
     * </p>
     *
     * @param artistId 画师的 Pixiv ID
     */
    @Override
    public void downloadByArtistId(Long artistId) {
        // 获取画师名
        String artistName = pixivUtils.getArtistName(artistId);
        if (StringUtils.hasText(artistName)) {
            Artist existingArtist = artistService.getOne(new LambdaQueryWrapper<Artist>().eq(Artist::getSourceArtistId, artistId).last("limit 1"));
            if (existingArtist == null) {
                // 如果数据库中没有该画师的数据则进行新增数据
                Artist artist = new Artist(artistId, artistName, SourceConstant.PIXIV_SOURCE);
                boolean isSaved = artistService.save(artist);
                log.info("画师数据持久化：{}", isSaved ? "成功" : "失败");
                if (!isSaved) {
                    log.error("请重新再试，参数为：{}", artistId);
                    return;
                }
            } else {
                log.info("该作者已被标记，正在尝试更新数据");
            }
            // 根据画师 ID 和画师名初始化作品列表，会获取除 url 和 title 外的所有数据，多页作品尚未展开
            List<Artwork> initialArtworkList = pixivUtils.initArtworkList(artistId, artistName);
            if (initialArtworkList != null && !initialArtworkList.isEmpty()) {
                // 获取已存在的图片列表
                List<Artwork> existingArtworkList = artworkService.list(new LambdaQueryWrapper<Artwork>()
                        .eq(Artwork::getSource, SourceConstant.PIXIV_SOURCE)
                        .eq(Artwork::getArtistSourceId, artistId));
                // 处理新图片
                processNewArtworks(artistId, artistName, initialArtworkList, existingArtworkList, true);
            } else {
                log.error("画作数据初始化失败");
            }
        }
    }

    /**
     * 批量更新所有已关注画师的作品
     * <p>
     * 功能流程：
     * 1. 获取数据库中所有Pixiv画师信息
     * 2. 为每个画师获取最新作品列表
     * 3. 剔除已下载的作品
     * 4. 处理图片组数据
     * 5. 保存新增作品到数据库并下载
     * </p>
     */
    @Override
    public void update() {
        //从数据库中获取所有关注的Pixiv画师
        List<Artist> followedArtistList = artistService.list(new LambdaQueryWrapper<Artist>().eq(Artist::getSource, SourceConstant.PIXIV_SOURCE));
        if (followedArtistList.isEmpty()) {
            log.info("暂无关注的Pixiv画师");
            return;
        }
        // 按画师并发提交到线程池，画师内部下载阶段返回 Future 不阻塞池线程，避免逐画师串行
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        for (Artist artist : followedArtistList) {
            CompletableFuture<CompletableFuture<Void>> prepared = CompletableFuture.supplyAsync(
                    () -> prepareArtistUpdate(artist),
                    executor);
            CompletableFuture<Void> future = prepared
                    .thenCompose(task -> task)
                    .exceptionally(ex -> {
                        log.error("画师{}（id={}）更新异常", artist.getArtistName(), artist.getSourceArtistId(), ex);
                        return null;
                    });
            futures.add(future);
        }
        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
        log.info("更新完成");
    }

    /**
     * 拉取单个画师的新作品并返回下载任务 Future（不阻塞当前线程）
     *
     * @param artist 关注的画师
     * @return 该画师下载任务的 Future
     */
    private CompletableFuture<Void> prepareArtistUpdate(Artist artist) {
        // 针对每一个画师获取所有图片列表数据的基础数据，此时数据不存在url和title，并且未对图片组数据进行处理
        List<Artwork> initialArtworkList = pixivUtils.initArtworkList(artist.getSourceArtistId(), artist.getArtistName());
        if (initialArtworkList == null || initialArtworkList.isEmpty()) {
            log.info("画师{}（id={}）图片初始化失败或暂无新作品，请检查网站是否更新", artist.getArtistName(), artist.getSourceArtistId());
            return CompletableFuture.completedFuture(null);
        }
        // 获取已存在的图片列表
        List<Artwork> existingArtworkList = artworkService.list(new LambdaQueryWrapper<Artwork>()
                .eq(Artwork::getSource, SourceConstant.PIXIV_SOURCE)
                .eq(Artwork::getArtistSourceId, artist.getSourceArtistId()));
        // 处理新作品，根据情况决定是否使用用户模式下载
        boolean useUserMode = existingArtworkList.isEmpty();
        return processNewArtworksAsync(artist.getSourceArtistId(), artist.getArtistName(),
                initialArtworkList, existingArtworkList, useUserMode);
    }

    /**
     * 处理新图片的公共方法
     * <p>
     * 功能流程：
     * 1. 剔除已下载的图片数据
     * 2. 获取最终所需的图片数据，并对图片组数据进行处理
     * 3. 保存新增作品到数据库
     * 4. 下载图片
     * </p>
     *
     * @param artistId              平台画师 ID
     * @param artistName            画师名
     * @param initialArtworkList  初始图片列表
     * @param existingArtworkList 已存在的图片列表
     * @param defaultUseUserMode  默认是否使用用户模式下载（用户模式会将作品下载到 user 目录而非 temp 目录）
     */
    private void processNewArtworks(Long artistId, String artistName, List<Artwork> initialArtworkList, List<Artwork> existingArtworkList, boolean defaultUseUserMode) {
        processNewArtworksAsync(artistId, artistName, initialArtworkList, existingArtworkList, defaultUseUserMode).join();
    }

    /**
     * 处理新图片的公共方法（异步版本）
     * 拉取作品列表与保存为同步数据库操作，下载阶段返回 Future，由调用链组合而非在池内阻塞等待
     *
     * @return 该画师新作品下载完成并回写数据库的 Future
     */
    private CompletableFuture<Void> processNewArtworksAsync(Long artistId, String artistName, List<Artwork> initialArtworkList, List<Artwork> existingArtworkList, boolean defaultUseUserMode) {
        // 剔除已下载的图片数据
        List<Artwork> newArtworkList = new ArrayList<>(initialArtworkList);
        newArtworkList.removeAll(existingArtworkList);
        if (newArtworkList.isEmpty()) {
            log.info("画师：{}\tid：{}\t暂无新画作", artistName, artistId);
            return CompletableFuture.completedFuture(null);
        }
        // 获取最终所需的图片数据，并对图片组数据进行处理
        List<Artwork> processedArtworkList = getResultArtworkList(artistId, newArtworkList);
        if (processedArtworkList.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        boolean isBatchSaved = artworkService.saveBatch(processedArtworkList);
        log.info("画师：{}\tid：{}\t{}张新画作", artistName, artistId, processedArtworkList.size());
        log.info("图片数据持久化：{}", isBatchSaved ? "成功" : "失败");
        if (!isBatchSaved) {
            log.error("请重新再试，参数为：artistId={}, artistName={}", artistId, artistName);
            return CompletableFuture.completedFuture(null);
        }
        // 根据作品数量决定是否使用用户模式下载
        boolean useUserMode = defaultUseUserMode || processedArtworkList.size() > 100;
        return downloadArtworksAsync(processedArtworkList, useUserMode);
    }

    /**
     * 重试下载失败或未完成的图片
     * <p>
     * 功能流程：
     * 1. 获取状态为默认或失败的图片
     * 2. 重新下载这些图片
     * 3. 更新下载成功的图片状态
     * </p>
     */
    @Override
    public void againDownload() {
        // 获取未完成下载或下载失败的所有图片数据
        List<Artwork> artworkList = artworkService.list(new LambdaQueryWrapper<Artwork>()
                .eq(Artwork::getSource, SourceConstant.PIXIV_SOURCE)
                .and(query -> query.eq(Artwork::getStatus, ArtworkStatusConstant.DEFAULT_STATUS)
                        .or().eq(Artwork::getStatus, ArtworkStatusConstant.FAIL_STATUS)));
        if (artworkList != null && !artworkList.isEmpty()) {
            // 如果存在数据则进行下载
            downloadArtwork(artworkList);
        } else {
            log.info("暂无所需重新下载的画作");
        }
    }

    /**
     * 更新Pixiv最新作品
     * <p>
     * 功能流程：
     * 1. 获取Pixiv最新作品列表
     * 2. 解析获取作品ID列表
     * 3. 剔除已下载的作品
     * 4. 获取作品详细信息
     * 5. 筛选已关注画师的作品
     * 6. 处理图片组数据
     * 7. 保存新增作品到数据库并下载
     * </p>
     */
    @Override
    public void updateByNow() {
        // 1. 获取最新作品ID列表
        List<Artwork> latestArtworkList = getLatestSourceArtworkIdList();
        if (latestArtworkList == null || latestArtworkList.isEmpty()) {
            return;
        }

        // 2. 过滤已下载的作品
        List<Artwork> newArtworkList = filterDownloadedArtworks(latestArtworkList);
        if (newArtworkList.isEmpty()) {
            log.info("此页面所有数据已经完成更新");
            return;
        }

        // 3-6. 详情抓取、过滤、展开、保存下载全部用异步链串起来，不在线程池线程内阻塞等待池内任务
        CompletableFuture<Void> chain = getDetailedArtworkInfoAsync(newArtworkList)
                .thenApply(detailedArtworkList -> {
                    if (detailedArtworkList.isEmpty()) {
                        log.info("获取最新数据为空");
                        return Collections.<Artwork>emptyList();
                    }
                    return detailedArtworkList;
                })
                .thenApply(this::filterFollowedArtistArtworks)
                .thenApply(followedArtistArtworkList -> {
                    if (followedArtistArtworkList.isEmpty()) {
                        log.info("被标记的画师更新已经完成下载");
                        return Collections.<Artwork>emptyList();
                    }
                    return followedArtistArtworkList;
                })
                .thenApply(this::processArtworkGroups)
                .thenCompose(finalArtworkList -> {
                    if (finalArtworkList.isEmpty()) {
                        log.info("处理图片组后没有需要下载的作品");
                        return CompletableFuture.completedFuture(null);
                    }
                    return saveAndDownloadArtworksAsync(finalArtworkList);
                })
                .whenComplete((v, ex) -> {
                    if (ex != null) {
                        log.error("下载更新异常", ex);
                    }
                });
        // 仅在调用方（定时任务/Controller 等非池线程）边界处等待，池内不出现阻塞 join
        chain.join();
    }

    /**
     * 从JSON字符串中按照路径获取值
     *
     * @param jsonStr JSON字符串
     * @param path    路径数组
     * @return 路径对应的值
     */
    private Object getJsonValue(String jsonStr, String... path) {
        if (!StringUtils.hasText(jsonStr) || path == null || path.length == 0) {
            return null;
        }

        try {
            Object current = JSONUtil.parseObj(jsonStr);
            for (String key : path) {
                if (current instanceof JSONObject) {
                    current = ((JSONObject) current).get(key);
                } else {
                    return null;
                }
            }
            return current;
        } catch (Exception e) {
            log.error("JSON路径解析失败, jsonStr={}, path={}, errorMessage={}", jsonStr, Arrays.toString(path), e.getMessage(), e);
            return null;
        }
    }

    /**
     * 获取最新作品ID列表
     *
     * @return 最新作品ID列表
     */
    private List<Artwork> getLatestSourceArtworkIdList() {
        String version = RandomUtil.randomString(40);
        String url = "https://www.pixiv.net/ajax/follow_latest/illust?p=1&mode=all&lang=zh&version=" + version;

        // 在JDK 1.8中，try-with-resources要求资源变量在try语句内部声明
        try (InputStream inputStream = pixivUtils.getInputStream(url)) {
            if (inputStream == null) {
                log.error("获取更新数据失败");
                return null;
            }

            String urlResult = pixivUtils.getUrlResult(inputStream);
            Object ids = getJsonValue(urlResult, "body", "page", "ids");

            // 截取所有的图片Id
            if (ids != null) {
                Matcher matcher = NUMBER_PATTERN.matcher(ids.toString());
                List<Artwork> artworkList = new ArrayList<>();
                while (matcher.find()) {
                    String sourceArtworkIdStr = matcher.group();
                    Artwork artwork = new Artwork();
                    artwork.setSourceArtworkId(Long.valueOf(sourceArtworkIdStr));
                    artwork.setPageNo(1);
                    artwork.setTotalPageCount(1);
                    artwork.setSource(SourceConstant.PIXIV_SOURCE);
                    artwork.setStatus(ArtworkStatusConstant.DEFAULT_STATUS);
                    artworkList.add(artwork);
                }

                if (artworkList.isEmpty()) {
                    log.info("数据异常，没有获取到最新更新的任何相关数据, ids={}", ids);
                } else {
                    log.info("成功获取到{}个最新图片ID", artworkList.size());
                }
                return artworkList;
            } else {
                log.error("获取ids失败, response={}", urlResult);
                return null;
            }
        } catch (NumberFormatException e) {
            log.error("图片ID格式解析失败", e);
            return null;
        } catch (Exception e) {
            log.error("未获取到正确的数据,解析失败, url={}", url, e);
            return null;
        }
    }

    /**
     * 过滤已下载的作品
     *
     * @param artworkList 最新作品列表
     * @return 未下载的作品列表
     */
    private List<Artwork> filterDownloadedArtworks(List<Artwork> artworkList) {
        List<Long> sourceArtworkIdList = artworkList.stream()
                .map(Artwork::getSourceArtworkId)
                .collect(Collectors.toList());
        List<Artwork> dbArtworkList = artworkService.list(new LambdaQueryWrapper<Artwork>()
                .in(Artwork::getSourceArtworkId, sourceArtworkIdList)
                .eq(Artwork::getSource, SourceConstant.PIXIV_SOURCE));

        List<Artwork> newArtworkList = new ArrayList<>(artworkList);
        newArtworkList.removeAll(dbArtworkList);
        return newArtworkList;
    }

    /**
     * 异步获取作品详细信息
     * 提交全部详情任务后返回聚合 Future，不在提交线程内逐个 join；
     * 聚合结果在全部任务完成后由回调收集，避免池内阻塞等待导致线程池自锁
     *
     * @param artworkList 作品列表
     * @return 包含详细信息的作品列表 Future
     */
    private CompletableFuture<List<Artwork>> getDetailedArtworkInfoAsync(List<Artwork> artworkList) {
        // 用受控线程池并发取详情，避免 parallelStream 占用 commonPool 后与下载任务互相挤占
        List<CompletableFuture<Artwork>> detailFutureList = artworkList.stream()
                .map(artwork -> CompletableFuture.supplyAsync(() -> pixivUtils.getArtworkInfo(artwork.getSourceArtworkId()), executor))
                .collect(Collectors.toList());

        return CompletableFuture.allOf(detailFutureList.toArray(new CompletableFuture[0]))
                .thenApply(v -> detailFutureList.stream()
                        .map(CompletableFuture::join)
                        .filter(Objects::nonNull)
                        .collect(Collectors.toList()));
    }

    /**
     * 筛选已关注画师的作品
     *
     * @param artworkList 作品列表
     * @return 已关注画师的作品列表
     */
    private List<Artwork> filterFollowedArtistArtworks(List<Artwork> artworkList) {
        // 获取数据库中的画师信息
        Map<Long, String> followedArtistMap = artistService.list(new LambdaQueryWrapper<Artist>()
                        .eq(Artist::getSource, SourceConstant.PIXIV_SOURCE))
                .stream()
                .collect(Collectors.toMap(Artist::getSourceArtistId, Artist::getArtistName));

        // 获取最新更新中被标记的画师Id
        Set<Long> followedArtistIds = followedArtistMap.keySet();

        return artworkList.stream()
                .filter(artwork -> followedArtistIds.contains(artwork.getArtistSourceId()))
                .peek(artwork -> artwork.setArtistName(followedArtistMap.get(artwork.getArtistSourceId())))
                .collect(Collectors.toList());
    }

    /**
     * 处理图片组数据, 将图片组中的图片分别保存为单独的图片
     *
     * @param artworkList 作品列表
     * @return 处理后的作品列表
     */
    private List<Artwork> processArtworkGroups(List<Artwork> artworkList) {
        List<Artwork> finalArtworkList = new ArrayList<>();
        for (Artwork artwork : artworkList) {
            if (artwork.getTotalPageCount() == null || artwork.getTotalPageCount() <= 1) {
                // 单页作品不展开，但要保证 pageNo 有值（唯一键含 pageNo）
                if (artwork.getPageNo() == null) {
                    artwork.setPageNo(1);
                }
                finalArtworkList.add(artwork);
            } else {
                // 图片组按每页真实地址展开，避免页码替换失效时重复下载同一张图
                finalArtworkList.addAll(pixivUtils.buildPageArtworks(artwork));
            }
        }
        return finalArtworkList;
    }

    /**
     * 保存并异步下载作品
     * 保存为同步数据库操作，下载阶段返回 Future 由调用链组合，不在池内等待
     *
     * @param artworkList 作品列表
     * @return 全部下载完成并回写数据库的 Future
     */
    private CompletableFuture<Void> saveAndDownloadArtworksAsync(List<Artwork> artworkList) {
        boolean saved = artworkService.saveBatch(artworkList);
        log.info("图片数据持久化：{}", saved ? "成功" : "失败");
        return downloadArtworksAsync(artworkList, false);
    }

    /**
     * 更改作者名，更改数据库中的数据(artist/artwork)
     *
     * @param artistId      平台画师 ID
     * @param newArtistName 更新后的画师名
     * @return 更改结果
     */
    @Override
    public boolean changeArtistName(Long artistId, String newArtistName) {
        // 1. 查找画师
        Artist artist = artistService.getOne(new LambdaQueryWrapper<Artist>()
                .eq(Artist::getSourceArtistId, artistId)
                .eq(Artist::getSource, SourceConstant.PIXIV_SOURCE));

        if (artist == null) {
            log.error("未找到平台ID为{}的Pixiv画师", artistId);
            return false;
        }

        if (!StringUtils.hasText(newArtistName)) {
            log.error("新画师名不能为空，画师ID：{}", artistId);
            return false;
        }

        String oldArtistName = artist.getArtistName();
        // 目录与落库统一使用清洗后的画师名
        String normalizedNewName = FileNameUtils.sanitize(newArtistName);
        String normalizedOldName = FileNameUtils.sanitize(oldArtistName);
        if (newArtistName.equals(oldArtistName) && normalizedOldName.equals(normalizedNewName)) {
            log.info("新画师名与旧画师名相同，无需修改，画师ID：{}", artistId);
            return true;
        }

        // 2. 构建下载目录路径：旧目录可能是按原始名或清洗名创建的历史目录，两个候选都要检查
        File pixivRoot = new File(baseDownloadDir, SourceConstant.PIXIV_SOURCE);
        File oldDir = null;
        for (String oldNameCandidate : distinctNames(oldArtistName, normalizedOldName)) {
            File candidate = new File(pixivRoot, oldNameCandidate + "-" + artistId);
            if (candidate.exists()) {
                oldDir = candidate;
                break;
            }
        }
        // 3. 新目录名使用清洗后的名称，保证与落库值及后续下载路径一致
        File newDir = new File(pixivRoot, normalizedNewName + "-" + artistId);

        if (oldDir == null) {
            log.info("画师目录不存在，直接更新数据库，画师ID：{}", artistId);
            return updateArtistAndRelatedData(artistId, artist, normalizedNewName);
        }
        if (!oldDir.getAbsoluteFile().equals(newDir.getAbsoluteFile())) {
            boolean renameTo = oldDir.renameTo(newDir);
            if (!renameTo) {
                log.error("目录重命名失败，旧目录：{}, 新目录：{}", oldDir.getPath(), newDir.getPath());
                return false;
            }
            log.info("目录重命名成功，旧目录：{}, 新目录：{}", oldDir.getPath(), newDir.getPath());
        }

        // 4. 更新数据库中的画师信息和相关数据
        return updateArtistAndRelatedData(artistId, artist, normalizedNewName);
    }

    /**
     * 去重后的目录名候选，用于兼容历史原始名目录与清洗名目录
     */
    private List<String> distinctNames(String... names) {
        List<String> result = new ArrayList<>();
        for (String name : names) {
            if (StringUtils.hasText(name) && !result.contains(name)) {
                result.add(name);
            }
        }
        return result;
    }

    /**
     * 更新画师信息和相关数据
     *
     * @param artistId      平台画师 ID
     * @param artist        画师对象
     * @param newArtistName 新画师名
     * @return 是否更新成功
     */
    private boolean updateArtistAndRelatedData(Long artistId, Artist artist, String newArtistName) {
        try {
            // 两处都是轻量数据库操作，直接同步执行，不再提交到下载线程池后阻塞等待，避免占用/嵌套等待池内线程
            artist.setArtistName(newArtistName);
            boolean artistUpdateResult = artistService.updateById(artist);
            log.info("画师信息更新结果：{}，画师ID：{}, 新画师名：{}", artistUpdateResult ? "成功" : "失败", artistId, newArtistName);

            LambdaQueryWrapper<Artwork> queryWrapper = new LambdaQueryWrapper<Artwork>()
                    .eq(Artwork::getArtistSourceId, artistId)
                    .eq(Artwork::getSource, SourceConstant.PIXIV_SOURCE);
            List<Artwork> artworkList = artworkService.list(queryWrapper);
            boolean artworkUpdateResult = true;
            if (artworkList.isEmpty()) {
                log.info("没有需要更新的作品信息，画师ID：{}", artistId);
            } else {
                artworkList.forEach(artwork -> artwork.setArtistName(newArtistName));
                artworkUpdateResult = artworkService.updateBatchById(artworkList);
                log.info("作品信息更新结果：{}，画师ID：{}, 更新数量：{}", artworkUpdateResult ? "成功" : "失败", artistId, artworkList.size());
            }
            return artistUpdateResult && artworkUpdateResult;
        } catch (Exception e) {
            log.error("更新画师和相关数据失败，画师ID：{}, 新画师名：{}", artistId, newArtistName, e);
            return false;
        }
    }

    @Override
    public boolean saveArtist(Long artistId) {
        String artistName = pixivUtils.getArtistName(artistId);
        boolean save = false;
        if (StringUtils.hasText(artistName)) {
            Artist artist = new Artist(artistId, artistName, SourceConstant.PIXIV_SOURCE);
            save = artistService.save(artist);
        }
        return save;
    }

    @Override
    public void resetState(Long sourceArtworkId) {
        artworkService.update(new LambdaUpdateWrapper<Artwork>()
                .eq(Artwork::getSourceArtworkId, sourceArtworkId)
                .eq(Artwork::getSource, SourceConstant.PIXIV_SOURCE)
                .set(Artwork::getStatus, ArtworkStatusConstant.FAIL_STATUS));
    }


    /**
     * 获取图片列表的完整信息，处理批量请求（每批最多80张图片）
     * 由于Pixiv的API限制，单次请求不能超过80个图片ID
     *
     * @param artistId      平台画师 ID
     * @param artworkList 原始图片列表，包含artistSourceId/artistName/sourceArtworkId/pageNo/totalPageCount/source/status
     * @return 完整的图片列表，包含artistSourceId/artistName/sourceArtworkId/title/sourceUrl/pageNo/source/status
     */
    private List<Artwork> getResultArtworkList(Long artistId, List<Artwork> artworkList) {
        List<Artwork> finalArtworkList = new ArrayList<>();

        // Pixiv API限制：单次请求最多80个图片ID
        int batchSize = 80;
        int totalSize = artworkList.size();

        // 使用IntStream简化批次拆分逻辑
        IntStream.range(0, (int) Math.ceil((double) totalSize / batchSize))
                .forEach(i -> {
                    int startIndex = i * batchSize;
                    int endIndex = Math.min((i + 1) * batchSize, totalSize);
                    List<Artwork> batchList = artworkList.subList(startIndex, endIndex);

                    log.debug("处理批次 {}，图片数量：{}", i + 1, batchList.size());
                    boolean hasError = getArtworkList(artistId, batchList, finalArtworkList);
                    if (hasError) {
                        log.error("处理批次 {} 失败", i + 1);
                        throw new RuntimeException("处理图片列表失败");
                    }
                });

        return finalArtworkList;
    }

    /**
     * 获取下载图片所需的完整信息
     * 通过调用Pixiv的批量查询接口获取图片的title、src等详细信息
     * 注意：artworkList数量必须<=80，这是Pixiv API的限制
     * 同时会对图片组数据进行处理，展开为多个独立的Artwork对象
     *
     * @param artistId            平台画师 ID
     * @param artworkList       图片列表，包含artistSourceId/artistName/sourceArtworkId/pageNo/totalPageCount/source/status
     * @param resultArtworkList 结果列表，用于收集处理后的完整图片信息
     * @return 是否处理失败（true-失败，false-成功）
     */
    private boolean getArtworkList(Long artistId, List<Artwork> artworkList, List<Artwork> resultArtworkList) {
        StringBuilder builder = new StringBuilder("https://www.pixiv.net/ajax/user/" + artistId + "/profile/illusts?");
        for (Artwork artwork : artworkList) {
            builder.append("ids[]=").append(artwork.getSourceArtworkId()).append("&");
        }
        builder.append("work_category=illustManga&is_first_page=1&lang=zh");
        String responseJson;
        // 使用try-with-resources确保inputStream正确关闭 - JDK 1.8兼容：资源在try块内部声明
        try (InputStream inputStream = pixivUtils.getInputStream(builder.toString())) {
            if (inputStream == null) {
                return true;
            }
            // 解析页面数据并转成字符串用于后续获取实际有效数据
            responseJson = pixivUtils.getUrlResult(inputStream);
        } catch (IOException e) {
            log.error("获取URL结果失败", e);
            return true;
        }

        if (!StringUtils.hasText(responseJson)) {
            return true;
        }

        JSONObject worksJson;
        try {
            Object works = getJsonValue(responseJson, "body", "works");
            if (works == null) {
                log.error("获取works数据失败, responseJson={}", responseJson);
                return true;
            }
            worksJson = JSONUtil.parseObj(works);
        } catch (ClassCastException e) {
            log.error("works数据类型转换失败, 期望JSONObject, responseJson={}", responseJson, e);
            return true;
        } catch (Exception e) {
            log.error("解析works数据失败, responseJson={}", responseJson, e);
            return true;
        }
        for (Artwork artwork : artworkList) {
            Object value = worksJson.get(artwork.getSourceArtworkId().toString());
            if (value == null) {
                log.error("未找到图片ID {} 的数据", artwork.getSourceArtworkId());
                continue;
            }

            JSONObject artworkJson;
            try {
                artworkJson = JSONUtil.parseObj(value);
            } catch (Exception e) {
                log.error("解析图片ID {} 的数据失败, value={}", artwork.getSourceArtworkId(), value, e);
                continue;
            }

            String title = (String) artworkJson.get("title");
            artwork.setTitle(title);
            Integer pageCount = (Integer) artworkJson.get("pageCount");
            if (pageCount == null) {
                pageCount = 1;
                log.warn("图片ID {} 的接口 pageCount 为空，按 1 页处理", artwork.getSourceArtworkId());
            }

            String url = (String) artworkJson.get("url");
            if (!StringUtils.hasText(url)) {
                log.error("图片ID {} 的url为空", artwork.getSourceArtworkId());
                continue;
            }

            Integer illustType = artworkJson.getInt("illustType");
            boolean isUgoiraIllust = illustType != null && illustType == 2;
            // 动图没有静态原图，缩略图换出的 img-original 地址必然 404，直接改取 ugoira zip 地址与帧列表，省掉一次注定失败的下载请求
            if (isUgoiraIllust) {
                UgoiraMetaDto ugoiraMetaDto = pixivUtils.getUgoiraMeta(artwork.getSourceArtworkId());
                if (ugoiraMetaDto == null || !StringUtils.hasText(ugoiraMetaDto.getOriginalSrc())) {
                    // 动图接口失败时退回缩略图换出的地址，交给下载阶段的原始链接兜底再试，避免本条作品直接丢弃
                    log.error("动图资源获取失败，转入下载兜底, sourceArtworkId={}", artwork.getSourceArtworkId());
                    artwork.setSourceUrl(pixivUtils.getRealSourceUrl(url));
                } else {
                    artwork.setSourceUrl(ugoiraMetaDto.getOriginalSrc());
                    artwork.setUgoiraFrameDtoList(ugoiraMetaDto.getFrameList());
                }
            } else {
                artwork.setSourceUrl(pixivUtils.getRealSourceUrl(url));
            }

            // 图片组按每页真实地址展开为独立 Artwork，总页数以接口数据为准
            artwork.setTotalPageCount(pageCount);
            List<Artwork> pageArtworkList = pixivUtils.buildPageArtworks(artwork);
            if (pageArtworkList.isEmpty()) {
                log.error("获取图片ID {} 的分页数据失败", artwork.getSourceArtworkId());
            } else {
                resultArtworkList.addAll(pageArtworkList);
            }
        }
        return false;
    }


    /**
     * 正式下载图片（带用户模式选项）
     * 使用线程池并发下载图片，会对下载时间进行统计
     * 下载结果仅回写 artwork.status（0-未完成 1-成功 2-失败），重试由状态驱动
     * 仅提交任务并返回聚合 Future，不在方法内阻塞等待，避免调用链在池内自锁
     *
     * @param artworkList 图片列表，包含artistSourceId/artistName/sourceArtworkId/pageNo/totalPageCount/source/status
     * @param useUserMode 是否使用用户模式下载
     *                    true-作品保存到 user 目录（用于用户首次下载大量作品时）
     *                    false-作品保存到 temp 目录（用于日常更新下载）
     * @return 全部下载任务完成并批量回写数据库后的 Future
     */
    private CompletableFuture<Void> downloadArtworksAsync(List<Artwork> artworkList, boolean useUserMode) {
        if (artworkList.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }

        log.info("开始下载，共{}张图片", artworkList.size());
        long startTime = System.currentTimeMillis();
        AtomicInteger completedCount = new AtomicInteger(0);
        int totalCount = artworkList.size();
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        List<Artwork> updatedArtworks = Collections.synchronizedList(new ArrayList<>());

        for (Artwork artwork : artworkList) {
            CompletableFuture<Void> future = CompletableFuture.runAsync(() -> {
                try (ArtworkResourceDto artworkResource = pixivUtils.openArtworkResource(artwork)) {
                    if (artworkResource != null) {
                        String downloadDir = baseDownloadDir + File.separator + SourceConstant.PIXIV_SOURCE + File.separator + artwork.getArtistName() + "-" + artwork.getArtistSourceId() + File.separator;
                        boolean isDownloaded = ArtworkUtils.downloadArtwork(downloadDir, artwork, artworkResource, SourceConstant.PIXIV_SOURCE, useUserMode);

                        if (isDownloaded) {
                            log.info("{}的第{}张图片下载完成，剩余{}张图片等待下载",
                                    artwork.getArtistName(),
                                    completedCount.incrementAndGet(),
                                    (totalCount - completedCount.get()));
                            log.debug("下载完成的图片信息: {}", artwork);
                            artwork.setStatus(ArtworkStatusConstant.SUCCESS_STATUS);
                        } else {
                            artwork.setStatus(ArtworkStatusConstant.FAIL_STATUS);
                        }
                    } else {
                        artwork.setStatus(ArtworkStatusConstant.DEFAULT_STATUS);
                    }
                } catch (IOException e) {
                    log.error("处理图片下载时发生IO异常, sourceArtworkId={}, errorMessage={}", artwork.getSourceArtworkId(), e.getMessage(), e);
                    artwork.setStatus(ArtworkStatusConstant.FAIL_STATUS);
                } finally {
                    updatedArtworks.add(artwork);
                }
            }, executor);
            futures.add(future);
        }

        return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
                .thenRun(() -> {
                    // 批量更新数据库，减少数据库操作次数
                    if (!updatedArtworks.isEmpty()) {
                        artworkService.updateBatchById(updatedArtworks);
                    }
                    long endTime = System.currentTimeMillis();
                    log.info("总需要下载{}份图片", totalCount);
                    log.info("下载完成，耗时：{}秒", (endTime - startTime) / 1000);
                });
    }

    /**
     * 正式下载图片并等待完成
     * 仅在非线程池线程（定时任务/Controller 入口）调用，禁止在 executor 线程内调用
     *
     * @param artworkList 图片列表
     * @param useUserMode 是否使用用户模式下载
     */
    private void downloadArtwork(List<Artwork> artworkList, boolean useUserMode) {
        downloadArtworksAsync(artworkList, useUserMode).join();
    }

    /**
     * 正式下载图片（默认模式）
     * 调用downloadArtwork(artworkList, false)，不使用用户模式
     *
     * @param artworkList 图片列表，包含artistSourceId/artistName/sourceArtworkId/pageNo/totalPageCount/source/status
     */
    private void downloadArtwork(List<Artwork> artworkList) {
        downloadArtwork(artworkList, false);
    }

}