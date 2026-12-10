package com.sakanal.web.aspect;

import com.sakanal.web.service.LockService;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;

/**
 * 分布式锁切面类
 * 通过AOP实现方法级别的分布式锁控制
 * 使用@TakeLock注解标记需要加锁的方法
 * 工作流程：
 * 1. 检查锁是否已被占用
 * 2. 如果未占用，尝试获取锁
 * 3. 获取锁成功则执行目标方法
 * 4. 方法执行完成后释放锁
 * 5. 如果锁已被占用，直接返回null
 *
 * @author sakanal
 */
@Slf4j
@Aspect
@Component
public class TakeLockAspect {
    @Resource
    private LockService lockService;

    /**
     * 环绕通知，处理分布式锁的获取和释放
     *
     * @param joinPoint 连接点，包含目标方法的信息
     * @param takeLock  锁注解，包含锁名称等配置
     * @return 目标方法的执行结果
     * @throws Throwable 目标方法抛出的异常
     */
    @Around("@annotation(takeLock)")
    public Object around(ProceedingJoinPoint joinPoint, TakeLock takeLock) throws Throwable {
        String lockName = takeLock.lockName();

        // 已存在有效锁，说明其他调用方正在执行，直接跳过；此处不能解锁，否则会释放别人的锁
        if (lockService.checkLock(lockName)) {
            log.info("正在进行数据更新，请稍后再试");
            return null;
        }

        // 主键冲突等异常表示锁已被其他调用方抢先持有，按上锁失败处理，同样不能解锁
        boolean locked;
        try {
            locked = lockService.setLock(lockName);
        } catch (Exception e) {
            log.info("{}上锁异常，视为上锁失败：{}", lockName, e.getMessage());
            return null;
        }
        if (!locked) {
            log.info("{}上锁失败", lockName);
            return null;
        }

        log.info("{}上锁成功", lockName);
        long start = System.currentTimeMillis();
        try {
            return joinPoint.proceed();
        } finally {
            log.info("{}执行耗时{}秒", lockName, (System.currentTimeMillis() - start) / 1000);
            // 只释放本次调用成功获取的锁，且解锁异常不能覆盖业务异常
            try {
                if (lockService.unsetLock(lockName)) {
                    log.info("{}解锁成功", lockName);
                } else {
                    log.info("{}解锁失败", lockName);
                }
            } catch (Exception e) {
                log.error("{}解锁异常，请手动检查锁表：{}", lockName, e.getMessage(), e);
            }
        }
    }
}