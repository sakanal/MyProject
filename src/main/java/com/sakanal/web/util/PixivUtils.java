package com.sakanal.web.util;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.sakanal.web.config.MyPixivConfig;
import com.sakanal.web.constant.ArtworkStatusConstant;
import com.sakanal.web.constant.SourceConstant;
import com.sakanal.web.dto.ArtworkResourceDto;
import com.sakanal.web.dto.UgoiraFrameDto;
import com.sakanal.web.dto.UgoiraMetaDto;
import com.sakanal.web.entity.Artwork;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeanUtils;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;

import javax.annotation.Resource;
import javax.net.ssl.SSLHandshakeException;
import java.io.*;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLConnection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pixiv工具类，提供与Pixiv网站交互的各种方法
 * 包括获取画师信息、图片列表、图片详情等功能
 *
 * @author sakanal
 */
@Slf4j
@Data
@Configuration
public class PixivUtils {

    /**
     * 数字匹配正则表达式，用于从JSON中提取图片ID等数字信息
     */
    public static Pattern NUMBER_PATTERN = Pattern.compile("[0-9]+");

    @Resource
    private MyPixivConfig myPixivConfig;
    @Resource
    private SeleniumUtils seleniumUtils;


    /**
     * 获取指定画师的所有作品ID列表
     * 通过调用Pixiv的Ajax接口获取画师的所有作品信息
     *
     * @param artistId   画师的Pixiv用户ID
     * @param artistName 画师的用户名
     * @return 作品列表，包含artistSourceId、artistName、sourceArtworkId、pageNo、source、status等基础信息
     *         如果获取失败则返回null
     */
    public List<Artwork> initArtworkList(Long artistId, String artistName) {
        String allArtworkAjaxUrl = "https://www.pixiv.net/ajax/user/" + artistId + "/profile/all";

        try (InputStream inputStream = getInputStream(allArtworkAjaxUrl)) {
            if (inputStream == null) {
                return null;
            }

            String result = getUrlResult(inputStream);
            if (!StringUtils.hasText(result)) {
                log.error("获取所有作品数据失败，请检查网络情况");
                return null;
            }

            JSONObject bodyObj = parseJsonBody(result);
            if (bodyObj == null) {
                return null;
            }

            Object illusts = bodyObj.get("illusts");
            Matcher matcher = NUMBER_PATTERN.matcher(illusts.toString());
            List<Artwork> artworkList = new ArrayList<>();
            while (matcher.find()) {
                String sourceArtworkId = matcher.group();
                Artwork artwork = new Artwork();
                artwork.setArtistSourceId(artistId);
                artwork.setArtistName(artistName);
                artwork.setSourceArtworkId(Long.valueOf(sourceArtworkId));
                artwork.setPageNo(1);
                artwork.setTotalPageCount(1);
                artwork.setSource(SourceConstant.PIXIV_SOURCE);
                artwork.setStatus(ArtworkStatusConstant.DEFAULT_STATUS);
                artworkList.add(artwork);
            }
            return artworkList;
        } catch (IOException e) {
            log.error("获取所有作品数据失败", e);
            return null;
        }
    }


    /**
     * 获取画师的用户名
     * 通过调用Pixiv的用户资料接口获取画师的显示名称
     *
     * @param artistId 画师的Pixiv用户ID
     * @return 画师的用户名（已去除" - pixiv"后缀），获取失败返回null
     */
    public String getArtistName(Long artistId) {
        String ajaxUrl = "https://www.pixiv.net/ajax/user/" + artistId + "/profile/top";

        try (InputStream inputStream = getInputStream(ajaxUrl)) {
            if (inputStream == null) {
                return null;
            }

            String result = getUrlResult(inputStream);
            if (!StringUtils.hasText(result)) {
                log.error("获取作者名称失败，请检查网络情况");
                return null;
            }

            JSONObject bodyObj = parseJsonBody(result);
            if (bodyObj == null) {
                return null;
            }

            JSONObject extraDataObj = JSONUtil.parseObj(bodyObj.get("extraData"));
            JSONObject metaObj = JSONUtil.parseObj(extraDataObj.get("meta"));
            return metaObj.getStr("title").replace(" - pixiv", "");
        } catch (IOException e) {
            log.error("获取作者名称失败", e);
            return null;
        }
    }


    /**
     * 把图片组展开为每页一个独立的 Artwork 对象
     * 每页地址优先由首图地址替换页码得到；地址不含标准页码标识时改调 pages 接口取真实地址
     *
     * @param artwork 图片组首个作品信息，需包含 sourceArtworkId、sourceUrl、totalPageCount
     * @return 每页一个 Artwork 对象，pageNo 记录页码（从1开始）
     */
    public List<Artwork> buildPageArtworks(Artwork artwork) {
        Integer declared = artwork.getTotalPageCount();
        int expectedPageCount = declared == null || declared < 1 ? 1 : declared;
        List<String> originalUrlList = resolveOriginalUrlList(artwork, expectedPageCount);

        // 地址数量少于声明页数时按实际可用地址展开，避免页码越界导致整组下载失败
        int pageCount = Math.min(expectedPageCount, originalUrlList.size());
        if (pageCount < expectedPageCount) {
            log.error("作品分页地址不足，按实际地址展开, sourceArtworkId={}, 声明页数={}, 实际地址数={}",
                    artwork.getSourceArtworkId(), expectedPageCount, originalUrlList.size());
        }

        List<Artwork> pageArtworkList = new ArrayList<>(pageCount);
        for (int i = 0; i < pageCount; i++) {
            Artwork pageArtwork = new Artwork();
            BeanUtils.copyProperties(artwork, pageArtwork);
            pageArtwork.setSourceUrl(originalUrlList.get(i));
            pageArtwork.setPageNo(i + 1);
            pageArtworkList.add(pageArtwork);
        }
        return pageArtworkList;
    }

    /**
     * 解析作品每页的原图地址
     * 首图地址带 _p0 时直接替换页码，省掉一次请求；否则以 pages 接口结果为准
     *
     * @param artwork   图片组信息，需包含 sourceArtworkId、sourceUrl
     * @param pageCount 作品声明的总页数
     * @return 原图地址列表，顺序与页序一致
     */
    private List<String> resolveOriginalUrlList(Artwork artwork, int pageCount) {
        String sourceUrl = artwork.getSourceUrl();

        if (pageCount == 1 && StringUtils.hasText(sourceUrl)) {
            return Collections.singletonList(sourceUrl);
        }

        if (!StringUtils.hasText(sourceUrl)) {
            // 首图地址缺失时只能依赖 pages 接口
            return getIllustOriginalUrls(artwork.getSourceArtworkId());
        }

        if (sourceUrl.contains("_p0")) {
            List<String> originalUrlList = new ArrayList<>(pageCount);
            for (int i = 0; i < pageCount; i++) {
                originalUrlList.add(sourceUrl.replace("_p0", "_p" + i));
            }
            return originalUrlList;
        }

        // 地址不含 _p0 时替换页码会得到同一张图，改取 pages 接口的每页真实地址
        List<String> originalUrlList = getIllustOriginalUrls(artwork.getSourceArtworkId());
        if (!originalUrlList.isEmpty()) {
            return originalUrlList;
        }

        // pages 接口也失败时退回只下载首图，避免按同一地址重复下载多份
        log.error("pages接口未取到地址，本次仅下载首图, sourceArtworkId={}", artwork.getSourceArtworkId());
        return Collections.singletonList(sourceUrl);
    }

    /**
     * 获取作品每页的原图地址
     * 调用 Pixiv 的 pages 接口，返回顺序与页序一致
     *
     * @param sourceArtworkId 作品ID
     * @return 原图地址列表，获取失败返回空列表
     */
    public List<String> getIllustOriginalUrls(Long sourceArtworkId) {
        String url = "https://www.pixiv.net/ajax/illust/" + sourceArtworkId + "/pages";
        List<String> originalUrlList = new ArrayList<>();

        try (InputStream inputStream = getInputStream(url)) {
            if (inputStream == null) {
                log.error("获取作品分页数据失败, sourceArtworkId={}", sourceArtworkId);
                return originalUrlList;
            }

            String result = getUrlResult(inputStream);
            if (!StringUtils.hasText(result)) {
                log.error("作品分页数据解析失败, sourceArtworkId={}", sourceArtworkId);
                return originalUrlList;
            }

            JSONObject responseObj = JSONUtil.parseObj(result);
            if (responseObj.getBool("error", false)) {
                log.error("作品分页接口返回错误, sourceArtworkId={}, message={}", sourceArtworkId, responseObj.getStr("message"));
                return originalUrlList;
            }

            JSONArray pageArray = JSONUtil.parseArray(responseObj.get("body"));
            for (Object page : pageArray) {
                String originalUrl = JSONUtil.parseObj(JSONUtil.parseObj(page).get("urls")).getStr("original");
                if (StringUtils.hasText(originalUrl)) {
                    originalUrlList.add(originalUrl);
                }
            }
        } catch (Exception e) {
            log.error("获取作品分页数据出现异常, sourceArtworkId=" + sourceArtworkId, e);
        }

        return originalUrlList;
    }

    /**
     * 根据URL获取网络连接的输入流
     * 统一处理各种网络异常，包括SSL异常、超时异常、文件不存在等
     *
     * @param url 目标URL地址
     * @return 输入流对象，获取失败返回null
     */
    public InputStream getInputStream(String url) {
        URLConnection urlConnection = getUrlConnection(url);
        if (urlConnection == null) {
            return null;
        }
        return readConnectionStream(urlConnection);
    }

    /**
     * 从已建立的连接读取输入流，统一处理各类网络异常
     *
     * @param urlConnection 已建立的连接
     * @return 输入流，读取失败返回 null
     */
    private InputStream readConnectionStream(URLConnection urlConnection) {
        try {
            return urlConnection.getInputStream();
        } catch (SSLHandshakeException sslHandshakeException) {
            log.error("SSLHandshakeException异常,message={}", sslHandshakeException.getMessage());
        } catch (SocketTimeoutException socketTimeoutException) {
            log.error("SocketTimeoutException异常,message={}", socketTimeoutException.getMessage());
        } catch (SocketException socketException) {
            log.error("SocketException异常,message={}", socketException.getMessage());
        } catch (FileNotFoundException fileNotFoundException) {
            log.error("文件不存在", fileNotFoundException);
        } catch (IOException e) {
            log.error("建立连接失败，请检查请求头是否有效，也有可能是作者销号了", e);
        }
        return null;
    }

    /**
     * 打开图片资源，返回数据流与响应头 Content-Type
     * 首次打开失败时按原有逻辑改取原始链接再试一次
     *
     * @param artwork 图片信息对象，需要包含有效的src属性
     * @return 图片资源，获取失败返回null
     */
    public ArtworkResourceDto openArtworkResource(Artwork artwork) {
        ArtworkResourceDto artworkResource = openResource(artwork.getSourceUrl());
        if (artworkResource == null) {
            // 首次取流失败，尝试换用原始链接，避免缩略图地址失效导致整张图下载失败
            log.error("获取数据失败，尝试获取原始链接");
            artwork.setStatus(ArtworkStatusConstant.FAIL_STATUS);

            boolean hasOriginalUrl = getArtworkOriginalUrl(artwork);
            if (hasOriginalUrl) {
                // 成功获取到源链接，再次尝试获取资源
                artworkResource = openResource(artwork.getSourceUrl());
                if (artworkResource == null) {
                    log.error("获取原始链接数据再次失败，此次大概率为网络问题");
                }
            } else {
                log.error("获取原始链接失败，sourceArtworkId={}", artwork.getSourceArtworkId());
            }
        }

        if (artworkResource == null) {
            return null;
        }

        artwork.setStatus(ArtworkStatusConstant.DEFAULT_STATUS);
        // 动图返回的是 zip，帧时长不在文件里，下载后要转 gif 必须先补齐帧列表
        fillUgoiraFrameListIfNeeded(artwork, artworkResource.getContentType());
        return artworkResource;
    }

    /**
     * 为动图补齐帧列表
     * 解析阶段已经把帧列表放进 Artwork 时不会重复请求；重试下载时实体来自数据库，这里再查一次
     *
     * @param artwork     图片信息对象
     * @param contentType 响应头 Content-Type
     */
    private void fillUgoiraFrameListIfNeeded(Artwork artwork, String contentType) {
        // 与落盘时的后缀判定共用一套逻辑，Content-Type 缺失或非常规时按 URL 后缀兜底
        if (!ArtworkUtils.isUgoiraResource(artwork.getSourceUrl(), contentType)) {
            return;
        }
        if (artwork.getUgoiraFrameDtoList() != null && !artwork.getUgoiraFrameDtoList().isEmpty()) {
            return;
        }

        // 帧列表只能从 ugoira_meta 取到，缺失时补一次请求，否则无法还原播放速度
        UgoiraMetaDto ugoiraMetaDto = getUgoiraMeta(artwork.getSourceArtworkId());
        if (ugoiraMetaDto == null) {
            log.error("动图帧信息获取失败，本次只能保留zip, sourceArtworkId={}", artwork.getSourceArtworkId());
            return;
        }
        artwork.setUgoiraFrameDtoList(ugoiraMetaDto.getFrameList());
    }

    /**
     * 按链接打开资源，连接建立后顺带读取响应头的 Content-Type
     * 头部在取流时已经返回，不再产生额外请求
     *
     * @param url 资源链接
     * @return 图片资源，失败返回 null
     */
    private ArtworkResourceDto openResource(String url) {
        URLConnection urlConnection = getUrlConnection(url);
        if (urlConnection == null) {
            return null;
        }

        InputStream inputStream = readConnectionStream(urlConnection);
        if (inputStream == null) {
            return null;
        }

        return new ArtworkResourceDto(inputStream, urlConnection.getContentType());
    }

    /**
     * 获取连接并设置参数
     *
     * @param url 链接地址
     * @return URLConnection
     */
    private URLConnection getUrlConnection(String url) {
        URLConnection urlConnection;
        try {
            urlConnection = new URL(url).openConnection();
            urlConnection.setConnectTimeout(20000);
            urlConnection.setReadTimeout(20000);
            urlConnection.setUseCaches(false);
        } catch (IOException e) {
            log.error("建立连接失败，请检查代理以及网络情况", e);
            return null;
        }
        Set<String> keySet = myPixivConfig.getRequestHeader().keySet();
        for (String key : keySet) {
            String value = myPixivConfig.getRequestHeader().get(key);
            urlConnection.setRequestProperty(key, value);
        }
        return urlConnection;
    }

    /**
     * 将输入流转换为字符串
     * 使用配置的字符集进行编码转换
     *
     * @param inputStream 输入流对象
     * @return 转换后的字符串，转换失败返回null
     */
    public String getUrlResult(InputStream inputStream) {
        try (InputStreamReader inputStreamReader = createInputStreamReader(inputStream);
             BufferedReader bufferedReader = new BufferedReader(inputStreamReader)) {

            StringBuilder builder = new StringBuilder();
            String line;
            while ((line = bufferedReader.readLine()) != null) {
                builder.append(line);
            }
            return builder.toString();
        } catch (IOException e) {
            log.error("获取请求结果失败，请检查网络状态", e);
            return null;
        }
    }

    /**
     * 创建InputStreamReader，支持自定义字符集
     */
    private InputStreamReader createInputStreamReader(InputStream inputStream) throws UnsupportedEncodingException {
        if (StringUtils.hasText(myPixivConfig.getCharsetName())) {
            return new InputStreamReader(inputStream, myPixivConfig.getCharsetName());
        } else {
            return new InputStreamReader(inputStream);
        }
    }

    /**
     * 解析JSON响应中的body部分
     *
     * @param jsonResponse JSON响应字符串
     * @return 解析后的body JSON对象
     */
    private JSONObject parseJsonBody(String jsonResponse) {
        try {
            JSONObject responseObj = JSONUtil.parseObj(jsonResponse);
            return JSONUtil.parseObj(responseObj.get("body"));
        } catch (Exception e) {
            log.error("解析JSON body失败", e);
            return null;
        }
    }

    /**
     * 获取高清图片链接
     * 将Pixiv的缩略图URL转换为原图URL
     * 例如：<a href="https://i.pximg.net/c/250x250_80_a2/img-master/img/2022/07/06/00/13/07/99529275_p0_square1200.jpg"/>
     * 转换为：<a href="https://i.pximg.net/img-original/img/2022/07/06/00/13/07/99529275_p0.jpg"/>
     *
     * @param sourceUrl 原始缩略图链接
     * @return 高清原图链接
     */
    public String getRealSourceUrl(String sourceUrl) {
        sourceUrl = sourceUrl.replace("c/250x250_80_a2/", "").replace("_square1200", "");
        //https://i.pximg.net/img-master/img/2022/07/06/00/13/07/99529275_p0.jpg
        sourceUrl = sourceUrl.replace("_custom1200", "").replace("custom-thumb", "img-original");
        return sourceUrl.replace("img-master", "img-original");
    }

    /**
     * 获取图片的原始链接
     * 通过调用Pixiv的Ajax接口获取图片的详细信息，包括原图URL
     * 动图（illustType==2）没有静态原图，改取 ugoira_meta 中的 zip 地址
     *
     * @param artwork 图片对象，需要包含有效的sourceArtworkId
     * @return 是否成功获取到可下载的链接
     */
    public boolean getArtworkOriginalUrl(Artwork artwork) {
        String url = "https://www.pixiv.net/ajax/illust/" + artwork.getSourceArtworkId();
        try (InputStream inputStream = getInputStream(url)) {
            if (inputStream == null) {
                log.error("通过链接获取数据失败");
                return false;
            }

            String result = getUrlResult(inputStream);
            if (!StringUtils.hasText(result)) {
                log.error("数据解析失败");
                return false;
            }

            // 将 body 解析结果存储在 bodyObj 中，避免重复解析
            JSONObject bodyObj = parseJsonBody(result);
            if (bodyObj != null) {
                artwork.setTitle(bodyObj.getStr("title"));

                // illustType==2 是动图，静态原图地址不存在，改取 zip 资源地址
                if (bodyObj.getInt("illustType") == 2) {
                    // 帧时长只在这里返回，顺手带走，下载后转 gif 时不用再查一次
                    UgoiraMetaDto ugoiraMetaDto = getUgoiraMeta(artwork.getSourceArtworkId());
                    if (ugoiraMetaDto != null && StringUtils.hasText(ugoiraMetaDto.getOriginalSrc())) {
                        artwork.setSourceUrl(ugoiraMetaDto.getOriginalSrc());
                        artwork.setUgoiraFrameDtoList(ugoiraMetaDto.getFrameList());
                        return true;
                    }
                    log.error("动图资源获取失败，sourceArtworkId={}", artwork.getSourceArtworkId());
                    return false;
                }

                artwork.setSourceUrl(JSONUtil.parseObj(bodyObj.get("urls")).getStr("original"));
                return true;
            }

        } catch (Exception e) {
            log.error("通过连接获取数据出现异常", e);
        }
        return false;
    }

    /**
     * 获取动图元数据
     * 除了 zip 地址，帧列表也只能从这个接口取到：zip 内没有帧时长，只靠帧图片无法还原播放速度
     *
     * @param sourceArtworkId 作品ID
     * @return 动图元数据，获取失败返回 null
     */
    public UgoiraMetaDto getUgoiraMeta(Long sourceArtworkId) {
        String url = "https://www.pixiv.net/ajax/illust/" + sourceArtworkId + "/ugoira_meta";

        try (InputStream inputStream = getInputStream(url)) {
            if (inputStream == null) {
                log.error("获取动图数据失败, sourceArtworkId={}", sourceArtworkId);
                return null;
            }

            String result = getUrlResult(inputStream);
            if (!StringUtils.hasText(result)) {
                log.error("动图数据解析失败, sourceArtworkId={}", sourceArtworkId);
                return null;
            }

            JSONObject bodyObj = parseJsonBody(result);
            if (bodyObj == null) {
                return null;
            }

            return new UgoiraMetaDto(bodyObj.getStr("originalSrc"), parseUgoiraFrames(bodyObj));
        } catch (Exception e) {
            log.error("获取动图资源出现异常, sourceArtworkId=" + sourceArtworkId, e);
            return null;
        }
    }

    /**
     * 解析动图的帧列表，列表顺序即播放顺序
     *
     * @param bodyObj ugoira_meta 的 body 部分
     * @return 帧列表，无帧数据时返回空列表
     */
    private List<UgoiraFrameDto> parseUgoiraFrames(JSONObject bodyObj) {
        List<UgoiraFrameDto> frameList = new ArrayList<>();
        Object frames = bodyObj.get("frames");
        if (frames == null) {
            return frameList;
        }

        JSONArray frameArray = JSONUtil.parseArray(frames);
        for (Object frame : frameArray) {
            JSONObject frameObj = JSONUtil.parseObj(frame);
            String frameFile = frameObj.getStr("file");
            if (!StringUtils.hasText(frameFile)) {
                log.error("动图帧数据缺少文件名，跳过该帧, frame={}", frame);
                continue;
            }
            Integer frameDelay = frameObj.getInt("delay");
            frameList.add(new UgoiraFrameDto(frameFile, frameDelay == null ? 0 : frameDelay));
        }
        return frameList;
    }

    /**
     * 根据图片ID获取图片的完整下载信息
     * 包括artistId、artistName、title、totalPageCount、src等
     * 如果是图片组，只返回首张图片的信息，但totalPageCount会大于1
     *
     * @param sourceArtworkId 图片的Pixiv作品ID
     * @return 包含完整信息的Artwork对象，获取失败返回null
     */
    public Artwork getArtworkInfo(Long sourceArtworkId) {
        //https://www.pixiv.net/ajax/illust/110090680?lang=zh&version=b461aaba721300d63f4506a979bf1c3e6c11df13 可以获取到所有的数据
        String url = "https://www.pixiv.net/ajax/illust/" + sourceArtworkId;

        try (InputStream inputStream = getInputStream(url)) {
            if (inputStream == null) {
                log.error("通过链接获取图片数据失败");
                return null;
            }

            String result = getUrlResult(inputStream);
            if (!StringUtils.hasText(result)) {
                log.error("数据解析失败");
                return null;
            }

            JSONObject bodyObj = parseJsonBody(result);
            if (bodyObj == null) {
                return null;
            }

            Artwork artwork = new Artwork();
            artwork.setSourceArtworkId(sourceArtworkId);
            artwork.setArtistSourceId(bodyObj.getLong("userId"));
            artwork.setArtistName(bodyObj.getStr("userName"));
            artwork.setTitle(bodyObj.getStr("title"));
            artwork.setTotalPageCount(bodyObj.getInt("pageCount"));
            artwork.setPageNo(1);
            artwork.setSourceUrl(JSONUtil.parseObj(bodyObj.get("urls")).getStr("original"));
            artwork.setSource(SourceConstant.PIXIV_SOURCE);

            // 动图没有可下载的静态原图，直接把地址换成 zip 资源，避免首次下载必然失败
            if (bodyObj.getInt("illustType") == 2) {
                // 帧时长只在这里返回，顺手带走，下载后转 gif 时不用再查一次
                UgoiraMetaDto ugoiraMetaDto = getUgoiraMeta(sourceArtworkId);
                if (ugoiraMetaDto != null && StringUtils.hasText(ugoiraMetaDto.getOriginalSrc())) {
                    artwork.setSourceUrl(ugoiraMetaDto.getOriginalSrc());
                    artwork.setUgoiraFrameDtoList(ugoiraMetaDto.getFrameList());
                }
            }

            return artwork;
        } catch (Exception e) {
            log.error("通过连接获取图片所需数据出现异常", e);
            return null;
        }
    }

}