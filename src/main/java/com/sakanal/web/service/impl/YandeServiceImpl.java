package com.sakanal.web.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.sakanal.web.constant.ArtworkStatusConstant;
import com.sakanal.web.constant.SourceConstant;
import com.sakanal.web.entity.Artist;
import com.sakanal.web.entity.Artwork;
import com.sakanal.web.service.ArtistService;
import com.sakanal.web.service.ArtworkService;
import com.sakanal.web.service.YandeService;
import com.sakanal.web.util.ArtworkUtils;
import com.sakanal.web.util.FileNameUtils;
import com.sakanal.web.util.MySslUtils;
import lombok.extern.slf4j.Slf4j;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import javax.annotation.Resource;
import javax.net.ssl.SSLHandshakeException;
import java.io.File;
import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static com.sakanal.web.constant.SourceConstant.YANDE_SOURCE;
import static com.sakanal.web.constant.SourceConstant.YANDE_URL;

/**
 * Yande服务实现类
 * 负责处理Yande.re网站的图片下载业务
 * 主要功能包括：
 * 1. 根据标签（tags）搜索并下载图片
 * 2. 批量更新已关注标签的图片
 * 3. 重试下载失败的图片
 * 4. 并发下载所有页面的图片
 *
 * @author sakanal
 */
@Slf4j
@Service
public class YandeServiceImpl implements YandeService {
    /**
     * 匹配纯数字页码，用于防御分页结构变化导致的解析异常
     */
    private static final Pattern PAGE_NUMBER_PATTERN = Pattern.compile("\\d+");
    @Value("${system.baseDownloadDir}")
    private String baseDownloadDir;
    @Resource
    private ArtistService artistService;
    @Resource
    private ArtworkService artworkService;
    @Resource
    private ThreadPoolExecutor executor;

    /**
     * 从分页容器中解析最大页码
     * 不依赖固定下标：只收集纯数字文本并取最大值；分页缺失或文本非数字时返回0，不抛异常
     */
    static int parseTotalPages(Document pageDocument) {
        if (pageDocument == null) {
            return 0;
        }
        Elements pagination = pageDocument.getElementsByClass("pagination");
        if (pagination.isEmpty()) {
            log.warn("未找到分页容器，无法解析总页数");
            return 0;
        }
        int maxPage = 0;
        for (Element link : pagination.get(0).getElementsByTag("a")) {
            String text = link.text() == null ? "" : link.text().trim();
            if (!PAGE_NUMBER_PATTERN.matcher(text).matches()) {
                continue;
            }
            try {
                int page = Integer.parseInt(text);
                if (page > maxPage) {
                    maxPage = page;
                }
            } catch (NumberFormatException e) {
                log.warn("页码解析失败，忽略该页码：{}", text);
            }
        }
        if (maxPage <= 0) {
            log.warn("分页信息中没有有效的数字页码");
            return 0;
        }
        log.info("总页数为:{}", maxPage);
        return maxPage;
    }

    /**
     * 下载指定标签的所有图片
     * 功能流程：
     * 1. 规范化标签名：artist 表保留原始标签，目录与 artwork 统一使用清洗后的名称
     * 2. 先确保 artist 记录存在，网络失败也不会丢失关注对象
     * 3. 初始化 SSL 设置
     * 4. 获取总页数
     * 5. 创建并校验下载目录，补下历史失败作品
     * 6. 并发下载所有页面的图片
     *
     * @param tags 搜索标签（原始 tag），最终会作为画师名使用
     */
    @Override
    public String download(String tags) {
        return doDownload(tags).message;
    }

    /**
     * 执行单个标签下载并返回结构化结果（供接口与批量更新汇总使用）
     */
    private DownloadOutcome doDownload(String tags) {
        if (!StringUtils.hasText(tags)) {
            log.error("标签为空，无法下载");
            return DownloadOutcome.failure("标签为空，无法下载");
        }
        // artist 表按原始 tag 查找/保存，不做 trim，避免与历史原始名不一致
        String artistName = FileNameUtils.sanitize(tags);

        // 网络异常时也不能丢失关注对象，先保证 artist 表中有记录（artist 表存原始 tag）
        createArtistIfNotExists(tags);

        // 初始化 SSL 设置（幂等，仅首次真正初始化）
        if (!initSsl()) {
            log.error("标签[{}]SSL初始化失败，本次跳过", tags);
            return DownloadOutcome.failure("标签[" + tags + "]下载失败：SSL初始化失败");
        }

        String baseUrl = YANDE_URL + "post?tags=" + encodeTag(tags);
        Document pageDocument = getDocument(baseUrl, "获取总页数");
        if (pageDocument == null) {
            log.error("标签[{}]获取总页数失败，本次跳过，artist记录已保留，后续可通过/upload自动重试", tags);
            return DownloadOutcome.failure("标签[" + tags + "]下载失败：获取总页数失败，artist记录已保留，后续可自动重试");
        }
        String tempDownloadDir = buildDownloadDir(artistName);
        PageResult pageResult = getPages(pageDocument, tags, artistName, tempDownloadDir);
        if (pageResult.pages < 0) {
            return DownloadOutcome.failure("标签[" + tags + "]下载失败：下载目录不可用");
        }
        if (pageResult.pages == 0) {
            String message = "标签[" + tags + "]未获取到有效页数，补充下载成功" + pageResult.supplementSuccess
                    + "张，失败" + pageResult.supplementFailed + "张";
            log.error(message);
            return new DownloadOutcome(true, pageResult.supplementFailed, message);
        }
        // 下载入口再次确认目录可用，避免目录在解析后被删除导致整批静默失败
        if (!ensureDownloadDir(tempDownloadDir)) {
            log.error("标签[{}]下载目录不可用，本次跳过：{}", tags, tempDownloadDir);
            return DownloadOutcome.failure("标签[" + tags + "]下载失败：下载目录不可用");
        }

        long start = System.currentTimeMillis();
        PageStats pageStats = downloadAllPages(baseUrl, tags, tempDownloadDir, pageResult.pages);
        int success = pageResult.supplementSuccess + pageStats.success;
        int failed = pageResult.supplementFailed + pageStats.failed;
        int failedPages = pageStats.failedPages;
        long end = System.currentTimeMillis();
        log.info("耗时：{}秒", (end - start) / 1000);
        String message = "标签[" + tags + "]" + (failed == 0 && failedPages == 0 ? "下载完成" : "部分失败")
                + "：成功" + success + "张，失败" + failed + "张"
                + (failedPages > 0 ? "，页面获取失败" + failedPages + "页" : "");
        log.info(message);
        return new DownloadOutcome(failedPages == 0, failed, message);
    }

    /**
     * 构建标签对应的下载目录，目录名统一使用清洗后的标签名
     */
    private String buildDownloadDir(String artistName) {
        return baseDownloadDir + File.separator + YANDE_SOURCE + File.separator + artistName + File.separator;
    }

    /**
     * 对查询标签做 URL 编码，避免空格、/、#、& 等字符破坏查询参数
     */
    private String encodeTag(String tag) {
        try {
            return URLEncoder.encode(tag, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException("UTF-8编码不可用", e);
        }
    }

    /**
     * 确保目录存在且可写
     *
     * @return true-目录已存在且可写
     */
    private boolean ensureDownloadDir(String downloadDir) {
        File file = new File(downloadDir);
        if (!file.isDirectory() && !file.mkdirs() && !file.isDirectory()) {
            log.error("创建文件夹失败，请检查路径是否正确：{}", downloadDir);
            return false;
        }
        if (!file.canWrite()) {
            log.error("下载目录不可写，请检查权限：{}", downloadDir);
            return false;
        }
        return true;
    }

    /**
     * 并发下载所有页面的图片
     * 使用CompletableFuture实现异步并发下载
     *
     * @param baseUrl         基础URL
     * @param tags            搜索标签
     * @param tempDownloadDir 临时下载目录路径
     * @param pages           总页数
     */
    private PageStats downloadAllPages(String baseUrl, String tags, String tempDownloadDir, int pages) {
        List<CompletableFuture<Void>> pageFutures = new ArrayList<>();
        List<Artwork> allUpdatedArtworks = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger failedPages = new AtomicInteger();

        for (int page = 1; page <= pages; page++) {
            CompletableFuture<Void> pageFuture = processSinglePage(
                    baseUrl, tags, tempDownloadDir, page, allUpdatedArtworks, failedPages);
            pageFutures.add(pageFuture);
        }

        CompletableFuture.allOf(pageFutures.toArray(new CompletableFuture[0])).join();
        updateDatabase(allUpdatedArtworks);
        PageStats stats = new PageStats();
        stats.failedPages = failedPages.get();
        for (Artwork artwork : allUpdatedArtworks) {
            if (ArtworkStatusConstant.SUCCESS_STATUS.equals(artwork.getStatus())) {
                stats.success++;
            } else {
                stats.failed++;
            }
        }
        if (stats.failedPages > 0) {
            log.error("标签[{}]共有{}页页面获取失败，本次下载结果不完整", tags, stats.failedPages);
        }
        return stats;
    }

    /**
     * 处理单个页面的图片下载
     * 异步获取页面图片列表，然后下载该页面的所有图片
     *
     * @param baseUrl            基础URL
     * @param tags               搜索标签
     * @param tempDownloadDir    临时下载目录路径
     * @param currentPage        当前页码
     * @param allUpdatedArtworks 所有更新的图片列表（线程安全）
     * @param failedPages        页面获取/解析失败的累计计数（线程安全）
     * @return CompletableFuture对象
     */
    private CompletableFuture<Void> processSinglePage(
            String baseUrl, String tags, String tempDownloadDir, int currentPage,
            List<Artwork> allUpdatedArtworks, AtomicInteger failedPages) {

        return CompletableFuture.<List<Artwork>>supplyAsync(() -> {
                    String pageUrl = baseUrl + "&page=" + currentPage;
                    Document document;
                    try {
                        document = getDocumentWithRetry(pageUrl, "获取页面数据");
                    } catch (RuntimeException e) {
                        log.error("获取第{}页页面数据异常，计入失败页数, pageUrl={}", currentPage, pageUrl, e);
                        document = null;
                    }
                    if (document == null) {
                        log.error("获取第{}页页面数据失败，计入失败页数, pageUrl={}", currentPage, pageUrl);
                        failedPages.incrementAndGet();
                        return Collections.emptyList();
                    }
                    List<Artwork> artworks;
                    try {
                        artworks = initArtworkList(document, tags);
                    } catch (RuntimeException e) {
                        log.error("解析第{}页图片列表异常，计入失败页数, pageUrl={}", currentPage, pageUrl, e);
                        failedPages.incrementAndGet();
                        return Collections.emptyList();
                    }
                    return artworks != null ? artworks : Collections.emptyList();
                }, executor)
                // 必须用 thenCompose 把下载阶段串成异步链，不能在池内 join 等待池内任务，否则线程池会被自己饿死
                .thenComposeAsync(artworks -> {
                    if (artworks.isEmpty()) {
                        return CompletableFuture.completedFuture(null);
                    }
                    return downloadArtworksForPage(artworks, currentPage, tempDownloadDir, allUpdatedArtworks);
                }, executor);
    }

    /**
     * 下载单个页面内的所有图片
     * 使用线程池并发下载该页面的所有图片
     * 返回未完成的Future，由调用方组合等待，禁止在本方法内部阻塞等待
     *
     * @param artworks           图片列表
     * @param currentPage        当前页码
     * @param tempDownloadDir    临时下载目录路径
     * @param allUpdatedArtworks 所有更新的图片列表（线程安全）
     * @return 该页全部图片下载完成（含批量落库）的Future
     */
    private CompletableFuture<Void> downloadArtworksForPage(
            List<Artwork> artworks, int currentPage, String tempDownloadDir,
            List<Artwork> allUpdatedArtworks) {

        List<CompletableFuture<Void>> artworkFutures = new ArrayList<>();
        List<Artwork> artworksToUpdate = Collections.synchronizedList(new ArrayList<>());

        for (int i = 0; i < artworks.size(); i++) {
            final int currentIndex = i;
            final Artwork artwork = artworks.get(i);

            CompletableFuture<Void> artworkFuture = CompletableFuture.runAsync(() -> {
                log.info("第{}页，第{}张图片开始下载", currentPage, currentIndex + 1);

                boolean needUpdateUrl = isArtworkInfoUrl(artwork);
                boolean downloadResult = download(artwork, tempDownloadDir);

                if (downloadResult) {
                    log.info("第{}页，第{}张图片完成", currentPage, currentIndex + 1);
                    artwork.setStatus(ArtworkStatusConstant.SUCCESS_STATUS);
                } else {
                    log.info("存入失败队列，等待后续下载");
                    artwork.setStatus(ArtworkStatusConstant.FAIL_STATUS);
                }

                if (needUpdateUrl) {
                    artworksToUpdate.add(artwork);
                }
                allUpdatedArtworks.add(artwork);
            }, executor);
            artworkFutures.add(artworkFuture);
        }

        return CompletableFuture.allOf(artworkFutures.toArray(new CompletableFuture[0]))
                .thenRun(() -> {
                    if (!artworksToUpdate.isEmpty()) {
                        artworkService.updateBatchById(artworksToUpdate);
                    }
                });
    }

    /**
     * 批量更新数据库
     * 更新所有下载完成的图片状态
     *
     * @param allUpdatedArtworks 所有更新的图片列表
     */
    private void updateDatabase(List<Artwork> allUpdatedArtworks) {
        if (!allUpdatedArtworks.isEmpty()) {
            artworkService.updateBatchById(allUpdatedArtworks);
        }
    }

    @Override
    public String againDownload() {
        // 获取数据中状态为 default 和 fail 的数据
        List<Artwork> artworkList = artworkService.list(new LambdaQueryWrapper<Artwork>()
                .eq(Artwork::getSource, YANDE_SOURCE)
                .and(query -> query.eq(Artwork::getStatus, ArtworkStatusConstant.DEFAULT_STATUS)
                        .or().eq(Artwork::getStatus, ArtworkStatusConstant.FAIL_STATUS)));
        if (artworkList == null || artworkList.isEmpty()) {
            log.info("暂无图片需要补充下载");
            return "暂无图片需要补充下载";
        }
        if (!initSsl()) {
            log.error("补充下载失败：SSL初始化失败");
            return "补充下载失败：SSL初始化失败";
        }
        log.info("当前有{}图片需要进行补充下载", artworkList.size());

        // 先按目录分组做可写校验，目录不可用的作品直接计入失败，避免逐张尝试后接口无感知
        Map<String, Boolean> dirStatus = new HashMap<>();
        List<Artwork> pendingArtworks = new ArrayList<>();
        int dirFailed = 0;
        for (Artwork artwork : artworkList) {
            String dirName = FileNameUtils.sanitize(artwork.getArtistName());
            if (!StringUtils.hasText(dirName)) {
                dirFailed++;
                continue;
            }
            String tempDownloadDir = buildDownloadDir(dirName);
            Boolean valid = dirStatus.get(tempDownloadDir);
            if (valid == null) {
                valid = ensureDownloadDir(tempDownloadDir);
                dirStatus.put(tempDownloadDir, valid);
            }
            if (!valid) {
                dirFailed++;
                continue;
            }
            pendingArtworks.add(artwork);
        }
        if (dirFailed > 0) {
            log.error("补充下载：{}张作品因下载目录不可用被跳过", dirFailed);
        }

        AtomicInteger count = new AtomicInteger(1);
        AtomicInteger failedCount = new AtomicInteger(dirFailed);
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        List<Artwork> updatedArtworks = Collections.synchronizedList(new ArrayList<>());

        for (Artwork artwork : pendingArtworks) {
            CompletableFuture<Void> future = CompletableFuture.runAsync(() -> {
                String dirName = FileNameUtils.sanitize(artwork.getArtistName());
                String tempDownloadDir = buildDownloadDir(dirName);
                // 如果src是页面数据会去获取实际的图片数据，如果src是图片数据则直接进行下载
                if (download(artwork, tempDownloadDir)) {
                    log.info("第{}张图片完成下载", count.getAndIncrement());
                    artwork.setStatus(ArtworkStatusConstant.SUCCESS_STATUS);
                } else {
                    log.error("第{}张图片下载失败", count.getAndIncrement());
                    failedCount.incrementAndGet();
                }
                updatedArtworks.add(artwork);
            }, executor);
            futures.add(future);
        }

        // 等待所有下载任务完成
        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();

        if (!updatedArtworks.isEmpty()) {
            artworkService.updateBatchById(updatedArtworks);
        }
        int success = artworkList.size() - failedCount.get();
        String message = "补充下载完成：成功" + success + "张，失败" + failedCount.get() + "张";
        log.info(message);
        return message;
    }

    @Override
    public String update() {
        List<Artist> artistList = artistService.list(new LambdaQueryWrapper<Artist>().eq(Artist::getSource, YANDE_SOURCE));
        if (artistList == null || artistList.isEmpty()) {
            log.info("暂无需要更新的Yande标签");
            return "暂无需要更新的Yande标签";
        }
        int successTags = 0;
        List<String> failedTags = new ArrayList<>();
        for (Artist artist : artistList) {
            String tag = artist.getArtistName();
            try {
                DownloadOutcome outcome = doDownload(tag);
                log.info(outcome.message);
                if (outcome.isAllSuccess()) {
                    successTags++;
                } else {
                    failedTags.add(tag);
                }
            } catch (Exception e) {
                failedTags.add(tag);
                log.error("标签[{}]更新异常", tag, e);
            }
        }
        String message;
        if (failedTags.isEmpty()) {
            message = "更新完成：共" + artistList.size() + "个标签，全部成功";
        } else {
            message = "更新结束：成功" + successTags + "个标签，失败" + failedTags.size() + "个标签，失败标签：" + String.join(",", failedTags);
        }
        log.info(message);
        return message;
    }

    /**
     * 获取总页数并准备下载目录
     * 同时处理以下逻辑：
     * 1. 解析总页数（带边界与格式保护，异常不向外冒出）
     * 2. 创建并校验下载目录
     * 3. 无论是否首次下载，都从数据库中补下该标签历史失败/未完成的图片
     *
     * @param pageDocument 页面数据
     * @param rawTags      原始搜索标签，artist 表按原始名保存
     * @param artistName   清洗后的名称，用于 artwork 查询与目录匹配
     * @param downloadDir  下载目录路径
     * @return 总页数，解析失败或目录不可用时返回0
     */
    private PageResult getPages(Document pageDocument, String rawTags, String artistName, String downloadDir) {
        PageResult result = new PageResult();
        int total = parseTotalPages(pageDocument);
        if (total <= 0 && hasPostItems(pageDocument)) {
            // 单页结果可能没有分页容器，或分页结构变化；只要存在作品列表就按 1 页继续
            log.info("标签[{}]未解析到分页信息，但存在作品列表，按1页处理", rawTags);
            total = 1;
        }
        if (!ensureDownloadDir(downloadDir)) {
            log.error("标签[{}]创建下载目录失败：{}", rawTags, downloadDir);
            result.pages = -1;
            return result;
        }
        createArtistIfNotExists(rawTags);
        // 首次下载与目录已存在两种情况都要补下历史失败记录，避免新目录永远无法自愈
        int[] supplementStats = redownloadFailedArtworks(artistName, downloadDir);
        result.supplementSuccess = supplementStats[0];
        result.supplementFailed = supplementStats[1];
        result.pages = total;
        return result;
    }

    /**
     * 判断页面是否存在作品条目，用于分页容器缺失时兜底按单页处理
     */
    private boolean hasPostItems(Document pageDocument) {
        if (pageDocument == null) {
            return false;
        }
        Element postList = pageDocument.getElementById("post-list-posts");
        return postList != null && !postList.getElementsByTag("li").isEmpty();
    }

    /**
     * 补下数据库中该标签历史失败/未完成的作品
     * 首次下载（目录原本不存在）与目录已存在时都会执行
     *
     * @return [成功数量, 失败数量]
     */
    private int[] redownloadFailedArtworks(String artistName, String downloadDir) {
        List<Artwork> artworkList = artworkService.list(new LambdaQueryWrapper<Artwork>()
                .eq(Artwork::getSource, YANDE_SOURCE)
                .eq(Artwork::getArtistName, artistName)
                .and(query -> query.eq(Artwork::getStatus, ArtworkStatusConstant.DEFAULT_STATUS)
                        .or().eq(Artwork::getStatus, ArtworkStatusConstant.FAIL_STATUS)));
        if (artworkList.isEmpty()) {
            return new int[]{0, 0};
        }
        log.info("标签[{}]存在{}张历史未完成/失败图片，开始补充下载", artistName, artworkList.size());
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        List<Artwork> updatedArtworks = Collections.synchronizedList(new ArrayList<>());

        for (Artwork artwork : artworkList) {
            CompletableFuture<Void> future = CompletableFuture.runAsync(() -> {
                log.info("补充下载：{}开始下载", artwork.getSourceArtworkId());
                if (download(artwork, downloadDir)) {
                    log.info("补充下载：{}下载成功", artwork.getSourceArtworkId());
                    artwork.setStatus(ArtworkStatusConstant.SUCCESS_STATUS);
                    updatedArtworks.add(artwork);
                } else {
                    log.info("补充下载：{}下载失败，等待后续下载", artwork.getSourceArtworkId());
                }
            }, executor);
            futures.add(future);
        }

        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();

        if (!updatedArtworks.isEmpty()) {
            artworkService.updateBatchById(updatedArtworks);
        }
        return new int[]{updatedArtworks.size(), artworkList.size() - updatedArtworks.size()};
    }

    /**
     * 获取当前页的所有图片数据
     * 解析页面DOM，提取图片信息并保存到数据库
     *
     * @param document 页面DOM数据
     * @param rawTags  搜索标签/作者名
     * @return 数据库没有下载记录的图片数据列表，如果没有新图片返回null
     */
    private List<Artwork> initArtworkList(Document document, String rawTags) {
        Element postList = document.getElementById("post-list-posts");
        if (postList == null) {
            log.error("未找到作品列表容器 #post-list-posts，请检查网站结构是否变化");
            return null;
        }
        Elements li = postList.getElementsByTag("li");
        log.info("当前页面有{}张图片", li.size());
        // artist 表存原始标签名，这里按原始标签查询
        Artist artist = artistService.getOne(new LambdaQueryWrapper<Artist>()
                .eq(Artist::getArtistName, rawTags)
                .eq(Artist::getSource, YANDE_SOURCE)
                .last("limit 1"));
        if (artist == null) {
            log.error("未找到用户: {}", rawTags);
            return null;
        }
        // artwork 表存清洗后的名称，去重查询必须使用同一名称
        String artistName = FileNameUtils.sanitize(rawTags);
        Long id = artist.getId();
        List<Artwork> artworkList = new ArrayList<>();
        for (Element element : li) {
            //获取图片id
            String sourceArtworkId = element.attr("id").replace("p", "");
            //获取图片路径 /post/show/1046310
            String href = element.getElementsByTag("a").get(0).attr("href");

            Artwork artwork = new Artwork();
            artwork.setArtistSourceId(id);
            artwork.setSourceUrl(SourceConstant.YANDE_URL + href);
            artwork.setSourceArtworkId(Long.valueOf(sourceArtworkId));
            artwork.setArtistName(artistName);
            artwork.setPageNo(1);
            artwork.setTotalPageCount(1);
            artwork.setStatus(ArtworkStatusConstant.DEFAULT_STATUS);
            artwork.setSource(YANDE_SOURCE);
            artworkList.add(artwork);
        }

        if (artworkList.isEmpty()) {
            log.info("该页没有图片数据");
            return null;
        }

        List<Artwork> dataSourceArtworkList = artworkService.list(new LambdaQueryWrapper<Artwork>()
                .eq(Artwork::getArtistName, artistName)
                .eq(Artwork::getSource, YANDE_SOURCE)
                .in(Artwork::getSourceArtworkId, artworkList.stream().map(Artwork::getSourceArtworkId).collect(Collectors.toList())));

        if (!dataSourceArtworkList.isEmpty()) {
            Set<Long> existingIds = dataSourceArtworkList.stream().map(Artwork::getSourceArtworkId).collect(Collectors.toSet());
            artworkList.removeIf(pic -> existingIds.contains(pic.getSourceArtworkId()));
        }

        if (!artworkList.isEmpty()) {
            boolean saveBatch = artworkService.saveBatch(artworkList);
            log.info("图片数据持久化:{}", (saveBatch ? "成功" : "失败"));
        } else {
            log.info("该页数据过去已经下载完成");
            return null;
        }

        return artworkList;
    }

    /**
     * 下载图片
     * 如果图片src存储的是图片详细页面URL，则先获取实际的图片网络地址并更新数据库
     *
     * @param artwork     图片数据
     * @param downloadDir 下载目录路径
     * @return 下载是否成功
     */
    private boolean download(Artwork artwork, String downloadDir) {
        boolean check = isArtworkInfoUrl(artwork);
        if (check) {
            boolean artworkInfo = getArtworkInfo(artwork);
            if (!artworkInfo) {
                return false;
            }
        }
        return ArtworkUtils.downloadArtwork(downloadDir, artwork, null, YANDE_SOURCE);

    }

    /**
     * 检测src是图片的详细页面URL还是直接的图片网络地址
     *
     * @param artwork 图片数据，使用src属性进行判断
     * @return true-是图片详细页面的URL，需要进一步解析
     * false-是直接的图片网络地址，可以直接下载
     */
    private boolean isArtworkInfoUrl(Artwork artwork) {
        //https://files.yande.re/image/f9fcee6e7b8dd0cbf2d291d8b485d0a2/yande.re%201021573%20bondage%20breasts%20censored%20cum%20dress%20extreme_content%20garter%20iijima_masashi%20nipples%20no_bra%20nopan%20pussy%20pussy_juice%20skirt_lift%20tentacles%20wet%20wings.png
        //https://yande.re//post/show/1021572
        String sourceUrl = artwork.getSourceUrl();
        String regex = ".*files.yande.re.*";
        return !Pattern.matches(regex, sourceUrl);
    }

    /**
     * 从图片详细页面中获取图片的网络地址
     * 优先获取PNG格式的图片，如果没有则获取高分辨率版本（highres）
     *
     * @param artwork 图片数据，src需要为图片页面URL，例如：<a href="https://yande.re//post/show/1026154"/>
     * @return 是否成功获取到图片地址
     */
    private boolean getArtworkInfo(Artwork artwork) {
        Document documentImage = getDocument(artwork.getSourceUrl(), "获取图片详细信息");
        if (documentImage == null) {
            return false;
        }

        Element elementById = documentImage.getElementById("png");
        if (elementById != null) {
            String href = elementById.attr("href");
            artwork.setSourceUrl(href);
        } else {
            elementById = documentImage.getElementById("highres");
            if (elementById != null) {
                String href = elementById.attr("href");
                artwork.setSourceUrl(href);
            } else {
                log.error("检查网站是否更新，未找到图片下载链接");
                return false;
            }
        }

        // 不在这里单独更新数据库，改为在批量处理中更新
        return true;
    }

    /**
     * 初始化SSL设置
     * 忽略SSL证书验证，用于访问HTTPS网站
     *
     * @return 初始化是否成功
     */
    private boolean initSsl() {
        try {
            MySslUtils.ignoreSsl();
            return true;
        } catch (Exception e) {
            log.error("忽略SSL证书失败, message={}", e.getMessage());
            return false;
        }
    }

    /**
     * 获取页面文档
     * 使用Jsoup解析URL，设置10秒超时
     *
     * @param url           页面URL
     * @param operationDesc 操作描述，用于日志输出
     * @return 页面Document对象，获取失败返回null
     */
    private Document getDocument(String url, String operationDesc) {
        try {
            return Jsoup.parse(new URL(url), 10 * 1000);
        } catch (SSLHandshakeException ssl) {
            log.error("{}时发生SSLHandshakeException, message={}", operationDesc, ssl.getMessage());
        } catch (SocketTimeoutException socketTimeoutException) {
            log.error("{}时发生SocketTimeoutException, message={}", operationDesc, socketTimeoutException.getMessage());
        } catch (IOException e) {
            log.error("{}时发生IOException, message={}", operationDesc, e.getMessage());
        }
        return null;
    }

    /**
     * 带重试机制的页面文档获取
     * 如果第一次获取失败，会再尝试一次
     *
     * @param url           页面URL
     * @param operationDesc 操作描述
     * @return 页面Document对象
     */
    private Document getDocumentWithRetry(String url, String operationDesc) {
        Document document = getDocument(url, operationDesc);
        if (document == null) {
            log.info("第二次尝试{}", operationDesc);
            document = getDocument(url, operationDesc + "(重试)");
        }
        return document;
    }

    /**
     * 如果画师不存在则创建
     * 用于在首次下载某个标签的作品时创建对应的画师记录
     *
     * @param artistName 画师名（标签名）
     */
    private void createArtistIfNotExists(String artistName) {
        Artist existingArtist = artistService.getOne(new LambdaQueryWrapper<Artist>()
                .eq(Artist::getArtistName, artistName)
                .eq(Artist::getSource, YANDE_SOURCE)
                .last("limit 1"));
        if (existingArtist == null) {
            Artist artist = new Artist();
            artist.setArtistName(artistName);
            artist.setSource(YANDE_SOURCE);
            artistService.save(artist);
            log.info("创建画师{}成功", artistName);
        }
    }

    /**
     * 单标签下载结果
     */
    private static class DownloadOutcome {
        private final boolean entrySuccess;
        private final int failedCount;
        private final String message;

        private DownloadOutcome(boolean entrySuccess, int failedCount, String message) {
            this.entrySuccess = entrySuccess;
            this.failedCount = failedCount;
            this.message = message;
        }

        private static DownloadOutcome failure(String message) {
            return new DownloadOutcome(false, 0, message);
        }

        private boolean isAllSuccess() {
            return entrySuccess && failedCount == 0;
        }

    }

    /**
     * 全页下载统计结果
     */
    private static class PageStats {
        private int success;
        private int failed;
        private int failedPages;
    }

    /**
     * 标签页数解析与目录准备结果
     */
    private static class PageResult {
        private int pages;
        private int supplementSuccess;
        private int supplementFailed;
    }
}