package com.sakanal.web.controller;

import com.sakanal.web.aspect.TakeLock;
import com.sakanal.web.service.YandeService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;

/**
 * @author sakanal
 */
@Slf4j
@RestController
@RequestMapping("/web/yande")
public class YandeController {
    @Resource
    private YandeService yandeService;

    @TakeLock(lockName = "yandeLock")
    @RequestMapping("/downloadByTag/{tag}")
    public String downloadByTag(@PathVariable String tag){
        return yandeService.download(tag);
    }

    @TakeLock(lockName = "yandeLock")
    @RequestMapping("/againDownload")
    public String againDownload(){
        return yandeService.againDownload();
    }

    @TakeLock(lockName = "yandeLock")
    @RequestMapping("/upload")
    public String upload(){
        return yandeService.update();
    }
}
